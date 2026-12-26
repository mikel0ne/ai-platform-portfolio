#!/usr/bin/env bash
# =============================================================================
# setup-l1-copilot-db.sh
# Creates the empty `l1_copilot` database in the shared PostgreSQL and its own role
# (L1_COPILOT_DB_USER / L1_COPILOT_DB_PASSWORD in infra/.env.local). The tables are
# not its business: the backend migrates the schema with Flyway when it starts.
#
# Idempotent, and it never touches the data: see infra/scripts/setup-project-db.sh.
# The demo data is loaded apart, with seed-l1-copilot-db.sh, once the backend has
# created the tables.
# =============================================================================

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
bash "$ROOT/infra/scripts/setup-project-db.sh" l1_copilot L1_COPILOT_DB_USER L1_COPILOT_DB_PASSWORD

echo
echo "Next: deploy the backend (it creates the tables), then load the demo data:"
echo "  bash l1-copilot/scripts/seed-l1-copilot-db.sh"
