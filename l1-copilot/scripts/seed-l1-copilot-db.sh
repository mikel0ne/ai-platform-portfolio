#!/usr/bin/env bash
# =============================================================================
# seed-l1-copilot-db.sh
# Truncates and reloads the demo seed of the `l1_copilot` database.
#
# backend/src/main/resources/data-postgresql.sql already truncates tickets and
# orders, deletes users and inserts again, so it is idempotent and can be run
# as often as needed.
#
# Requires:
#   - The shared Postgres reachable from the host (postgres.local:15432 by
#     default, NodePort of the Postgres in the `infra` namespace).
#   - psql on PATH (PostgreSQL for Windows or the WSL package).
#
# Credentials come from infra/.env.local when present: the role of the project,
# L1_COPILOT_DB_USER and L1_COPILOT_DB_PASSWORD, is mapped to PGUSER and PGPASSWORD.
#
# Environment variables (with defaults):
#   PGHOST      (default: postgres.local)
#   PGPORT      (default: 15432)
#   PGUSER      (default: L1_COPILOT_DB_USER from infra/.env.local)
#   PGPASSWORD  (default: L1_COPILOT_DB_PASSWORD from infra/.env.local, required)
#   PGDATABASE  (default: l1_copilot)
# =============================================================================

set -euo pipefail

ENV_FILE="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)/infra/.env.local"
if [ -f "$ENV_FILE" ]; then
  set -a; source "$ENV_FILE"; set +a
fi

: "${PGUSER:=${L1_COPILOT_DB_USER:?Define L1_COPILOT_DB_USER in infra/.env.local}}"
: "${PGPASSWORD:=${L1_COPILOT_DB_PASSWORD:?Define L1_COPILOT_DB_PASSWORD in infra/.env.local}}"
: "${PGHOST:=postgres.local}"
: "${PGPORT:=15432}"
: "${PGDATABASE:=l1_copilot}"
# Native Windows psql takes client_encoding from the ANSI codepage unless it is set,
# and reads the UTF-8 SQL as Latin1 ("García" -> "GarcÃ­a"). Forcing UTF8 avoids it
# whatever the codepage of the calling console.
PGCLIENTENCODING=UTF8
export PGHOST PGPORT PGUSER PGDATABASE PGPASSWORD PGCLIENTENCODING

SEED_FILE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/backend/src/main/resources/data-postgresql.sql"

step()  { echo -e "\n==> $*"; }
ok()    { echo "    [ok] $*"; }
fail()  { echo "    [x]  $*"; exit 1; }

command -v psql >/dev/null 2>&1 || fail "psql not found on PATH."
[ -f "$SEED_FILE" ] || fail "$SEED_FILE not found."

[ "$(psql -tAc "SELECT to_regclass('public.tickets') IS NOT NULL;")" = "t" ] \
  || fail "$PGDATABASE has no tables yet: start the backend once, it creates them."

step "Reloading the seed into $PGDATABASE@$PGHOST:$PGPORT"
psql -v ON_ERROR_STOP=1 -f "$SEED_FILE"

ROWS=$(psql -tAc "SELECT COUNT(*) FROM orders;")
ok "Seed loaded: $ROWS orders in table orders"
