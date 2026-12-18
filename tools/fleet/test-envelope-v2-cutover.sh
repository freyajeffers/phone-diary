#!/usr/bin/env bash
# Exercises the Wave S0-2B cutover gate without a database.
#
# The gate itself is SQL (`supabase/tests/71_s0_2b_envelope_v2_cutover.sql` proves the
# readiness predicate and the append-only record). What is proved here is the operator
# handle: it reports the right verdict, it writes nothing when the fleet is not ready,
# it never echoes the connection string, and it fails closed when it cannot ask.
set -uo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
CHECK="$ROOT/tools/fleet/envelope-v2-cutover.sh"

SCRATCH="${TMPDIR:-$ROOT/.hermes/cache/scratch}"
[[ -n "${TMPDIR:-}" || -d "$SCRATCH" ]] || mkdir -p "$SCRATCH"
WORK=$(mktemp -d "$SCRATCH/envelope-cutover.XXXXXX")
trap 'rm -rf "$WORK"' EXIT

fail() { printf 'FAIL: %s\n' "$*" >&2; exit 1; }

PASSED=0
ok() { PASSED=$((PASSED + 1)); printf 'ok: %s\n' "$*"; }

# A psql that answers from a fixture file and records what it was asked.
STUB="$WORK/psql"
cat > "$STUB" <<'STUB'
#!/usr/bin/env bash
query=''
for ((i = 1; i <= $#; i++)); do
  if [[ ${!i} == "-c" ]]; then
    j=$((i + 1))
    query=${!j}
  fi
done
# A statement arriving on stdin is the only place psql substitutes :variables, so the
# stub reads it only when no -c was given (with -c it would sit on a terminal forever).
script=''
[[ -n "$query" ]] || script=$(cat)
# One line per call — the arguments, then the script when there was one — so the
# fixtures below can still count calls with `wc -l`.
printf '%s%s\n' "$*" "${script:+ | $script}" >> "$STUB_LOG"
case "$query$script" in
  *fleet_envelope_v2_readiness*)
    [[ -f "$STUB_READINESS" ]] || { echo 'stub: no readiness fixture' >&2; exit 98; }
    cat "$STUB_READINESS"
    exit "${STUB_READINESS_RC:-0}"
    ;;
  *rpc_record_envelope_v2_cutover_v1*)
    # psql substitutes :variables inside a script, never inside -c — a `-c` call with
    # :'actor' reaches the server as literal text and fails there. That is a syntax error
    # a fixture with no database would otherwise never see, so it is refused here.
    if [[ -n "$query" ]]; then
      echo 'stub: psql does not substitute :variables inside -c' >&2
      exit 97
    fi
    [[ "$script" == *":'actor'"* ]] \
      || { echo "stub: the record script does not name :'actor'" >&2; exit 96; }
    [[ -f "$STUB_RECORD" ]] || { echo 'stub: no record fixture' >&2; exit 98; }
    cat "$STUB_RECORD"
    exit "${STUB_RECORD_RC:-0}"
    ;;
  *)
    echo "stub: unexpected query: $query$script" >&2
    exit 99
    ;;
esac
STUB
chmod +x "$STUB"

export STUB_LOG="$WORK/psql.log"
export PD_PSQL_BIN="$STUB"
# A URL carrying a password, to prove the tool never prints it.
export PD_DATABASE_URL="postgresql://gate:redacted-test-password@127.0.0.1:1/postgres"

ready_fixture() {
  cat > "$WORK/ready.json" <<JSON
{"ready": true, "active_devices": $1, "capable_devices": $1,
 "blocked_devices": [], "generated_at": "2026-12-13T20:00:00+00:00"}
JSON
  export STUB_READINESS="$WORK/ready.json"
  unset STUB_READINESS_RC
}

blocked_fixture() {
  cat > "$WORK/blocked.json" <<'JSON'
{"ready": false, "active_devices": 3, "capable_devices": 1,
 "blocked_devices": [
   {"device_id": "e7000000-0000-0000-0000-000000000001", "state": "missing"},
   {"device_id": "e7000000-0000-0000-0000-000000000003", "state": "denied"}
 ],
 "generated_at": "2026-12-13T20:00:00+00:00"}
JSON
  export STUB_READINESS="$WORK/blocked.json"
  unset STUB_READINESS_RC
}

record_fixture() {
  cat > "$WORK/record.json" <<'JSON'
{"cutover": "envelope_v2_only", "active_devices": 3, "capable_devices": 3,
 "recorded_by": "operator:ci", "recorded_at": "2026-12-13T20:00:05+00:00"}
JSON
  export STUB_RECORD="$WORK/record.json"
  unset STUB_RECORD_RC
}

reset_log() { : > "$STUB_LOG"; }

run() { # <expected-rc> [args...]
  local want=$1
  shift
  OUT=$("$CHECK" "$@" 2>"$WORK/stderr")
  RC=$?
  [[ "$RC" == "$want" ]] || fail "wanted exit $want, got $RC (stdout: $OUT) (stderr: $(cat "$WORK/stderr"))"
}

# ---------------------------------------------------------------------------
# the fleet is ready: report and stop
# ---------------------------------------------------------------------------
ready_fixture 3
record_fixture
reset_log
run 0
grep -qF 'fleet: 3 active devices, 3 can verify envelope v2' <<<"$OUT" \
  || fail "the summary is missing the counts: $OUT"
grep -qF 'cutover: READY' <<<"$OUT" || fail "the verdict is missing: $OUT"
grep -qF 'nothing written' <<<"$OUT" || fail "a report-only run should say it wrote nothing: $OUT"
[[ $(wc -l < "$STUB_LOG") -eq 1 ]] || fail "a report-only run must ask once and write nothing: $(cat "$STUB_LOG")"
ok "a ready fleet is reported, and nothing is written"

# ---------------------------------------------------------------------------
# the fleet is not ready: name the phones, write nothing
# ---------------------------------------------------------------------------
blocked_fixture
reset_log
run 1
grep -qF '1 of 3' <<<"$OUT" && fail "the count in the sentence should be the blocked phones"
grep -qF '2 active phones cannot verify' <<<"$OUT" || fail "the verdict is missing: $OUT"
grep -qF 'e7000000-0000-0000-0000-000000000001  never reported envelope_v2' <<<"$OUT" \
  || fail "the phone that never reported should be named with its reason: $OUT"
grep -qF 'e7000000-0000-0000-0000-000000000003  reported envelope_v2 as denied' <<<"$OUT" \
  || fail "the denied phone should be named with what it said: $OUT"
[[ $(wc -l < "$STUB_LOG") -eq 1 ]] || fail "not-ready must not reach the recorder: $(cat "$STUB_LOG")"
ok "a blocked fleet is named, phone by phone, and nothing is recorded"

# The same fleet with --record: still refused, and the refusal says why.
reset_log
run 1 --record operator:ci
grep -qF 'nothing was recorded: a cutover is a fact, not an intent' "$WORK/stderr" \
  || fail "an attempted record on a blocked fleet must say nothing was written: $(cat "$WORK/stderr")"
[[ $(wc -l < "$STUB_LOG") -eq 1 ]] || fail "not-ready --record must not reach the recorder: $(cat "$STUB_LOG")"
ok "--record on a blocked fleet is refused without writing"

# ---------------------------------------------------------------------------
# the fleet is ready and the operator records it
# ---------------------------------------------------------------------------
ready_fixture 3
record_fixture
reset_log
run 0 --record operator:ci
grep -qF 'recorded: envelope_v2_only by operator:ci at 2026-12-13T20:00:05+00:00 (3 of 3 active devices could verify v2)' <<<"$OUT" \
  || fail "the record receipt is missing or wrong: $OUT"
grep -qF 'rpc_record_envelope_v2_cutover_v1' "$STUB_LOG" || fail "the recorder was never called: $(cat "$STUB_LOG")"
grep -qF 'actor=operator:ci' "$STUB_LOG" || fail "the actor did not travel with the record: $(cat "$STUB_LOG")"
ok "a ready fleet is recorded, with the actor the operator named"

# An empty fleet is vacuously ready: there is no phone that would refuse what is sent.
ready_fixture 0
reset_log
run 0
grep -qF 'fleet: 0 active devices, 0 can verify envelope v2' <<<"$OUT" || fail "an empty fleet reads wrong: $OUT"
grep -qF 'cutover: READY' <<<"$OUT" || fail "an empty fleet should be ready: $OUT"
ok "an empty fleet is ready (nothing to retrofit)"

# ---------------------------------------------------------------------------
# the gate cannot run: fail closed
# ---------------------------------------------------------------------------
ready_fixture 3
export STUB_READINESS_RC=3
run 2
grep -qF 'the readiness query did not run' "$WORK/stderr" || fail "a failed query must be an error: $(cat "$WORK/stderr")"
unset STUB_READINESS_RC
ok "a failed readiness query exits 2, not as 'ready'"

printf 'not json at all\n' > "$WORK/garbage.json"
export STUB_READINESS="$WORK/garbage.json"
run 2
grep -qF 'did not answer with JSON' "$WORK/stderr" || fail "a non-JSON answer must be an error: $(cat "$WORK/stderr")"
ready_fixture 3
ok "an unreadable answer exits 2"

record_fixture
export STUB_RECORD_RC=3
run 2 --record operator:ci
grep -qF 'did not accept the cutover record' "$WORK/stderr" || fail "a failed record write must be an error: $(cat "$WORK/stderr")"
unset STUB_RECORD_RC
record_fixture
ok "a failed record write exits 2"

run 2 --record
grep -qF -- '--record needs an actor' "$WORK/stderr" || fail "a nameless record must be refused: $(cat "$WORK/stderr")"
ok "--record without an actor is refused"

run 2 --nonsense
grep -qF 'unknown argument --nonsense' "$WORK/stderr" || fail "an unknown flag must be refused: $(cat "$WORK/stderr")"
ok "an unknown flag is refused"

run 0 --help
grep -qF 'usage:' "$WORK/stderr" || fail "--help should print usage: $(cat "$WORK/stderr")"
ok "--help prints usage and exits 0"

# ---------------------------------------------------------------------------
# the connection string is a secret
# ---------------------------------------------------------------------------
ready_fixture 3
reset_log
run 0
[[ "$OUT" != *"redacted-test-password"* ]] || fail "the tool printed the connection string"
[[ "$(cat "$WORK/stderr")" != *"redacted-test-password"* ]] || fail "the tool printed the connection string on stderr"
ok "the connection string never reaches the output"

# ---------------------------------------------------------------------------
# tools/publish-policy.sh publishes the envelope it was given
# ---------------------------------------------------------------------------
# The tool asks sign-policy for a signature and then posts it, so the version it
# posts is decided by what came back. After the cutover that answer is v2, and the
# revision to publish is the one the envelope names — not a revision re-read from the
# database, which is how a signature ended up stamped onto a revision it never
# covered. Stubs stand in for `npx`/`curl`, so this runs without a stack.
PUBLISH="$ROOT/tools/publish-policy.sh"
BODY_OUT="$WORK/publish-body.json"
rm -f "$BODY_OUT"

cat > "$WORK/npx" <<'STUB'
#!/usr/bin/env bash
printf 'API_URL=http://stub.invalid\nANON_KEY=stub-anon\n'
STUB
chmod +x "$WORK/npx"

cat > "$WORK/curl" <<'STUB'
#!/usr/bin/env bash
url=''
data=''
prev=''
for arg in "$@"; do
  [[ "$prev" == "-d" ]] && data=$arg
  case "$arg" in
    http*) url=$arg ;;
    @*) data=$arg ;;
  esac
  prev=$arg
done
case "$url" in
  */auth/v1/token*)
    printf '{"access_token":"stub-token"}\n'
    ;;
  */functions/v1/sign-policy*)
    cat "$STUB_SIGNED"
    ;;
  */rest/v1/rpc/rpc_publish_policy_v2)
    cp "${data#@}" "$STUB_PUBLISH_BODY"
    printf '{"device_id":"device-1","current_revision":%s,"sha256":"abc123"}\n' "${STUB_REV:-8}"
    ;;
  *)
    printf 'stub: unexpected curl to %s\n' "$url" >&2
    exit 99
    ;;
esac
STUB
chmod +x "$WORK/curl"

export STUB_PUBLISH_BODY="$BODY_OUT"

cat > "$WORK/signed-v2.json" <<'JSON'
{"key_id": "stub-key", "algorithm": "Ed25519", "envelope_version": 2,
 "domain": "PD_POLICY_V1", "sha256": "sig-hash", "body_sha256": "body-hash",
 "expected_revision": 7, "canonical": "{\"envelope\":1}",
 "signed_payload": "UERfUE9MSUNZX1YxAA==", "signature": "stub-signature",
 "parent_cosignature": null}
JSON
export STUB_SIGNED="$WORK/signed-v2.json"

publish() { # <args...>
  OUT=$(PATH="$WORK:$PATH" DB_CONTAINER=stub-container bash "$PUBLISH" "$@" 2>"$WORK/stderr")
  RC=$?
}

publish device-1 600 com.example.game
[[ "$RC" == "0" ]] || fail "the publish tool failed (stderr: $(cat "$WORK/stderr"))"
[[ -f "$BODY_OUT" ]] || fail "the tool never posted a publish body"
grep -qF '"p_envelope_version": 2' "$BODY_OUT" || fail "the body does not name envelope v2: $(cat "$BODY_OUT")"
grep -qF '"p_signed_payload": "UERfUE9MSUNZX1YxAA=="' "$BODY_OUT" \
  || fail "the body does not carry the bytes the signature covers: $(cat "$BODY_OUT")"
grep -qF '"p_expected_revision": 7' "$BODY_OUT" \
  || fail "the published revision is not the one the envelope named: $(cat "$BODY_OUT")"
grep -qF '"p_signature": "stub-signature"' "$BODY_OUT" || fail "the signature is missing: $(cat "$BODY_OUT")"
grep -qF '"p_signing_key_id": "stub-key"' "$BODY_OUT" || fail "the key id is missing: $(cat "$BODY_OUT")"
grep -qF '"current_revision":"8"' <<<"$OUT" || grep -qF 'current_revision' <<<"$OUT" \
  || fail "the tool did not print what the publish returned: $OUT"
ok "publish-policy.sh posts the v2 envelope, against the revision it names"

# A signing function older than the cutover answers without a version. Posting that
# signature would either fail verification or look like a publish while the phone
# refused it, so the tool stops and says which one it got.
rm -f "$BODY_OUT"
cat > "$WORK/signed-v1.json" <<'JSON'
{"key_id": "stub-key", "sha256": "body-hash", "canonical": "{}",
 "signature": "stub-signature"}
JSON
export STUB_SIGNED="$WORK/signed-v1.json"
publish device-1 600
[[ "$RC" != "0" ]] || fail "a v1 answer must not be published"
grep -qF 'retired v1 envelope' "$WORK/stderr" || fail "the refusal must name the retired envelope: $(cat "$WORK/stderr")"
[[ ! -f "$BODY_OUT" ]] || fail "a v1 answer still reached the publish RPC: $(cat "$BODY_OUT")"
export STUB_SIGNED="$WORK/signed-v2.json"
ok "a v1 answer from the signing function is refused, not published"

# Nothing in the repository still posts to the retired entry point. Two shapes, both
# call-shaped: a REST path and a PostgREST `.rpc()` name (comments may still mention it).
# The test scripts themselves are skipped — they *name* the retired strings to refuse them.
retired=$(grep -rnE '/rpc/rpc_publish_policy_v1|rpc\("rpc_publish_policy_v1"' \
  "$ROOT/tools" "$ROOT/portal/src" --exclude='test-*' --exclude='*.test.mjs' 2>/dev/null || true)
[[ -z "$retired" ]] || fail "a caller still publishes through the retired v1 entry point: $retired"
ok "no tool or portal route publishes through the retired v1 entry point"

# ---------------------------------------------------------------------------
printf '\n%d checks passed\n' "$PASSED"
