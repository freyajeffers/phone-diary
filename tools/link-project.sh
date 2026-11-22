#!/usr/bin/env bash
# Link this repository to the hosted Supabase project.
#
# Two secrets are required and neither is stored here:
#
#   SUPABASE_ACCESS_TOKEN   from `npx supabase login`, or create one at
#                           https://supabase.com/dashboard/account/tokens
#   SUPABASE_DB_PASSWORD    the project's database password; if it was never
#                           recorded, reset it in Dashboard → Settings → Database
#
# Usage:
#   read -rs SUPABASE_ACCESS_TOKEN && export SUPABASE_ACCESS_TOKEN
#   read -rs SUPABASE_DB_PASSWORD  && export SUPABASE_DB_PASSWORD
#   ./tools/link-project.sh
#
# The password is passed to the CLI through the environment and a quoted
# variable; it is never echoed, logged, or written to disk.
set -euo pipefail

PROJECT_REF="${PROJECT_REF:-raqtetzymzzqskhukgzp}"

: "${SUPABASE_ACCESS_TOKEN:?set SUPABASE_ACCESS_TOKEN (run: npx supabase login)}"
: "${SUPABASE_DB_PASSWORD:?set SUPABASE_DB_PASSWORD (Dashboard → Settings → Database)}"

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

echo "linking to project $PROJECT_REF"
npx --yes supabase link --project-ref "$PROJECT_REF" --password "$SUPABASE_DB_PASSWORD"

echo
echo "linked. verify with:"
echo "  npx supabase migration list      # local vs remote history"
echo "  npx supabase db push --dry-run   # show what would be applied"
echo "  npx supabase gen types typescript --linked > /tmp/db.ts"
