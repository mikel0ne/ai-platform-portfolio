#!/usr/bin/env bash
# =============================================================================
# setup-l1-copilot-db.sh
# Creates the empty `l1_copilot` database in the shared PostgreSQL. The tables are
# not its business: the backend migrates the schema with Flyway when it starts.
#
# One database per project inside the cluster's single Postgres engine
# (see infra/INFRA.md and l1-copilot/docs/infraestructura/03-infra-compartida.md).
#
# Idempotent: the database is only created when missing, and an existing one is
# never touched. The demo data is loaded apart, with seed-l1-copilot-db.sh, once
# the backend has created the tables.
#
# Requires:
#   - The shared Postgres reachable from the host (postgres.local:15432 by
#     default, NodePort of the Postgres in the `infra` namespace).
#   - psql on PATH.
#
# Credentials come from infra/.env.local when present: POSTGRES_USER and
# POSTGRES_PASSWORD are mapped to PGUSER and PGPASSWORD.
#
# Environment variables (with defaults):
#   PGHOST      (default: postgres.local)
#   PGPORT      (default: 15432)
#   PGUSER      (default: POSTGRES_USER from infra/.env.local)
#   PGPASSWORD  (default: POSTGRES_PASSWORD from infra/.env.local, required)
#   PROJECT_DB  (default: l1_copilot)
# =============================================================================

set -euo pipefail

ENV_FILE="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)/infra/.env.local"
if [ -f "$ENV_FILE" ]; then
  set -a; source "$ENV_FILE"; set +a
fi

# Map POSTGRES_* (Spring/Kubernetes) to PG* (psql) unless PG* are already set
: "${PGUSER:=${POSTGRES_USER:?Define POSTGRES_USER in infra/.env.local}}"
: "${PGPASSWORD:=${POSTGRES_PASSWORD:?Define POSTGRES_PASSWORD in infra/.env.local}}"
: "${PGHOST:=postgres.local}"
: "${PGPORT:=15432}"
: "${PROJECT_DB:=l1_copilot}"
export PGHOST PGPORT PGUSER PGPASSWORD

if [ $# -gt 0 ]; then
  echo "Usage: $0 (no arguments; creates database $PROJECT_DB when missing)"
  case "$1" in -h|--help) exit 0 ;; *) exit 1 ;; esac
fi

step()  { echo -e "\n==> $*"; }
ok()    { echo "    [ok] $*"; }
warn()  { echo "    [!]  $*"; }
fail()  { echo "    [x]  $*"; exit 1; }

# -----------------------------------------------------------------------------
# 0. Requirements
# -----------------------------------------------------------------------------
step "Checking requirements..."
command -v psql >/dev/null 2>&1 || fail "psql not found on PATH."

if ! psql -d postgres -tAc "SELECT 1" >/dev/null 2>&1; then
  fail "Cannot connect to $PGHOST:$PGPORT as $PGUSER. Is Rancher Desktop running and NodePort 15432 exposed?"
fi
ok "Postgres connection OK ($PGHOST:$PGPORT as $PGUSER)"

# -----------------------------------------------------------------------------
# 1. Create the project database (idempotent)
# -----------------------------------------------------------------------------
step "Creating database '$PROJECT_DB' (if missing)..."

DB_EXISTS=$(psql -d postgres -tAc "SELECT 1 FROM pg_database WHERE datname='$PROJECT_DB';")

if [ "$DB_EXISTS" = "1" ]; then
  warn "Database '$PROJECT_DB' already exists."
else
  psql -d postgres -c "CREATE DATABASE $PROJECT_DB OWNER $PGUSER;"
  ok "Database '$PROJECT_DB' created"
fi

cat <<EOF

============================================================
  L1 Copilot database exists
============================================================
  External host (host)      : $PGHOST:$PGPORT
  Internal host (in-cluster): postgres.infra.svc.cluster.local:5432
  Database                  : $PROJECT_DB
  User                      : $PGUSER
------------------------------------------------------------
  JDBC URL for the backend (prod profile):
  jdbc:postgresql://postgres.infra.svc.cluster.local:5432/$PROJECT_DB
============================================================
  Next: deploy the backend (it creates the tables), then load the demo data:
  bash l1-copilot/scripts/seed-l1-copilot-db.sh
============================================================
EOF
