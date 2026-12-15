#!/usr/bin/env bash
# The v1.0.0 master release gate (W14-01 §4; W04-01 WP-D10).
#
# Runs the executable Go/No-Go checklist in tools/launch/checklist.py and writes the
# evidence bundle a reviewer reads:
#
#   release-evidence-<label>.json  — every row, its status, measured value and output tail
#   release-evidence-<label>.md    — the same as a table with the verdict and blockers
#   release-evidence-<label>.txt   — the sealed summary: commit, tree state, digests of
#                                    the two files above, and the verdict
#
# The rows are: the local CI mirror (tools/check-ci.sh — Android, pgTAP, portal,
# accessibility, i18n, licence, red-team, witnessing, release plumbing, reproducible
# build), the Edge Function suites, the compiled-manifest DPC gate, WCAG 2.2 AA and the
# PII log linter, the full-lifecycle cross-phase scenario, the six quantitative SLAs, and
# the evidence-ledger rows that need a handset or a person (three-OEM HIL, 48-hour soak,
# restore drill, legal sign-off). Exit 0 means GO: every blocking row passed.
#
# It refuses to run from a dirty tree by default — a release claim made from a dirty tree
# names a commit that is not what was tested. --allow-dirty is for a working session, and
# the evidence file records the tree state either way.
#
# Usage:
#   tools/release-gate.sh [--base URL] [--allow-dirty] [--exclude ID,ID]
#                         [--label v1.0.0] [--evidence-dir DIR]
#
# --base is the local portal origin the lifecycle and SSR/SLA rows run against
# (default http://127.0.0.1:8091). Start one from this checkout first:
#     (cd portal && PORT=8091 ./run.sh)
# and the sign-policy Edge Function (needed by the lifecycle publish step):
#     npx supabase functions serve sign-policy --env-file supabase/functions/.env.local
set -uo pipefail

HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
ROOT=$(cd "$HERE/.." && pwd)
cd "$ROOT"

BASE=${PD_PORTAL_BASE:-http://127.0.0.1:8091}
LABEL=${PD_RELEASE_LABEL:-v1.0.0}
EVIDENCE_DIR=${PD_RELEASE_EVIDENCE_DIR:-$ROOT/release-evidence}
ALLOW_DIRTY=0
EXCLUDE=""

usage() {
  sed -n '2,30p' "$0" >&2
}

while [ $# -gt 0 ]; do
  case "$1" in
    --base)
      [ $# -ge 2 ] || { echo "error: --base needs a URL" >&2; exit 2; }
      BASE=$2
      shift 2
      ;;
    --label)
      [ $# -ge 2 ] || { echo "error: --label needs a value" >&2; exit 2; }
      LABEL=$2
      shift 2
      ;;
    --evidence-dir)
      [ $# -ge 2 ] || { echo "error: --evidence-dir needs a path" >&2; exit 2; }
      EVIDENCE_DIR=$2
      shift 2
      ;;
    --exclude)
      [ $# -ge 2 ] || { echo "error: --exclude needs a comma-separated list" >&2; exit 2; }
      EXCLUDE=$2
      shift 2
      ;;
    --allow-dirty)
      ALLOW_DIRTY=1
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "error: unknown argument: $1" >&2
      usage
      exit 2
      ;;
  esac
done

TREE_STATE=clean
if [ -n "$(git status --porcelain=v1 --untracked-files=all 2>/dev/null)" ]; then
  TREE_STATE=dirty
  if [ "$ALLOW_DIRTY" != "1" ]; then
    echo "error: release gate requires a clean checkout; commit or stash first." >&2
    echo "       (use --allow-dirty for a working gate run; the evidence will say so)" >&2
    exit 2
  fi
fi

COMMIT=$(git rev-parse HEAD 2>/dev/null || echo unknown)

if ! python3 tools/launch/checklist.py verify-definition; then
  echo "error: checklist definition is not sound; refusing to run a gate that cannot mean what it says." >&2
  exit 2
fi

mkdir -p "$EVIDENCE_DIR" || exit 2
JSON="$EVIDENCE_DIR/release-evidence-$LABEL.json"
MD="$EVIDENCE_DIR/release-evidence-$LABEL.md"
TXT="$EVIDENCE_DIR/release-evidence-$LABEL.txt"

exclude_args=()
if [ -n "$EXCLUDE" ]; then
  exclude_args=(--exclude "$EXCLUDE")
fi

echo "== v1.0.0 release gate (label $LABEL, commit ${COMMIT:0:12}, tree $TREE_STATE) =="
echo "   portal: $BASE"
echo "   evidence: $TXT"
echo

python3 tools/launch/checklist.py run \
  --base "$BASE" \
  --json "$JSON" \
  --markdown "$MD" \
  "${exclude_args[@]}"
status=$?

VERDICT="NO_GO"
PASSED=0
FAILED=0
NOT_RUN=0
BLOCKERS=""
if [ -s "$JSON" ]; then
  VERDICT=$(python3 -c 'import json,sys;print(json.load(open(sys.argv[1]))["verdict"])' "$JSON" 2>/dev/null || echo NO_GO)
  PASSED=$(python3 -c 'import json,sys;print(json.load(open(sys.argv[1]))["passed"])' "$JSON" 2>/dev/null || echo 0)
  FAILED=$(python3 -c 'import json,sys;print(json.load(open(sys.argv[1]))["failed"])' "$JSON" 2>/dev/null || echo 0)
  NOT_RUN=$(python3 -c 'import json,sys;print(json.load(open(sys.argv[1]))["not_run"])' "$JSON" 2>/dev/null || echo 0)
  BLOCKERS=$(python3 -c 'import json,sys;print(", ".join(json.load(open(sys.argv[1]))["blockers"]))' "$JSON" 2>/dev/null || echo "")
fi

sum_of() {
  if [ -f "$1" ]; then
    sha256sum "$1" | awk '{print $1}'
  else
    echo "missing"
  fi
}

{
  echo "Phone Diary release evidence — $LABEL"
  echo "generated_at: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "commit: $COMMIT"
  echo "tree: $TREE_STATE"
  echo "gate: tools/release-gate.sh (tools/launch/checklist.py)"
  echo "verdict: $VERDICT"
  echo "rows: $PASSED PASS, $FAILED FAIL, $NOT_RUN NOT_RUN"
  echo "blockers: ${BLOCKERS:-none}"
  if [ "$TREE_STATE" = "dirty" ]; then
    echo "tree_note: this run was made with --allow-dirty; the verdict names the working tree, not a committed revision"
  fi
  echo "checklist_json_sha256: $(sum_of "$JSON")"
  echo "checklist_markdown_sha256: $(sum_of "$MD")"
  echo "checklist_json: $JSON"
  echo "checklist_markdown: $MD"
  echo "---"
  echo "GO requires every row PASS (including the evidence-ledger rows for HIL, soak, restore"
  echo "drill and legal sign-off). The sealed digests above let a release record refer to this"
  echo "exact set of results; sign this file with the release key if the record needs a"
  echo "person's signature as well."
} > "$TXT"

echo
echo "release evidence written to:"
echo "  $TXT"
echo "  $JSON"
echo "  $MD"
echo "VERDICT: $VERDICT"
if [ "$VERDICT" = "GO" ] && [ "$status" -eq 0 ]; then
  exit 0
fi
exit 1
