#!/usr/bin/env bash
# =============================================================================
# setup-wiki-db.sh
# Creates the empty `wiki` database in the shared PostgreSQL and its own role
# (WIKI_DB_USER / WIKI_DB_PASSWORD in infra/.env.local). It applies no schema:
# Wiki.js migrates its own on startup (see infra/scripts/08-setup-wikijs.sh, which
# deploys the pod after this script).
#
# Idempotent, and it never touches the data: see infra/scripts/setup-project-db.sh.
# =============================================================================

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
bash "$ROOT/infra/scripts/setup-project-db.sh" wiki WIKI_DB_USER WIKI_DB_PASSWORD

echo
echo "Next: bash infra/scripts/08-setup-wikijs.sh (deploys the pod, which migrates the Wiki.js schema)"
