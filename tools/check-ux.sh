#!/usr/bin/env bash
# Every gate the UX review produced, in one command:
#   - pgTAP      the data guarantees behind the sentences the portal shows
#   - portal e2e the portal's own behaviours (sign-in, limits, publish, styles)
#   - first run  the path a parent who has never used it actually walks
#   - home check  "is she home" — the answer, and its refusal to guess
#   - units      the small renderers whose output is a claim ("24h 60m" was real)
#
# Refuses to run against an instance pointed at a non-local database, because these
# tests create accounts and families.
set -uo pipefail

# These scripts publish to the one seeded device. Two of them at once (a gate run and a
# limit run, say) each read current_revision, publish, and then assert their own
# expectation about a counter the other one just moved — which fails as though publishing
# were broken. Serialise instead of guessing.
if command -v flock >/dev/null 2>&1; then
  exec 9>"${TMPDIR:-/tmp}/phone-diary-device-tests.lock"
  # Bounded: a leaked holder (historically the portal itself, via an inherited fd) used to
  # block every later gate with no output at all. Waiting is fine; waiting silently is not.
  if ! flock -w 120 9; then
    echo "error: another device test has held the lock for 2 minutes." >&2
    echo "  holders: $(for f in /proc/[0-9]*/fd/*; do [ "$(readlink "$f" 2>/dev/null)" = "${TMPDIR:-/tmp}/phone-diary-device-tests.lock" ] && echo "${f#/proc/}"; done 2>/dev/null | cut -d/ -f1 | sort -u | tr '\n' ' ')" >&2
    echo "  kill the stale holder, or wait for it to finish." >&2
    exit 1
  fi
fi
cd "$(dirname "$0")/.."

# The local dev portal, not the systemd unit: the unit serves the hosted project from
# hosted.env, and these tests create accounts and families. Pointing here by default
# meant the gate was really testing whichever process happened to hold 8091.
# These gates write real rows, so they must run against a LOCAL portal. 8090 is the
# user service and is deliberately pointed at the hosted project; a dev portal on
# 8091 is the test target. The target check below fails closed if that is not true.
BASE=${BASE:-http://127.0.0.1:8091}
fail=0
portal_pid=""

cleanup() {
  local status=$?
  if [ -n "$portal_pid" ] && kill -0 "$portal_pid" 2>/dev/null; then
    kill "$portal_pid" 2>/dev/null || true
    for _ in $(seq 1 20); do
      kill -0 "$portal_pid" 2>/dev/null || break
      sleep 0.2
    done
    kill -KILL "$portal_pid" 2>/dev/null || true
  fi
  flock -u 9 2>/dev/null || true
  exit "$status"
}
trap cleanup EXIT

# Nothing listening is not a failure: this script can start the build in this tree, and
# refusing here meant a clean checkout could not run its own gate — it printed the very
# command it was able to run itself. A portal that *is* listening still gets its target
# checked below, so one pointed at a hosted project is refused rather than replaced.
port=$(sed -E 's|.*:([0-9]+).*|\1|' <<<"$BASE")

health_target() {
  python3 -c 'import json,sys;print(json.load(sys.stdin).get("target",""))' <<<"$1" 2>/dev/null || echo ""
}
start_portal() {
  # Keep the server as a direct child so cleanup can terminate exactly the process this
  # gate started. Closing every inherited descriptor prevents a pipe or flock from
  # surviving after the gate reports its verdict.
  (
    cd portal
    exec env PORT="$port" setsid ./run.sh </dev/null >/tmp/check-ux-portal.log 2>&1 9>&-
  ) &
  portal_pid=$!
}
# A portal that is restarting answers nothing, a half-written body, or a health document
# without a target for a second or two. Waiting briefly turns that into a normal start
# instead of a reported foreign target — which is what "reports target 'unknown'" was.
wait_ready() {
  for _ in $(seq 1 60); do
    sleep 0.5
    health=$(curl -s "$BASE/health/detail" 2>/dev/null || true)
    target=$(health_target "$health")
    [ -n "$target" ] && return 0
  done
  return 1
}

health=$(curl -s "$BASE/health/detail" 2>/dev/null || true)
target=$(health_target "$health")

if [ -z "$target" ]; then
  # Something may be listening but not answering properly. If it is this tree's own dev
  # portal — the usual cause is a process left over from an earlier step — replace it;
  # that is the same decision as the commit check below, made for a process too old to
  # report a commit at all.
  pid=$(ss -ltnp 2>/dev/null | grep ":${port} " | grep -o 'pid=[0-9]*' | cut -d= -f2 | head -1)
  own=0
  if [ -n "$pid" ]; then
    cmd=$(tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null || true)
    cwd=$(readlink "/proc/$pid/cwd" 2>/dev/null || true)
    [[ "$cmd" == *"node src/index.js"* && "$cwd" == *"/phone-diary/portal" ]] && own=1
  fi
  if [ "$own" = "1" ]; then
    echo "note: port $port holds a stale dev portal (no usable /health) — replacing it"
    kill "$pid" 2>/dev/null || true
    for _ in $(seq 1 20); do [ -d "/proc/$pid" ] || break; sleep 0.2; done
  elif [ -n "$pid" ]; then
    echo "error: port $port is held by pid $pid, which is not this tree's portal and" >&2
    echo "  reports no target. Refusing to test it; stop it or pass BASE." >&2
    exit 1
  else
    echo "note: nothing on $BASE — starting the portal from this tree"
  fi
  start_portal
  if ! wait_ready; then
    echo "error: the portal on $BASE did not answer /health/detail with a target." >&2
    echo "  see /tmp/check-ux-portal.log" >&2
    exit 1
  fi
fi

if [ "$target" != "127.0.0.1" ] && [ "$target" != "localhost" ]; then
  echo "error: $BASE reports target '$target'; start a local portal and pass BASE." >&2
  echo "  (cd portal && PORT=$port ./run.sh &) ; BASE=http://127.0.0.1:$port $0" >&2
  exit 1
fi

# The gate is only meaningful against the code in this tree. A portal left running from
# an earlier step keeps answering /health with 200 while serving yesterday's build —
# that is how "portal e2e FAIL" was reported against fixes that were already committed,
# and why a green run could mean nothing. /health/detail reports the commit the process started
# from, so compare it, restart onto HEAD, and refuse to test anything else.
head_commit=$(git rev-parse --short=12 HEAD)
health_commit=$(python3 -c 'import json,sys;print(json.load(sys.stdin).get("commit",""))' <<<"$health" 2>/dev/null || echo "")

if [ "$health_commit" != "$head_commit" ]; then
  echo "note: $BASE serves ${health_commit:-an unknown build}; HEAD is $head_commit — restarting it"
  start_portal
  for _ in $(seq 1 40); do
    sleep 0.5
    health_commit=$(curl -s "$BASE/health/detail" 2>/dev/null |
      python3 -c 'import json,sys;print(json.load(sys.stdin).get("commit",""))' 2>/dev/null || echo "")
    [ "$health_commit" = "$head_commit" ] && break
  done
fi

if [ "$health_commit" != "$head_commit" ]; then
  echo "error: $BASE still serves ${health_commit:-nothing} but HEAD is $head_commit." >&2
  echo "  see /tmp/check-ux-portal.log; start it with: (cd portal && PORT=$port ./run.sh &)" >&2
  exit 1
fi
echo "  code under test: $head_commit on $BASE"

echo "== portal units =="
# No pipe into `grep -q`: with `set -o pipefail`, grep exits on its first match, node
# takes SIGPIPE, and the pipeline returns 141 — a passing suite reported as failing.
UNITS_LOG=$(mktemp)
if node --test portal/test/*.test.mjs >"$UNITS_LOG" 2>&1 && grep -qE "^# fail 0" "$UNITS_LOG"; then
  echo "  PASS  duration and other formatting units"
else
  echo "  FAIL  formatting units"; fail=1
fi
rm -f "$UNITS_LOG"

echo
echo "== versions =="
# /health/detail reports the portal's package version, and the release process bumps the
# Android versionName by hand. They drifted for an entire release: the deployed portal
# said 0.2.1 while the product was 0.3.0, so "which build is this?" had no reliable
# answer. Cheap to check, so it is checked.
portal_version=$(python3 -c 'import json;print(json.load(open("portal/package.json"))["version"])' 2>/dev/null || echo "?")
app_version=$(sed -n 's/.*versionName = "\([^"]*\)".*/\1/p' android/app/build.gradle.kts | head -1)
if [ -n "$app_version" ] && [ "$portal_version" = "$app_version" ]; then
  echo "  PASS portal $portal_version matches the app"
else
  echo "  FAIL portal ${portal_version:-?} vs app ${app_version:-?} — bump both at release"
  fail=1
fi

echo "== pgTAP =="
# pgTAP fixtures assume a pristine local database. In particular, the envelope-v2
# suite creates the sole active signing key; a prior dev-seed would violate that
# invariant before the suite even starts. Restore the stable fixtures below after
# the suite has finished.
RESET_LOG=$(mktemp)
if ! npx supabase db reset --yes >"$RESET_LOG" 2>&1; then
  cat "$RESET_LOG" >&2
  rm -f "$RESET_LOG"
  fail=1
else
  rm -f "$RESET_LOG"
  # db reset replaces functions while PostgREST keeps its schema cache; reload it
  # before the seeded portal process asks for the new custody RPCs.
  docker exec supabase_db_phone-diary psql -U postgres -d postgres -v ON_ERROR_STOP=1 -c "notify pgrst, 'reload schema';" >/dev/null
  if ! npx supabase test db; then fail=1; fi
  if ! ./tools/check-plpgsql.sh; then fail=1; fi
  # The test runner can reload extensions/functions while exercising the schema; refresh
  # PostgREST again before dev-seed and the live portal checks.
  docker exec supabase_db_phone-diary psql -U postgres -d postgres -v ON_ERROR_STOP=1 -c "notify pgrst, 'reload schema';" >/dev/null
fi

# Same trap as the unit step, and it was still here: piping a suite into `grep -q`
# makes grep exit on the first match, the upstream writer takes SIGPIPE, and `pipefail`
# turns a green run into a failure — intermittently, which reads as flakiness in the
# thing under test. Capture, then match the file, and trust the exit status first.
run_gate() {
  local name="$1" marker="$2" script="$3" log rc
  log=$(mktemp)
  # A wedged adb (a frozen Waydroid container) or a portal that never answers turns an
  # unbounded gate into a hang: one run sat for eighteen minutes with no output, holding
  # the flock, so the next gate waited too. Bounded, it fails with the log tail.
  if BASE="$BASE" timeout "${GATE_TIMEOUT:-300}" bash "$script" >"$log" 2>&1; then rc=0; else rc=$?; fi
  if [ "$rc" -eq 0 ] && grep -q "$marker" "$log"; then
    echo "  PASS  $name"
  else
    echo "  FAIL  $name (exit $rc)"
    tail -12 "$log" | sed 's/^/        /'
    fail=1
  fi
  rm -f "$log"
}

echo "== local fixtures =="
# `supabase test db` recreates the schema and clears development rows. The portal e2e and
# home checks deliberately use the stable seeded family/device, so restore those fixtures
# after pgTAP rather than letting nine downstream assertions report misleading failures.
SEED_LOG=$(mktemp)
if ./tools/dev-seed.sh >"$SEED_LOG" 2>&1; then
  echo "  PASS  seeded the local parent, family, device, and signing key"
else
  echo "  FAIL  could not seed the local portal fixtures"
  tail -12 "$SEED_LOG" | sed 's/^/        /'
  fail=1
fi
rm -f "$SEED_LOG"

echo
echo "== portal e2e =="
run_gate "portal e2e" "PORTAL E2E: PASS" portal/test/e2e.sh

echo
echo "== first run =="
run_gate "first run" "FIRST RUN OK" portal/test/first-run.sh

echo "== home check =="
run_gate "home check" "HOME CHECK OK" portal/test/home.sh

echo
[ "$fail" = "0" ] && echo "UX GATES: PASS" || echo "UX GATES: FAIL"
# Release explicitly. A run that reported its verdict and then failed to let go of the
# lock is worse than one that never took it: the next gate waits two minutes and blames a
# process that has already done its job.
flock -u 9 2>/dev/null || true
exit "$fail"
