#!/usr/bin/env bash
# =============================================================================
# setup-project-db.sh <database> <USER_VAR> <PASSWORD_VAR>
# Creates a project's database in the shared PostgreSQL and the role that owns it.
# Called by l1-copilot/scripts/setup-l1-copilot-db.sh and wiki/scripts/setup-wiki-db.sh.
#
# The role is not a superuser and can only connect to its own database: CONNECT is
# revoked from PUBLIC on every database. The admin (POSTGRES_USER) is only used here.
#
# Idempotent: an existing database keeps its data and only changes owner, tables
# included. Running it again after editing the password in infra/.env.local rotates it.
#
# USER_VAR and PASSWORD_VAR are the names of the variables, in infra/.env.local or the
# environment, that hold the role and its password.
#
# Requires the shared Postgres reachable from the host and psql 15+ on PATH.
# PGHOST (postgres.local), PGPORT (15432), PGUSER and PGPASSWORD (POSTGRES_USER and
# POSTGRES_PASSWORD from infra/.env.local) can be overridden.
# =============================================================================

set -euo pipefail

step()  { echo -e "\n==> $*"; }
ok()    { echo "    [ok] $*"; }
fail()  { echo "    [x]  $*"; exit 1; }

[ $# -eq 3 ] || fail "Usage: $0 <database> <USER_VAR> <PASSWORD_VAR>"
DB="$1"; USER_VAR="$2"; PASSWORD_VAR="$3"

ENV_FILE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/.env.local"
if [ -f "$ENV_FILE" ]; then
  set -a; source "$ENV_FILE"; set +a
fi

: "${PGUSER:=${POSTGRES_USER:?Define POSTGRES_USER in infra/.env.local}}"
: "${PGPASSWORD:=${POSTGRES_PASSWORD:?Define POSTGRES_PASSWORD in infra/.env.local}}"
: "${PGHOST:=postgres.local}"
: "${PGPORT:=15432}"
PROJECT_ROLE="${!USER_VAR:-}"
PROJECT_PASSWORD="${!PASSWORD_VAR:-}"
[ -n "$PROJECT_ROLE" ] || fail "Define $USER_VAR in infra/.env.local"
[ -n "$PROJECT_PASSWORD" ] || fail "Define $PASSWORD_VAR in infra/.env.local"
[ "$PROJECT_ROLE" != "$PGUSER" ] || fail "$USER_VAR must not be the Postgres admin"
export PGHOST PGPORT PGUSER PGPASSWORD PROJECT_PASSWORD PGCLIENTENCODING=UTF8

step "Checking requirements..."
command -v psql >/dev/null 2>&1 || fail "psql not found on PATH."
psql -d postgres -tAc "SELECT 1" >/dev/null 2>&1 \
  || fail "Cannot connect to $PGHOST:$PGPORT as the admin. Is Rancher Desktop running and NodePort 15432 exposed?"
ok "Postgres connection OK ($PGHOST:$PGPORT)"

step "Role '$PROJECT_ROLE' and database '$DB'..."
# \getenv keeps the password out of the process list.
psql -X -q -d postgres -v ON_ERROR_STOP=1 -v role="$PROJECT_ROLE" -v db="$DB" <<'SQL'
\getenv password PROJECT_PASSWORD
SELECT format('CREATE ROLE %I', :'role') WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'role') \gexec
ALTER ROLE :"role" WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD :'password';
SELECT format('CREATE DATABASE %I OWNER %I', :'db', :'role') WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = :'db') \gexec
ALTER DATABASE :"db" OWNER TO :"role";
SELECT format('REVOKE CONNECT, TEMPORARY ON DATABASE %I FROM PUBLIC', datname) FROM pg_database WHERE datallowconn \gexec
SQL

# Tables created by the admin before the role existed. A serial's sequence follows its table.
psql -X -q -d "$DB" -v ON_ERROR_STOP=1 -v role="$PROJECT_ROLE" <<'SQL'
SELECT format('ALTER TABLE %s OWNER TO %I', c.oid::regclass, :'role')
FROM pg_class c
WHERE c.relnamespace = 'public'::regnamespace AND c.relkind IN ('r', 'p', 'v', 'm', 'S')
  AND pg_get_userbyid(c.relowner) <> :'role'
  AND NOT EXISTS (SELECT 1 FROM pg_depend d WHERE d.objid = c.oid AND d.classid = 'pg_class'::regclass
                  AND c.relkind = 'S' AND d.deptype IN ('a', 'i')) \gexec
SQL
ok "'$PROJECT_ROLE' owns '$DB' and cannot connect to any other database"
