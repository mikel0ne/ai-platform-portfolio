#!/usr/bin/env bash
# =============================================================================
# deploy.sh: deploys one project of the monorepo to Kubernetes (k3s)
# =============================================================================
# Generic script: everything project-specific lives in
# infra/projects/<project>.env (namespace, images, secrets, ingress paths,
# build context). Values, namespace, RBAC and env file names follow from the
# project name by convention:
#
#   infra/values-<project>-backend.yaml      infra/values-<project>-frontend.yaml
#   infra/namespace-<project>.yaml           infra/rbac-<project>.yaml (optional)
#   infra/.env.local  (+ .env.<project>.local, both gitignored)
#
# Uses the generic chart infra/charts/generic-app: creates the namespace, applies
# the RBAC when present, syncs the Secrets from the env files and runs an idempotent
# helm upgrade --install.
#
# Versioning: each component uses only its own version file (backend/pom.xml outside
# <parent>, frontend/package.json). By default the deploy bumps the LAST number in that
# file (x.y.z -> x.y.(z+1)), builds, pushes and deploys that tag, so file, image tag and
# release always match. --major bumps the middle number for a big change
# (x.y.z -> x.(y+1).0); the first number is only changed by hand. A tag that already
# exists in the registry is never rebuilt unless --overwrite-tag is passed.
#
# Usage:
#   ./infra/scripts/deploy.sh --project autoops    --component all          # x.y.z -> x.y.(z+1) each
#   ./infra/scripts/deploy.sh --project autoops    --component backend --major
#   ./infra/scripts/deploy.sh --project autoops    --component frontend --skip-build
#   ./infra/scripts/deploy.sh --project l1-copilot --component frontend --tag 1.0.2 --skip-build
#   ./infra/scripts/deploy.sh --project autoops    --uninstall
#
# Flags:
#   --project       Project name (required). infra/projects/<p>.env must exist
#   --component     backend | frontend | all   (required unless --uninstall)
#   --major         Big change: bump the middle number and reset the last (x.y.z -> x.(y+1).0)
#   --no-bump       Build and deploy the current file version, only if that tag is not in the registry
#   --skip-build    No bump, no docker build/push: deploys an existing tag as is
#                   (the file version, or --tag); it must already be in the registry
#   --tag           Explicit tag, single component only, never bumped
#   --overwrite-tag Rebuild and push a tag that already exists in the registry
#   --skip-secrets  Leaves the Kubernetes Secrets alone
#   --allow-empty   An empty or missing Secret variable is a warning, not an error.
#                   By default deploy.sh aborts, before touching the cluster, when a variable
#                   mapped in SECRETS_<COMPONENT> is empty in the env files; variables listed in
#                   OPTIONAL_SECRET_VARS (projects/<p>.env) only warn. An empty value never
#                   overwrites a non-empty one already stored in the cluster Secret.
#   --dry-run       Shows the tag, renders the chart with helm template; no file change,
#                   no build, nothing applied
#   --uninstall     helm uninstall of the releases and deletes the namespace
# =============================================================================
set -euo pipefail

# ── Paths ────────────────────────────────────────────────────────────────────
readonly SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
readonly INFRA_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
readonly REPO_ROOT="$(cd "${INFRA_DIR}/.." && pwd)"
readonly CHART_DIR="${INFRA_DIR}/charts/generic-app"

# ── Logging ──────────────────────────────────────────────────────────────────
log()  { printf '\033[1;34m▸\033[0m %s\n' "$*"; }
ok()   { printf '\033[1;32m✓\033[0m %s\n' "$*"; }
warn() { printf '\033[1;33m!\033[0m %s\n' "$*" >&2; }
err()  { printf '\033[1;31m✗\033[0m %s\n' "$*" >&2; }

usage() {
  sed -n '2,/^set -euo/p' "${BASH_SOURCE[0]}" | sed -n 's/^# \{0,1\}//p'
  exit 1
}

# ── Arguments ────────────────────────────────────────────────────────────────
PROJECT=""
COMPONENT=""
TAG_OVERRIDE=""
MAJOR="false"
NO_BUMP="false"
OVERWRITE_TAG="false"
SKIP_BUILD="false"
SKIP_SECRETS="false"
ALLOW_EMPTY="false"
DRY_RUN="false"
UNINSTALL="false"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --project)      PROJECT="${2:?--project needs a value}"; shift 2 ;;
    --component)    COMPONENT="${2:?--component needs a value}"; shift 2 ;;
    --tag)          TAG_OVERRIDE="${2:?--tag needs a value}"; shift 2 ;;
    --major)        MAJOR="true"; shift ;;
    --no-bump)      NO_BUMP="true"; shift ;;
    --overwrite-tag) OVERWRITE_TAG="true"; shift ;;
    --bump)         err "--bump was removed: every deploy bumps the last number; use --major, --no-bump or --skip-build"; exit 1 ;;
    --skip-build)   SKIP_BUILD="true"; shift ;;
    --skip-secrets) SKIP_SECRETS="true"; shift ;;
    --allow-empty)  ALLOW_EMPTY="true"; shift ;;
    --dry-run)      DRY_RUN="true"; shift ;;
    --uninstall)    UNINSTALL="true"; shift ;;
    -h|--help)      usage ;;
    *) err "Unknown flag: $1"; usage ;;
  esac
done

# ── Project descriptor ───────────────────────────────────────────────────────
[[ -n "${PROJECT}" ]] || { err "--project <name> is required"; usage; }
readonly PROJECT_ENV="${INFRA_DIR}/projects/${PROJECT}.env"
[[ -f "${PROJECT_ENV}" ]] || { err "Descriptor ${PROJECT_ENV} not found"; exit 1; }
declare -ga OPTIONAL_SECRET_VARS=()
# shellcheck disable=SC1090
source "${PROJECT_ENV}"

: "${NAMESPACE:?The descriptor must define NAMESPACE}"
: "${IMAGE_BACKEND:?The descriptor must define IMAGE_BACKEND}"
: "${IMAGE_FRONTEND:?The descriptor must define IMAGE_FRONTEND}"

# ── Paths derived by convention ──────────────────────────────────────────────
readonly RELEASE_BACKEND="${PROJECT}-backend"
readonly RELEASE_FRONTEND="${PROJECT}-frontend"
readonly VALUES_BACKEND="${INFRA_DIR}/values-${PROJECT}-backend.yaml"
readonly VALUES_FRONTEND="${INFRA_DIR}/values-${PROJECT}-frontend.yaml"
readonly NAMESPACE_MANIFEST="${INFRA_DIR}/namespace-${PROJECT}.yaml"
readonly RBAC_MANIFEST="${INFRA_DIR}/rbac-${PROJECT}.yaml"
readonly ENV_LOCAL="${INFRA_DIR}/.env.${PROJECT}.local"

# ── Pre-flight checks ────────────────────────────────────────────────────────
require_bin() {
  command -v "$1" >/dev/null 2>&1 || { err "'$1' is not on PATH"; exit 1; }
}
require_bin kubectl
require_bin helm
[[ "${SKIP_BUILD}" == "true" ]] || require_bin docker

if [[ "${UNINSTALL}" != "true" && -z "${COMPONENT}" ]]; then
  err "--component backend|frontend|all is required (or --uninstall)"; usage
fi
if [[ "${UNINSTALL}" != "true" && ! "${COMPONENT}" =~ ^(backend|frontend|all)$ ]]; then
  err "Invalid value for --component: ${COMPONENT}"; exit 1
fi

# ── Environment ──────────────────────────────────────────────────────────────
#   1) infra/.env.local            local secrets shared by every project (gitignored)
#   2) infra/.env.<project>.local  optional per-project overrides (gitignored)
readonly ENV_SHARED_LOCAL="${INFRA_DIR}/.env.local"
load_env() {
  if [[ ! -f "${ENV_SHARED_LOCAL}" ]]; then
    err "Missing ${ENV_SHARED_LOCAL}: cp infra/.env.local.example infra/.env.local and fill it in"
    exit 1
  fi
  set -a
  # shellcheck disable=SC1090
  source "${ENV_SHARED_LOCAL}"
  if [[ -f "${ENV_LOCAL}" ]]; then
    # shellcheck disable=SC1090
    source "${ENV_LOCAL}"
  fi
  set +a
}

# ── Versioning ───────────────────────────────────────────────────────────────
declare -A TAGS=() CURRENT_VERSION=() BUMPED=()

manifest_path() {
  case "$1" in
    backend)  echo "${REPO_ROOT}/${PROJECT}/backend/pom.xml" ;;
    frontend) echo "${REPO_ROOT}/${PROJECT}/frontend/package.json" ;;
  esac
}

get_version_from_manifest() {
  local component="$1" manifest_file
  manifest_file="$(manifest_path "${component}")"
  [[ -f "${manifest_file}" ]] || { err "${manifest_file} not found"; return 1; }
  case "${component}" in
    backend)
      # The project's own <version>, never the one inside <parent> (Spring Boot's).
      awk '/<parent>/{p=1} /<\/parent>/{p=0; next} !p && match($0, /<version>[^<]*<\/version>/) {
             print substr($0, RSTART + 9, RLENGTH - 19); exit }' "${manifest_file}"
      ;;
    frontend)
      sed -n 's/^[[:space:]]*"version"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' "${manifest_file}" | head -1
      ;;
  esac
}

bump_version() {
  local major minor patch
  IFS='.' read -r major minor patch <<< "${1%%-*}"
  case "$2" in
    major) echo "${major}.$((minor + 1)).0" ;;
    patch) echo "${major}.${minor}.$((patch + 1))" ;;
  esac
}

# Only the root version and packages[""].version; dependencies are never touched.
update_version_in_lockfile() {
  local lock_file="$1" new_version="$2"
  [[ -f "${lock_file}" ]] || return 0
  awk -v v="${new_version}" '
    /^    "": \{/ { root = 1 }
    (!top || root) && sub(/"version"[[:space:]]*:[[:space:]]*"[^"]*"/, "\"version\": \"" v "\"") {
      if (!top) top = 1; else root = 0
    }
    { print }' "${lock_file}" > "${lock_file}.tmp" && mv "${lock_file}.tmp" "${lock_file}"
}

update_version_in_manifest() {
  local component="$1" new_version="$2" manifest_file
  manifest_file="$(manifest_path "${component}")"
  case "${component}" in
    backend)
      awk -v v="${new_version}" '/<parent>/{p=1} /<\/parent>/{p=0; print; next}
           !p && !done && sub(/<version>[^<]*<\/version>/, "<version>" v "</version>") {done=1} {print}' \
        "${manifest_file}" > "${manifest_file}.tmp" && mv "${manifest_file}.tmp" "${manifest_file}"
      ;;
    frontend)
      sed -i "0,/\"version\"[[:space:]]*:[[:space:]]*\"[^\"]*\"/s//\"version\": \"${new_version}\"/" "${manifest_file}"
      update_version_in_lockfile "$(dirname "${manifest_file}")/package-lock.json" "${new_version}"
      ;;
  esac
  ok "${manifest_file#"${REPO_ROOT}/"} version set to ${new_version}"
}

image_of() {
  case "$1" in
    backend)  echo "${IMAGE_BACKEND}"  ;;
    frontend) echo "${IMAGE_FRONTEND}" ;;
  esac
}

# registry.local serves Traefik's self-signed certificate, hence -k.
tag_exists_in_registry() {
  local image="$1" tag="$2"
  local host="${image%%/*}" repo="${image#*/}" code
  code=$(curl -sk -o /dev/null -w '%{http_code}' -I \
    -H 'Accept: application/vnd.oci.image.index.v1+json, application/vnd.oci.image.manifest.v1+json, application/vnd.docker.distribution.manifest.list.v2+json, application/vnd.docker.distribution.manifest.v2+json' \
    "https://${host}/v2/${repo}/manifests/${tag}") || code="000"
  case "${code}" in
    200) return 0 ;;
    404) return 1 ;;
    *)   err "Registry ${host} answered HTTP ${code} for ${repo}:${tag}"; exit 1 ;;
  esac
}

# Decides the tag of a component and checks it against the registry before anything is changed.
plan_component() {
  local component="$1" current tag image
  current="$(get_version_from_manifest "${component}")" || exit 1
  [[ "${current}" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { err "Version '${current}' of ${component} is not x.y.z"; exit 1; }
  CURRENT_VERSION[${component}]="${current}"
  BUMPED[${component}]="false"
  if [[ -n "${TAG_OVERRIDE}" ]]; then
    tag="${TAG_OVERRIDE}"
  elif [[ "${SKIP_BUILD}" == "true" || "${NO_BUMP}" == "true" ]]; then
    tag="${current}"
  else
    if [[ "${MAJOR}" == "true" ]]; then
      tag="$(bump_version "${current}" major)"
    else
      tag="$(bump_version "${current}" patch)"
    fi
    BUMPED[${component}]="true"
  fi
  [[ "${tag}" =~ ^[0-9A-Za-z_][0-9A-Za-z_.-]{0,127}$ ]] || { err "Invalid tag '${tag}' for ${component}"; exit 1; }
  TAGS[${component}]="${tag}"
  log "${component}: file ${current} → tag ${tag}"
  [[ "${TAG_OVERRIDE}" == "" || "${tag}" == "${current}" ]] || \
    warn "${component}: --tag ${tag} differs from the file version ${current}; file and tag are no longer aligned"

  [[ "${DRY_RUN}" == "true" ]] && return 0
  image="$(image_of "${component}")"
  if [[ "${SKIP_BUILD}" == "true" ]]; then
    tag_exists_in_registry "${image}" "${tag}" || { err "${image}:${tag} is not in the registry; deploy without --skip-build"; exit 1; }
  elif tag_exists_in_registry "${image}" "${tag}" && [[ "${OVERWRITE_TAG}" != "true" ]]; then
    err "${image}:${tag} already exists in the registry. Deploy it as is (--skip-build), or rebuild it with --overwrite-tag."
    exit 1
  fi
}

# A failed build must not leave the file ahead of the registry.
PENDING_REVERT=""
revert_pending_bump() {
  [[ -n "${PENDING_REVERT}" ]] || return 0
  warn "Build failed: restoring ${PENDING_REVERT} to ${CURRENT_VERSION[${PENDING_REVERT}]}"
  update_version_in_manifest "${PENDING_REVERT}" "${CURRENT_VERSION[${PENDING_REVERT}]}"
}
trap revert_pending_bump EXIT

# ── Namespace + RBAC ─────────────────────────────────────────────────────────
ensure_namespace() {
  log "Ensuring namespace '${NAMESPACE}'"
  kubectl apply -f "${NAMESPACE_MANIFEST}" >/dev/null
  ok "Namespace ready"
  if [[ -f "${RBAC_MANIFEST}" ]]; then
    log "Applying RBAC (${RBAC_MANIFEST##*/})"
    kubectl apply -f "${RBAC_MANIFEST}" >/dev/null
    ok "RBAC applied"
  fi
}

# ── Secrets ──────────────────────────────────────────────────────────────────
is_optional_secret_var() {
  local item
  for item in "${OPTIONAL_SECRET_VARS[@]}"; do
    [[ "${item}" == "$1" ]] && return 0
  done
  return 1
}

# Aborts before anything is built or applied when a mapped variable is empty; only names are printed.
validate_secret_vars() {
  local component="$1"
  [[ "${SKIP_SECRETS}" == "true" ]] && return 0
  local ref="SECRETS_${component^^}"
  declare -p "${ref}" >/dev/null 2>&1 || return 0
  local -n VALIDATE_REF="${ref}"
  local secret_name key missing="" optional_missing=""
  for secret_name in "${!VALIDATE_REF[@]}"; do
    for key in ${VALIDATE_REF[${secret_name}]}; do
      [[ -n "${!key-}" ]] && continue
      if is_optional_secret_var "${key}"; then
        optional_missing+=" ${key}"
      else
        missing+=" ${key}"
      fi
    done
  done
  [[ -z "${optional_missing}" ]] || warn "Optional variables empty for '${component}':${optional_missing}"
  [[ -z "${missing}" ]] && return 0
  if [[ "${ALLOW_EMPTY}" == "true" ]]; then
    warn "Empty variables for '${component}' (--allow-empty):${missing}"
    return 0
  fi
  err "Empty or missing variables for '${component}':${missing}"
  err "  Fill them in ${ENV_SHARED_LOCAL} (or ${ENV_LOCAL}); nothing was built or applied."
  err "  Genuinely optional ones go in OPTIONAL_SECRET_VARS of ${PROJECT_ENV##*/}; --allow-empty overrides once."
  return 1
}

existing_secret_value() {
  local encoded
  encoded="$(kubectl get secret "$1" --namespace "${NAMESPACE}" -o "jsonpath={.data.$2}" 2>/dev/null)" || return 0
  [[ -n "${encoded}" ]] && printf '%s' "${encoded}" | base64 -d 2>/dev/null
  return 0
}

# Creates or updates an Opaque Secret from the given keys; kubectl apply keeps it idempotent.
# Values go through a private temp file: a --from-literal value would show up in the process list.
sync_one_secret() {
  local secret_name="$1"
  shift
  local key value current missing=0 env_file
  env_file="$(mktemp)"
  chmod 600 "${env_file}"
  for key in "$@"; do
    value="${!key-}"
    if [[ -z "${value}" ]]; then
      current="$(existing_secret_value "${secret_name}" "${key}")"
      if [[ -n "${current}" ]]; then
        warn "  · ${key} is empty: keeping the value already in Secret '${secret_name}'"
        value="${current}"
      else
        warn "  · ${key} is empty (Secret '${secret_name}')"
        missing=1
      fi
    fi
    printf '%s=%s\n' "${key}" "${value}" >> "${env_file}"
  done
  if [[ ${missing} -eq 1 ]]; then
    warn "  → Applying the Secret with empty values; fill them in infra/.env.local"
  fi

  kubectl create secret generic "${secret_name}" \
    --namespace "${NAMESPACE}" \
    --dry-run=client -o yaml \
    --from-env-file="${env_file}" \
  | kubectl apply -f - >/dev/null
  rm -f "${env_file}"
  ok "  Secret '${secret_name}' ($# keys)"
}

sync_secrets() {
  local component="$1"
  if [[ "${SKIP_SECRETS}" == "true" ]]; then
    warn "--skip-secrets set, Secrets left alone"
    return
  fi
  local ref="SECRETS_${component^^}"
  if ! declare -p "${ref}" >/dev/null 2>&1; then
    ok "  (no Secrets configured for ${component})"
    return
  fi
  log "Syncing Secrets for '${component}'"
  local -n SECRETS_REF="${ref}"
  if [[ ${#SECRETS_REF[@]} -eq 0 ]]; then
    ok "  (no Secrets configured for ${component})"
    return
  fi
  local secret_name keys
  for secret_name in "${!SECRETS_REF[@]}"; do
    keys="${SECRETS_REF[${secret_name}]}"
    # shellcheck disable=SC2086
    sync_one_secret "${secret_name}" ${keys}
  done
}

# ── Build & push ─────────────────────────────────────────────────────────────
build_and_push() {
  local component="$1"
  if [[ "${SKIP_BUILD}" == "true" ]]; then
    warn "--skip-build set, no docker build/push for '${component}'"
    return
  fi
  if [[ "${DRY_RUN}" == "true" ]]; then
    warn "dry-run: no docker build/push for '${component}'"
    return
  fi
  local image dockerfile context tag="${TAGS[${component}]}"
  case "${component}" in
    backend)
      image="${IMAGE_BACKEND}"
      dockerfile="${DOCKERFILE_BACKEND}"
      context="${CONTEXT_BACKEND}"
      # The RAG corpus (CORPUS_DIR, relative to the repo root) is copied into the build
      # context so the Dockerfile bakes it into /app/corpus; without one the folder is empty.
      rm -rf "${REPO_ROOT}/${context}/corpus"
      if [[ -n "${CORPUS_DIR:-}" && -d "${REPO_ROOT}/${CORPUS_DIR}" ]]; then
        cp -r "${REPO_ROOT}/${CORPUS_DIR}" "${REPO_ROOT}/${context}/corpus"
      else
        mkdir -p "${REPO_ROOT}/${context}/corpus"
      fi
      ;;
    frontend)
      image="${IMAGE_FRONTEND}"
      dockerfile="${DOCKERFILE_FRONTEND}"
      context="${CONTEXT_FRONTEND}"
      # The frontend Dockerfile expects nginx.conf in its context; the shared one lives in docker/.
      cp "${REPO_ROOT}/docker/frontend-nginx.conf" "${REPO_ROOT}/${context}/nginx.conf"
      ;;
  esac
  log "Build & push: ${image}:${tag}  (context: ${context})"
  ( cd "${REPO_ROOT}" && docker build --build-context commons="${REPO_ROOT}/platform-commons" \
      -t "${image}:${tag}" -f "${dockerfile}" "${context}" )
  ( cd "${REPO_ROOT}" && docker push "${image}:${tag}" )
  ok "Image available in the local registry"
}

# ── Helm ─────────────────────────────────────────────────────────────────────
helm_deploy() {
  local component="$1"
  local release values
  case "${component}" in
    backend)  release="${RELEASE_BACKEND}";  values="${VALUES_BACKEND}"  ;;
    frontend) release="${RELEASE_FRONTEND}"; values="${VALUES_FRONTEND}" ;;
  esac
  [[ -f "${values}" ]] || { err "Values file ${values} not found"; exit 1; }

  if [[ "${DRY_RUN}" == "true" ]]; then
    log "helm template ${release} (dry-run)"
    helm template "${release}" "${CHART_DIR}" \
      --namespace "${NAMESPACE}" \
      -f "${values}" \
      --set image.tag="${TAGS[${component}]}"
    ok "Template rendered (not applied)"
    return
  fi

  log "helm upgrade --install ${release}"
  # Helm 4 uses server-side apply: after a manual kubectl edit the upgrade fails on field-manager
  # conflicts unless Helm may reclaim ownership of the fields it manages.
  helm upgrade --install "${release}" "${CHART_DIR}" \
    --namespace "${NAMESPACE}" \
    -f "${values}" \
    --set image.tag="${TAGS[${component}]}" \
    --force-conflicts \
    --wait --timeout 3m
  ok "Release '${release}' deployed"
}

# ── Uninstall ────────────────────────────────────────────────────────────────
uninstall_all() {
  log "Uninstalling the helm releases of '${PROJECT}'"
  helm uninstall "${RELEASE_BACKEND}"  --namespace "${NAMESPACE}" 2>/dev/null || true
  helm uninstall "${RELEASE_FRONTEND}" --namespace "${NAMESPACE}" 2>/dev/null || true
  log "Deleting namespace '${NAMESPACE}'"
  kubectl delete namespace "${NAMESPACE}" --ignore-not-found
  ok "Cleanup finished"
}

# ── Orchestration ────────────────────────────────────────────────────────────
deploy_component() {
  local component="$1"
  printf '\n\033[1;36m═══ %s · %s ═══\033[0m\n' "${PROJECT}" "${component^^}"
  if [[ "${BUMPED[${component}]}" == "true" && "${DRY_RUN}" != "true" ]]; then
    PENDING_REVERT="${component}"
    update_version_in_manifest "${component}" "${TAGS[${component}]}"
  fi
  build_and_push "${component}"
  PENDING_REVERT=""
  [[ "${DRY_RUN}" == "true" ]] || sync_secrets "${component}"
  helm_deploy    "${component}"
}

main() {
  if [[ "${UNINSTALL}" == "true" ]]; then
    uninstall_all
    return
  fi

  if [[ -n "${TAG_OVERRIDE}" && "${COMPONENT}" == "all" ]]; then
    err "--tag applies to a single component (each one has its own version)"; exit 1
  fi
  if [[ "${MAJOR}" == "true" && ( -n "${TAG_OVERRIDE}" || "${NO_BUMP}" == "true" || "${SKIP_BUILD}" == "true" ) ]]; then
    err "--major bumps the version; it cannot be combined with --tag, --no-bump or --skip-build"; exit 1
  fi
  if [[ "${OVERWRITE_TAG}" == "true" && "${SKIP_BUILD}" == "true" ]]; then
    err "--overwrite-tag rebuilds a tag; it cannot be combined with --skip-build"; exit 1
  fi

  local components=("${COMPONENT}")
  [[ "${COMPONENT}" == "all" ]] && components=(backend frontend)

  load_env
  local c
  for c in "${components[@]}"; do validate_secret_vars "${c}" || exit 1; done
  for c in "${components[@]}"; do plan_component "${c}"; done
  [[ "${DRY_RUN}" == "true" ]] || ensure_namespace
  for c in "${components[@]}"; do deploy_component "${c}"; done

  printf '\n'
  ok "'${PROJECT}' deployed to namespace '${NAMESPACE}'"
  log "Ingress (after infra/scripts/setup-app-ingress.sh --project ${PROJECT}):"
  log "  http://${INGRESS_HOST}/   backend paths: ${INGRESS_BACKEND_PATHS:-/api}"
  log "Check: kubectl get pods -n ${NAMESPACE}"
}

main "$@"
