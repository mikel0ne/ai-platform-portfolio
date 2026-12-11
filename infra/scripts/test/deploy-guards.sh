#!/usr/bin/env bash
# Runs deploy.sh against fake kubectl/helm/docker shims in a temp dir: no cluster is touched.
# Usage: bash infra/scripts/test/deploy-guards.sh   (DEPLOY_SCRIPT=<path> tests another copy)
set -uo pipefail

SRC_SCRIPT="${DEPLOY_SCRIPT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/deploy.sh}"
TMP_BASE="$(cygpath -u "$(cygpath -w -l "${TEMP:-/tmp}")" 2>/dev/null || echo "${TMPDIR:-/tmp}")"
WORK="${TMP_BASE}/deploy-guards.$$"
if ! { mkdir "${WORK}" && cd "${WORK}"; } 2>/dev/null; then
  rm -rf "${WORK}" 2>/dev/null
  WORK="$(dirname "${SRC_SCRIPT}")/test/.work.$$"
  mkdir "${WORK}" || exit 1
fi
trap 'cd /; rm -rf "${WORK}"' EXIT
FAILURES=0

setup_tree() {
  rm -rf "${WORK}/tree" "${WORK}/bin"
  local t="${WORK}/tree" b="${WORK}/bin"
  # Relative mkdir -p: with Git Bash on Windows an absolute one fails on the already existing %TEMP% ancestor.
  ( cd "${WORK}" && mkdir -p tree/infra/scripts tree/infra/projects tree/infra/charts/generic-app tree/demo/backend tree/demo/frontend tree/demo/corpus tree/docker bin )
  : > "${t}/demo/corpus/doc.md"
  cp "${SRC_SCRIPT}" "${t}/infra/scripts/deploy.sh"
  printf '<project>\n  <parent>\n    <version>4.1.2</version>\n  </parent>\n  <version>1.0.0</version>\n</project>\n' > "${t}/demo/backend/pom.xml"
  printf '{\n  "name": "demo",\n  "version": "0.3.2"\n}\n' > "${t}/demo/frontend/package.json"
  printf '{\n  "name": "demo",\n  "version": "0.3.2",\n  "packages": {\n    "": {\n      "name": "demo",\n      "version": "0.3.2"\n    },\n    "node_modules/x": {\n      "version": "0.3.2"\n    }\n  }\n}\n' > "${t}/demo/frontend/package-lock.json"
  : > "${t}/docker/frontend-nginx.conf"
  : > "${t}/infra/values-demo-frontend.yaml"
  : > "${t}/infra/namespace-demo.yaml"
  : > "${t}/infra/values-demo-backend.yaml"
  cat > "${t}/infra/projects/demo.env" <<'DESC'
NAMESPACE="demo"
INGRESS_HOST="demo.local"
IMAGE_BACKEND="registry.local/demo-backend"
IMAGE_FRONTEND="registry.local/demo-frontend"
CONTEXT_BACKEND="demo/backend"; DOCKERFILE_BACKEND="docker/backend.Dockerfile"
CONTEXT_FRONTEND="demo/frontend"; DOCKERFILE_FRONTEND="docker/frontend.Dockerfile"
CORPUS_DIR="demo/corpus"
OPTIONAL_SECRET_VARS=(OPT_KEY)
declare -gA SECRETS_BACKEND=(
  [demo-main]="REQ_USER REQ_PASS"
  [demo-opt]="OPT_KEY"
)
declare -gA SECRETS_FRONTEND=()
DESC
  cat > "${b}/kubectl" <<'SHIM'
#!/usr/bin/env bash
echo "kubectl $*" >> "${CALLS_LOG}"
case "$1 $2" in
  "get secret")
    key="${!#}"; key="${key##*.data.}"; key="${key%\}}"
    [[ -f "${EXISTING_FILE:-/nonexistent}" ]] && sed -n "s/^${key}=//p" "${EXISTING_FILE}"
    exit 0 ;;
  "create secret")
    for a in "$@"; do [[ "$a" == --from-env-file=* ]] && cat "${a#--from-env-file=}"; done ;;
  "apply -f")
    [[ "$3" == "-" ]] && cat >> "${APPLIED_FILE}" ;;
esac
exit 0
SHIM
  printf '#!/usr/bin/env bash\necho "helm $*" >> "${CALLS_LOG}"\nexit 0\n' > "${b}/helm"
  # DOCKER_FAIL=build makes docker build fail, to check that a bumped file is restored.
  printf '#!/usr/bin/env bash\necho "docker $*" >> "${CALLS_LOG}"\n[[ "$1" == "${DOCKER_FAIL:-}" ]] && exit 1\nexit 0\n' > "${b}/docker"
  # Fake registry: 200 for the "repo:tag" entries listed in REGISTRY_TAGS, 404 otherwise.
  cat > "${b}/curl" <<'SHIM'
#!/usr/bin/env bash
url="${!#}"; repo="${url#*/v2/}"; repo="${repo%%/manifests/*}"; tag="${url##*/manifests/}"
[[ " ${REGISTRY_TAGS:-} " == *" ${repo}:${tag} "* ]] && printf 200 || printf 404
SHIM
  chmod +x "${b}"/*
  : > "${WORK}/calls.log"; : > "${WORK}/applied.txt"
}

run_deploy() {
  run_raw --component backend --tag 9.9.9 "$@"
}

run_raw() {
  PATH="${WORK}/bin:${PATH}" CALLS_LOG="${WORK}/calls.log" APPLIED_FILE="${WORK}/applied.txt" \
    EXISTING_FILE="${EXISTING_FILE:-}" REGISTRY_TAGS="${REGISTRY_TAGS:-}" DOCKER_FAIL="${DOCKER_FAIL:-}" \
    bash "${WORK}/tree/infra/scripts/deploy.sh" --project demo "$@" \
    > "${WORK}/out.txt" 2>&1
}

check() {
  local name="$1" cond="$2"
  if eval "${cond}"; then
    printf 'PASS  %s\n' "${name}"
  else
    printf 'FAIL  %s\n' "${name}"; FAILURES=$((FAILURES + 1))
    sed 's/^/      | /' "${WORK}/out.txt" "${WORK}/calls.log"
  fi
}

calls_match() { grep -qE "$1" "${WORK}/calls.log"; }

# (a) required variable empty: abort, nothing touched, no values leaked
setup_tree
printf 'REQ_USER=alice\nREQ_PASS=\nOPT_KEY=\n' > "${WORK}/tree/infra/.env.local"
run_deploy; rc=$?
check "a: exit code is not 0"                    '[[ ${rc} -ne 0 ]]'
check "a: no kubectl/helm/docker call at all"    '[[ ! -s "${WORK}/calls.log" ]]'
check "a: error names the variable and the file" 'grep -q "REQ_PASS" "${WORK}/out.txt" && grep -q ".env.local" "${WORK}/out.txt"'
check "a: the set variable is not listed"        '! grep -q "REQ_USER" "${WORK}/out.txt"'

# (b) only the optional one is empty: warns and continues
setup_tree
printf 'REQ_USER=alice\nREQ_PASS=secret-pass\nOPT_KEY=\n' > "${WORK}/tree/infra/.env.local"
run_deploy; rc=$?
check "b: exit code 0"                           '[[ ${rc} -eq 0 ]]'
check "b: warns about the optional variable"     'grep -q "Optional variables empty.*OPT_KEY" "${WORK}/out.txt"'
check "b: helm upgrade ran"                      'calls_match "^helm upgrade"'

# (c) --allow-empty degrades the error to a warning
setup_tree
printf 'REQ_USER=alice\nREQ_PASS=\nOPT_KEY=\n' > "${WORK}/tree/infra/.env.local"
run_deploy --allow-empty; rc=$?
check "c: exit code 0"                           '[[ ${rc} -eq 0 ]]'
check "c: warns with --allow-empty"              'grep -q "allow-empty.*REQ_PASS" "${WORK}/out.txt"'
check "c: helm upgrade ran"                      'calls_match "^helm upgrade"'

# (d) everything present: normal flow, secrets applied, order build -> secrets -> helm
setup_tree
printf 'REQ_USER=alice\nREQ_PASS=secret-pass\nOPT_KEY=optval\n' > "${WORK}/tree/infra/.env.local"
run_deploy; rc=$?
check "d: exit code 0"                           '[[ ${rc} -eq 0 ]]'
check "d: no warnings about empty values"        '! grep -qi "empty" "${WORK}/out.txt"'
check "d: docker build+push and helm ran"        'calls_match "^docker build" && calls_match "^docker push" && calls_match "^helm upgrade"'
check "d: both secrets applied with their values" 'grep -q "^REQ_PASS=secret-pass$" "${WORK}/applied.txt" && grep -q "^OPT_KEY=optval$" "${WORK}/applied.txt"'

# (e) an existing non-empty cluster value is not overwritten by an empty one
setup_tree
printf 'REQ_USER=alice\nREQ_PASS=\nOPT_KEY=\n' > "${WORK}/tree/infra/.env.local"
printf 'REQ_PASS=%s\nOPT_KEY=\n' "$(printf 'cluster-pass' | base64)" > "${WORK}/existing.txt"
EXISTING_FILE="${WORK}/existing.txt" run_deploy --allow-empty; rc=$?
check "e: exit code 0"                           '[[ ${rc} -eq 0 ]]'
check "e: cluster value kept in the applied Secret" 'grep -q "^REQ_PASS=cluster-pass$" "${WORK}/applied.txt"'
check "e: warns that the value is kept"          'grep -q "REQ_PASS is empty: keeping" "${WORK}/out.txt"'
check "e: the value is never printed"            '! grep -q "cluster-pass" "${WORK}/out.txt"'
check "e: still-empty optional key stays empty"  'grep -q "^OPT_KEY=$" "${WORK}/applied.txt"'

# ── Versioning ───────────────────────────────────────────────────────────────
ENV_OK='REQ_USER=alice\nREQ_PASS=secret-pass\nOPT_KEY=optval\n'
pom_version() { awk '/<parent>/{p=1} /<\/parent>/{p=0; next} !p && /<version>/{gsub(/.*<version>|<\/version>.*/, ""); print; exit}' "${WORK}/tree/demo/backend/pom.xml"; }
pkg_version() { sed -n 's/.*"version": "\([^"]*\)".*/\1/p' "${WORK}/tree/demo/frontend/package.json"; }

# (f) default: each component bumps the LAST number of its own file and is deployed with that tag
setup_tree; printf "${ENV_OK}" > "${WORK}/tree/infra/.env.local"
run_raw --component all; rc=$?
check "f: exit code 0"                              '[[ ${rc} -eq 0 ]]'
check "f: backend pom 1.0.0 -> 1.0.1, parent intact" '[[ "$(pom_version)" == 1.0.1 ]] && grep -q "<version>4.1.2</version>" "${WORK}/tree/demo/backend/pom.xml"'
check "f: frontend package.json 0.3.2 -> 0.3.3"     '[[ "$(pkg_version)" == 0.3.3 ]]'
check "f: package-lock root versions follow, dependencies intact" '[[ "$(grep -c "\"version\": \"0.3.3\"" "${WORK}/tree/demo/frontend/package-lock.json")" == 2 ]] && grep -q "\"version\": \"0.3.2\"" "${WORK}/tree/demo/frontend/package-lock.json"'
check "f: backend pushed and deployed as 1.0.1"     'calls_match "^docker push registry.local/demo-backend:1.0.1$" && calls_match "upgrade --install demo-backend .*image.tag=1.0.1"'
check "f: frontend uses its own version, not the backend one" 'calls_match "^docker push registry.local/demo-frontend:0.3.3$" && calls_match "upgrade --install demo-frontend .*image.tag=0.3.3" && ! calls_match "demo-frontend:1\."'

# (g) --major bumps the middle number and resets the last; the first one never changes
setup_tree; printf "${ENV_OK}" > "${WORK}/tree/infra/.env.local"
run_raw --component frontend --major; rc=$?
check "g: --major 0.3.2 -> 0.4.0 in file and tag"   '[[ ${rc} -eq 0 && "$(pkg_version)" == 0.4.0 ]] && calls_match "demo-frontend:0.4.0$"'
setup_tree; printf "${ENV_OK}" > "${WORK}/tree/infra/.env.local"
run_raw --component backend --major; rc=$?
check "g: --major 1.0.0 -> 1.1.0, never 2.x"       '[[ ${rc} -eq 0 && "$(pom_version)" == 1.1.0 ]] && calls_match "demo-backend:1.1.0$" && ! calls_match "demo-backend:2\."'

# (h) the bumped tag already exists: refused before touching the file or building
setup_tree; printf "${ENV_OK}" > "${WORK}/tree/infra/.env.local"
REGISTRY_TAGS="demo-backend:1.0.1" run_raw --component backend; rc=$?
check "h: existing tag refused"                     '[[ ${rc} -ne 0 ]] && grep -q "already exists in the registry" "${WORK}/out.txt" && ! calls_match "^docker build" && ! calls_match "^helm upgrade"'
check "h: file left at 1.0.0"                       '[[ "$(pom_version)" == 1.0.0 ]]'
REGISTRY_TAGS="demo-backend:1.0.1" run_raw --component backend --overwrite-tag; rc=$?
check "h: --overwrite-tag rebuilds it"              '[[ ${rc} -eq 0 ]] && calls_match "^docker push registry.local/demo-backend:1.0.1$"'

# (i) --no-bump builds the file version only while that tag is absent
setup_tree; printf "${ENV_OK}" > "${WORK}/tree/infra/.env.local"
run_raw --component backend --no-bump; rc=$?
check "i: --no-bump builds 1.0.0, file unchanged"   '[[ ${rc} -eq 0 && "$(pom_version)" == 1.0.0 ]] && calls_match "^docker push registry.local/demo-backend:1.0.0$"'
setup_tree; printf "${ENV_OK}" > "${WORK}/tree/infra/.env.local"
REGISTRY_TAGS="demo-backend:1.0.0" run_raw --component backend --no-bump; rc=$?
check "i: --no-bump on an existing tag is refused"  '[[ ${rc} -ne 0 ]] && ! calls_match "^docker build"'

# (j) --skip-build deploys an existing tag as is, never bumps
setup_tree; printf "${ENV_OK}" > "${WORK}/tree/infra/.env.local"
REGISTRY_TAGS="demo-backend:1.0.0" run_raw --component backend --skip-build; rc=$?
check "j: --skip-build deploys 1.0.0 untouched"     '[[ ${rc} -eq 0 && "$(pom_version)" == 1.0.0 ]] && ! calls_match "^docker" && calls_match "image.tag=1.0.0"'
setup_tree; printf "${ENV_OK}" > "${WORK}/tree/infra/.env.local"
run_raw --component backend --skip-build; rc=$?
check "j: --skip-build of a missing tag is refused" '[[ ${rc} -ne 0 ]] && ! calls_match "^helm upgrade"'

# (k) --tag is single-component only; --bump is gone; flag conflicts are refused
setup_tree; printf "${ENV_OK}" > "${WORK}/tree/infra/.env.local"
run_raw --component all --tag 2.0.0; rc=$?
check "k: --tag with all is rejected"               '[[ ${rc} -ne 0 ]] && ! calls_match "^docker build"'
run_raw --component backend --tag 2.0.0 --major; rc=$?
check "k: --tag with --major is rejected"           '[[ ${rc} -ne 0 ]] && ! calls_match "^docker build"'
run_raw --component backend --bump patch; rc=$?
check "k: legacy --bump is rejected"                '[[ ${rc} -ne 0 ]] && ! calls_match "^docker build"'

# (l) a failed build puts the file back, so it never runs ahead of the registry
setup_tree; printf "${ENV_OK}" > "${WORK}/tree/infra/.env.local"
DOCKER_FAIL=build run_raw --component backend; rc=$?
check "l: build failure restores the file"          '[[ ${rc} -ne 0 && "$(pom_version)" == 1.0.0 ]] && ! calls_match "^helm upgrade"'

# (m) --dry-run changes nothing and builds nothing
setup_tree; printf "${ENV_OK}" > "${WORK}/tree/infra/.env.local"
run_raw --component all --dry-run; rc=$?
check "m: dry-run: no file change, no docker, no kubectl" '[[ ${rc} -eq 0 && "$(pom_version)" == 1.0.0 && "$(pkg_version)" == 0.3.2 ]] && ! calls_match "^(docker|kubectl)"'
check "m: dry-run renders the bumped tags"          'calls_match "^helm template demo-backend .*image.tag=1.0.1" && calls_match "^helm template demo-frontend .*image.tag=0.3.3"'

printf '\n%s failure(s)\n' "${FAILURES}"
[[ ${FAILURES} -eq 0 ]]
