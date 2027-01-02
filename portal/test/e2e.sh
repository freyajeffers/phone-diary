#!/usr/bin/env bash
# Drives the portal over HTTP as a parent: sign in, browse, issue a command,
# publish a policy. Every step asserts, and the assertions that matter are
# checked against the database afterwards, not against the HTML alone.
set -uo pipefail

# Location-independent: the checkout's path and the database container's name are both
# environment details. Hardcoding them meant these tests only ran on one machine — CI
# failed on the very first run with "No such file or directory" from a `cd`.
ROOT=${ROOT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)}
# shellcheck source=lib/magic-link.sh
. "$(dirname "${BASH_SOURCE[0]}")/lib/magic-link.sh"
DB_CONTAINER=${DB_CONTAINER:-$(docker ps --filter "name=supabase_db_" --format '{{.Names}}' | head -1)}
if [ -z "${DB_CONTAINER:-}" ]; then
  echo "error: no supabase_db_* container is running; start the stack with: supabase start" >&2
  exit 1
fi

BASE=${BASE:-http://127.0.0.1:8091}
FUNCTIONS=${FUNCTIONS:-http://127.0.0.1:54321/functions/v1}
# Exported on purpose: tools/publish-policy.sh resolves its sign-policy endpoint from
# this before falling back to the stack's own gateway, so a run aimed at a different
# functions server signs against the one its checks are watching.
export FUNCTIONS
# Namespaced on purpose: a plain EMAIL exported in the shell silently retargets this
# whole script at someone else's account, and then every assertion past sign-in fails
# for a reason that has nothing to do with the code.
EMAIL=${PD_TEST_EMAIL:-portal@local.test}
PASSWORD=${PASSWORD:-portal-dev-password-1}
FAMILY=d0d0d0d0-0000-0000-0000-000000000001
DEVICE=d0d0d0d0-0000-0000-0000-0000000000d1
JAR=$(mktemp)
PSQL=(docker exec -i "$DB_CONTAINER" psql -U postgres -tAc)
# Direct inventory fixtures must carry the same batch provenance a real report gets from
# rpc_report_apps_v1. A fresh proof per run also makes a reactivated row a legitimate new
# inventory report under the append-only inventory trigger.
PROOF_SHA=$(printf '%s' "e2e-$BASHPID-$(date +%s%N)" | sha256sum | cut -d' ' -f1)
"${PSQL[@]}" "insert into public.device_sync_proofs (family_id, device_id, batch_sha256, envelope_version, event_count)
  values ('$FAMILY','$DEVICE','$PROOF_SHA',1,0)
  on conflict (device_id, batch_sha256) do nothing;" >/dev/null
PROOF_ID=$("${PSQL[@]}" "select id from public.device_sync_proofs where device_id='$DEVICE' and batch_sha256='$PROOF_SHA';" | tr -d ' ')
# Evidence tables refuse an ordinary delete: `guard_tenant_delete()` and
# `pd_audit_delete_guard()` only permit one inside a verified family deletion, and
# `audit_log.family_id` is on delete restrict, so a fixture family cannot be removed while
# its chain row exists. A fixture rewind declares itself in the transaction and requires
# the table's owner, which the harness psql connection is and no API role is.
REWIND="select set_config('app.fixture_rewind','on',true);"
# Notification, screen and SMS text are consent-gated at the table, so the harness
# grants them for its own device — the same thing a real phone does on setup. The SMS
# grant also records the `sms` capability as granted: without a fresh capability row
# the consent gate strips the message body and the SMS assertions fail on an empty
# thread, which reads like a portal bug.
"${PSQL[@]}" "insert into public.permission_consents (family_id, device_id, category, disclosure_version, enabled, source, granted_at) select family_id, id, category, 1, true, 'settings', now() from public.devices cross join (values ('notification_text'), ('sms_text')) as g(category) where id='$DEVICE' and not exists (select 1 from public.permission_consents c where c.device_id='$DEVICE' and c.category=g.category);" >/dev/null
"${PSQL[@]}" "insert into public.device_capabilities (device_id, capability, state, checked_at) select id, 'sms', 'granted', now() from public.devices where id='$DEVICE' on conflict (device_id, capability) do update set state='granted', checked_at=now();" >/dev/null
# Refuse to run against an instance talking to anything but a local stack. These
# scripts create accounts, families and policies, so aiming them at a deployed portal
# writes real data into a real database — and on this host the portal service on :8090
# is exactly that. Found the hard way: a red run that was one environment, not one bug.
health=$(curl -s "$BASE/health/detail" 2>/dev/null || true)
target=$(python3 -c 'import json,sys;print(json.load(sys.stdin).get("target","unknown"))' <<<"$health" 2>/dev/null || echo unknown)
if [ "$target" != "127.0.0.1" ] && [ "$target" != "localhost" ]; then
  if [ "${PD_ALLOW_REMOTE:-0}" != "1" ]; then
    echo "error: $BASE reports target '$target', not a local stack; refusing to write test data." >&2
    echo "  start a local instance: (cd portal && PORT=8091 ./run.sh)" >&2
    echo "  then: BASE=http://127.0.0.1:8091 $0" >&2
    echo "  override (writes real data): PD_ALLOW_REMOTE=1" >&2
    exit 1
  fi
fi

fail=0

pass() { printf '  PASS  %s\n' "$1"; }
bad()  { printf '  FAIL  %s\n' "$1"; fail=1; }
check() { if [ "$2" = "$3" ]; then pass "$1 ($2)"; else bad "$1 (got '$2', want '$3')"; fi; }

# Preflight: without the signing function the publish checks fail as six
# unrelated 400s, which reads like a portal bug. Fail once, with the fix.
signing_status=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$FUNCTIONS/sign-policy" 2>/dev/null || echo 000)
if [ "$signing_status" != "401" ]; then
  echo "error: sign-policy is not serving (HTTP $signing_status); the publish checks need it." >&2
  echo "  start it with: npx supabase functions serve sign-policy --env-file supabase/functions/.env.local" >&2
  exit 1
fi

echo "== attestation answers honestly, configured or not =="
# Two honest answers, never a third: with PORTAL_ATTESTATION_SECRET set the portal mints a
# challenge (43 base64url characters for 32 bytes); without it, it says so instead of
# handing a phone a token nothing could verify. A phone enrolls unattested in that case.
ATTEST_BODY=$(mktemp)
ATTEST_CODE=$(curl -s -o "$ATTEST_BODY" -w '%{http_code}' \
  -X POST -H 'content-type: application/json' -d '{}' "$BASE/attest/challenge" 2>/dev/null || echo 000)
case "$ATTEST_CODE" in
  200)
    CHALLENGE_LEN=$(python3 -c 'import json,sys;print(len(json.load(open(sys.argv[1]))["challenge"]))' "$ATTEST_BODY" 2>/dev/null || echo 0)
    check "a challenge is 32 bytes when a signing secret is configured" "$CHALLENGE_LEN" "43"
    ;;
  503)
    ATTEST_ERROR=$(python3 -c 'import json,sys;print(json.load(open(sys.argv[1])).get("error",""))' "$ATTEST_BODY" 2>/dev/null || echo none)
    check "attestation says it is not configured rather than minting a token" "$ATTEST_ERROR" "attestation_not_configured"
    ;;
  *)
    bad "POST /attest/challenge answered $ATTEST_CODE"
    ;;
esac
rm -f "$ATTEST_BODY"

echo "== sign-in offers three methods, and no password =="
PAGE=$(curl -s -c "$JAR" "$BASE/sign-in")
grep -q 'name="csrf"' <<<"$PAGE" && pass "sign-in page renders with a CSRF field" || bad "no CSRF field"
grep -qi 'name="password"' <<<"$PAGE" && bad "a password field is still offered" || pass "no password field"
grep -q 'Email me a link' <<<"$PAGE" && pass "magic link is offered" || bad "no magic link option"
grep -q 'Continue with Google' <<<"$PAGE" && pass "Google is offered" || bad "no Google option"
grep -q 'passkey' <<<"$PAGE" && pass "passkeys are offered" || bad "no passkey option"
CSRF=$(sed -n 's/.*name="csrf" value="\([^"]*\)".*/\1/p' <<<"$PAGE" | head -1)
[ -n "$CSRF" ] && pass "CSRF token present" || bad "empty CSRF token"

echo "== the theme controls say what they are =="
# The picker is a <details>/<summary> list (0cf994bf), so the labels sit immediately
# inside the anchor with no inter-element whitespace. Match the text, not the
# formatting: the assertion is that a human-readable label is rendered, not that a
# space survived a template refactor.
grep -qE '>[[:space:]]*Light[[:space:]]*</a>' <<<"$PAGE" && pass "theme control is labelled Light" || bad "theme control has no visible label"
grep -qE '>[[:space:]]*Auto[[:space:]]*</a>' <<<"$PAGE" && pass "theme control is labelled Auto" || bad "no visible Auto label"
grep -q '>☀</a>' <<<"$PAGE" && bad "a bare glyph is back" || pass "no glyph-only control"
grep -q 'aria-label="Colour theme"' <<<"$PAGE" && pass "the group is still announced to screen readers" || bad "theme group unlabelled for assistive tech"

echo "== the password endpoint is gone =="
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" -c "$JAR" \
  -d "csrf=$CSRF" --data-urlencode "email=$EMAIL" --data-urlencode "password=anything" \
  "$BASE/sign-in")
check "POST /sign-in is not a route any more" "$CODE" "404"

echo "== sign-in remembers the page that asked for it =="
# A signed-out bookmark to a device page used to sign the parent in and then drop her on
# /, where the page she wanted is not. The redirect parks the path in pd_return_to and
# sign-in consumes it. A throwaway jar keeps this probe out of the session flow below —
# the callback would otherwise honour it and land on a device page that does not exist.
DEEP=$(curl -s -D - -o /dev/null -c "$JAR.deeplink" \
  "$BASE/f/00000000-0000-0000-0000-000000000000?days=7" | tr -d '\r')
[[ "$DEEP" == *"location: /sign-in"* ]] && pass "a signed-out deep link redirects to sign-in" || bad "deep link went to: $DEEP"
[[ "$DEEP" == *"pd_return_to="* ]] && pass "and remembers where it was going" || bad "no return-to cookie on the redirect"
[[ "$DEEP" == *"pd_return_to=%2Ff%2F00000000"* ]] && pass "the remembered path is the one that was requested" || bad "return-to does not name the page"
rm -f "$JAR.deeplink"
# The sign-in page is the page a parent trusts without thinking: a key it does not know
# says nothing, so a link someone else wrote cannot put words on the real domain.
NOPE=$(curl -s "$BASE/sign-in?notice=%3Cscript%3Ealert(1)%3C/script%3E&error=%3Cscript%3Ealert(1)%3C/script%3E")
[[ "$NOPE" == *"alert(1)"* ]] && bad "the sign-in page reflected a query key" || pass "unknown notice/error keys are dropped"
[[ "$(curl -s "$BASE/sign-in?notice=signed-out")" == *"You are signed out in this browser"* ]] && pass "a known notice still speaks" || bad "a known notice went missing"

echo "== magic link =="
# The link a parent receives is minted by the auth admin, because the mail goes to
# the local inbox rather than to this script.
SRK=$(npx supabase status -o env 2>/dev/null | sed -n 's/^SERVICE_ROLE_KEY="\(.*\)"$/\1/p')
API=$(npx supabase status -o env 2>/dev/null | sed -n 's/^API_URL="\(.*\)"$/\1/p')
LINK=$(curl -s -X POST "$API/auth/v1/admin/generate_link" \
  -H "apikey: $SRK" -H "Authorization: Bearer $SRK" -H 'content-type: application/json' \
  -d "{\"type\":\"magiclink\",\"email\":\"$EMAIL\"}")
HASH=$(python3 -c 'import json,sys;d=json.loads(sys.argv[1]);print(d.get("hashed_token") or "")' "$LINK")
[ -n "$HASH" ] && pass "a magic link token was minted" || bad "no token (is the parent seeded?)"

# The portal's callback is exercised first, because it consumes this token. Minting a
# second link before that invalidates the first — GoTrue keeps one magic-link token per
# address — and the callback then reports "email link is invalid or has expired".
CODE=$(pay_magic_link "$BASE" "$JAR" "$HASH" | cut -d' ' -f1)
check "the callback accepts the link" "$CODE" "303"
grep -q "pd_session" "$JAR" && pass "a session cookie was set" || bad "no session cookie"

# A second token, spent against GoTrue directly, gives the REST client a bearer token, so
# assertions can read the same RPCs the page reads instead of reimplementing their rules.
ANON=$(npx supabase status -o env 2>/dev/null | sed -n 's/^ANON_KEY="\(.*\)"$/\1/p')
HASH2=$(curl -s -X POST "$API/auth/v1/admin/generate_link" \
  -H "apikey: $SRK" -H "Authorization: Bearer $SRK" -H 'content-type: application/json' \
  -d "{\"type\":\"magiclink\",\"email\":\"$EMAIL\"}" |
  python3 -c 'import json,sys;print(json.load(sys.stdin).get("hashed_token",""))')
ACCESS=$(curl -s -X POST "$API/auth/v1/verify" -H "apikey: $ANON" -H 'content-type: application/json' \
  -d "{\"type\":\"magiclink\",\"token_hash\":\"$HASH2\"}" |
  python3 -c 'import json,sys;print(json.load(sys.stdin).get("access_token",""))')
[ -n "$ACCESS" ] && pass "a bearer token is available for reading the same RPCs" || bad "no access token"




# A sign-in that produces a session the pages cannot name is not a sign-in: the header
# showed no address and no Sign out until an hourly refresh rewrote the cookie, which
# is how a Google sign-in looked broken while the session was perfectly valid.
# -L because a parent with one family is redirected from / to it; without following,
# the body is empty and the assertion fails on a correct page.
HOME_PAGE=$(curl -sL -b "$JAR" "$BASE/")
grep -q "$EMAIL" <<<"$HOME_PAGE" && pass "the header names the signed-in parent" || bad "the header does not show the account"
grep -q "Sign out" <<<"$HOME_PAGE" && pass "and offers Sign out" || bad "no Sign out while signed in"


echo "== overview =="
LOC=$(curl -s -o /dev/null -w '%{redirect_url}' -b "$JAR" "$BASE/")
check "root redirects to the family" "$LOC" "$BASE/f/$FAMILY"

BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY")
grep -q "Freya phone" <<<"$BODY" && pass "device card renders the nickname" || bad "device nickname missing"
grep -q "policy active" <<<"$BODY" && pass "policy state rendered" || bad "policy state missing"
# The expected figure comes from the RPC the page itself uses: not a literal, and not a
# reimplementation. A hard-coded "2h 15m" failed the moment the seed changed, and deriving
# the rule in bash got it wrong twice — the day is anchored on when the phone was *set up*,
# so the value flips at midnight UTC while the page, correctly, does not.
USAGE_JSON=$(curl -s -X POST "$API/rest/v1/rpc/rpc_device_usage_v1" \
  -H "apikey: $ANON" -H "Authorization: Bearer $ACCESS" -H 'content-type: application/json' \
  -d "{\"p_device\":\"$DEVICE\"}")
EXPECTED_SECS=$(python3 -c 'import json,sys;print(json.load(sys.stdin).get("seconds",""))' <<<"$USAGE_JSON" 2>/dev/null)
USAGE_BASIS=$(python3 -c 'import json,sys;print(json.load(sys.stdin).get("basis",""))' <<<"$USAGE_JSON" 2>/dev/null)
fmt_dur() {
  python3 -c '
import sys
m = max(0, int(sys.argv[1]) // 60)
d, h, mi = m // 1440, (m % 1440) // 60, m % 60
print(f"{d}d {h}h" if d else (f"{h}h {mi}m" if h else f"{mi}m"))
' "$1"
}
if [ -z "$EXPECTED_SECS" ]; then
  bad "the usage RPC returned nothing (${USAGE_JSON:0:80})"
else
  EXPECTED_TEXT=$(fmt_dur "$EXPECTED_SECS")
  grep -qF "$EXPECTED_TEXT" <<<"$BODY" \
    && pass "the card shows the figure the RPC reports ($EXPECTED_TEXT)" \
    || bad "the card does not show $EXPECTED_TEXT"
  if [ "$USAGE_BASIS" = "since_pairing" ]; then
    grep -qi "since set-up" <<<"$BODY" \
      && pass "and names the basis the RPC reported (since set-up)" \
      || bad "the RPC said since_pairing but the card did not say since set-up"
  fi
fi

# "How long has she been on that TikTok thing" is the question the page exists for and
# it used to be one page deeper. The line names the period, so it cannot go back to a
# bare hour count that reads as "today" when it is not.
# The app name is a link to its own row on the limits page, so the pattern has to cross
# markup; it still requires the period to be named before the apps.
# The card's "Most used" line needs usage for the day the *phone* is in. The seed's
# buckets were written on an earlier day, so after midnight UTC this page correctly had
# nothing for today and four assertions failed — a test that depends on the wall clock.
# Copy the newest bucket onto the device's current local day so the assertion is about the
# page, not about when the suite ran.
"${PSQL[@]}" "insert into public.usage_buckets
   (family_id, device_id, local_date, timezone, package_name, category, foreground_seconds, source, completeness)
 select family_id, device_id, (now() at time zone timezone)::date, timezone, package_name,
        category, foreground_seconds, source, completeness
 from public.usage_buckets b
 where b.device_id = '$DEVICE'
   and b.local_date = (select max(local_date) from public.usage_buckets where device_id = '$DEVICE')
   and not exists (select 1 from public.usage_buckets c
                   where c.device_id = '$DEVICE'
                     and c.local_date = (now() at time zone b.timezone)::date
                     and c.package_name = b.package_name);" >/dev/null 2>&1

grep -qE "Most used [a-z -]+:.*Chrome" <<<"$BODY" && pass "the card names the apps used, with a period" || bad "top-apps line missing or unnamed"
# The pattern, not a package: which app is top depends on what the seeded phone used,
# and pinning one package made this fail when the seed's data changed rather than when
# the link broke.
grep -qE 'href="/f/[^"]+/devices/[^"]+/policy#app-[a-z0-9_]+"' <<<"$BODY" \
  && pass "each app links to the control that limits it" || bad "the app name does not link to its limit"
grep -qE "Most used so far" <<<"$BODY" && bad "top-apps line still names no period" || pass "the period is named"

# The figure must carry its basis. The seeded device is created moments before this
# runs, so it cannot say "Today" — that was the "20h 7m today" defect.
DEVICE_AGE=$("${PSQL[@]}" "select (now() - created_at) < interval '24 hours' from public.devices where id='$DEVICE'" | tr -d ' ')
if [ "$DEVICE_AGE" = "t" ]; then
  # "set-up" or "set up": the copy moved to the hyphen so the age could be stated at the
  # same precision as the usage ("2h 15m since set-up (6h 2m ago)"), which stops a
  # rounded "an hour ago" contradicting the number beside it.
  grep -qE "set[- ]up" <<<"$BODY" && pass "a fresh phone's usage says since set-up" || bad "usage has no basis"
  grep -qE "(^|>)Today:" <<<"$BODY" && bad "a phone under a day old still claims Today" || pass "no false 'Today' on a fresh phone"
else
  grep -qE "Today:|since set[- ]up" <<<"$BODY" && pass "usage carries a basis" || bad "usage has no basis"
fi
# If more time is reported than the phone has existed, the page must say so rather
# than quietly presenting pre-install use as its own.
AGE_SEC=$("${PSQL[@]}" "select extract(epoch from now() - created_at)::int from public.devices where id='$DEVICE'" | tr -d ' ')
# Scope to the day the page renders. Summing every bucket compared a week of history
# against a phone's age and failed intermittently as rows accumulated, for a page that
# only ever shows today.
USED_SEC=$("${PSQL[@]}" "select coalesce(sum(foreground_seconds),0) from public.usage_buckets where device_id='$DEVICE' and local_date = (now() at time zone 'America/Los_Angeles')::date" | tr -d ' ')
if [ "$USED_SEC" -gt $((AGE_SEC + 120)) ]; then
  # Either sentence discloses the same thing: that the figure is not a measurement of
  # what this app saw. The server caps impossible totals and says so; a plausible total
  # that still predates set-up gets the other sentence.
  { grep -q "before set-up" <<<"$BODY" || grep -q "counts overlap" <<<"$BODY"; } \
    && pass "usage that exceeds the phone's age is disclosed" \
    || bad "reported time exceeds the phone's age without saying so"
fi

echo "== device detail =="
# Read the expected values first: a development database accumulates state, and
# an assertion should describe the change, not a once-true constant.
REV_BEFORE=$("${PSQL[@]}" "select current_revision from public.policies where device_id='$DEVICE';")
BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE")
grep -q "com.android.chrome" <<<"$BODY" && pass "usage table lists the package" || bad "package row missing"
grep -q "Revision $REV_BEFORE" <<<"$BODY" && pass "current revision shown ($REV_BEFORE)" || bad "revision missing"

echo "== the phone page's summary and Danger Zone =="
# The three facts, as labelled pairs. A parent opening this page asked which phone, when
# it last spoke, what day it is keeping, and whether a limit can hold; the first of those
# is the heading, the other three are this list.
grep -q '<dl class="facts">' <<<"$BODY" && pass "the summary is a description list" || bad "the summary is not a <dl>"
for FACT in "Last check-in" "Its own time zone" "Will a limit hold?"; do
  grep -qF "<dt>$FACT</dt>" <<<"$BODY" && pass "the summary states '$FACT'" || bad "the summary omits '$FACT'"
done
grep -qE '<time datetime="[0-9]{4}-' <<<"$BODY" && pass "the last check-in is a machine-readable time" || bad "last check-in has no <time datetime>"

# The destructive controls, in one box, ordered by what they cost. The positions are
# what is asserted: remove used to be a disclosure *inside* start over, so the check is
# that the erase disclosure's own markup contains no remove form.
DANGER_AT=$(grep -bo 'id="danger-zone"' <<<"$BODY" | head -1 | cut -d: -f1)
UNENROLL_AT=$(grep -bo 'id="unenroll"' <<<"$BODY" | head -1 | cut -d: -f1)
REMOVE_AT=$(grep -bo 'id="remove-phone"' <<<"$BODY" | head -1 | cut -d: -f1)
START_OVER_AT=$(grep -bo 'id="start-over"' <<<"$BODY" | head -1 | cut -d: -f1)
PAUSE_AT=$(grep -bo 'id="pause_minutes"' <<<"$BODY" | head -1 | cut -d: -f1)
if [ -n "$DANGER_AT" ] && [ -n "$PAUSE_AT" ] && [ "$DANGER_AT" -gt "$PAUSE_AT" ]; then
  pass "the Danger Zone follows the ordinary controls"
else
  bad "no Danger Zone after the pause controls (danger=$DANGER_AT pause=$PAUSE_AT)"
fi
if [ -n "$REMOVE_AT" ] && [ -n "$START_OVER_AT" ] && [ "$REMOVE_AT" -gt "$DANGER_AT" ] && [ "$START_OVER_AT" -gt "$REMOVE_AT" ]; then
  pass "remove sits between stop-managing and start-over, in cost order"
else
  bad "danger order is wrong (unenroll=$UNENROLL_AT remove=$REMOVE_AT start-over=$START_OVER_AT zone=$DANGER_AT)"
fi
if [ -n "$START_OVER_AT" ]; then
  AFTER_START_OVER=$(tail -c +"$START_OVER_AT" <<<"$BODY")
  if grep -q "devices/$DEVICE/remove" <<<"$AFTER_START_OVER"; then
    bad "remove is nested inside start over again"
  else
    pass "removing the phone is its own disclosure, not one inside start over"
  fi
fi

echo "== a restore code is shown once, and never in the URL =="
# A restore code takes a phone's diary back, so it must not appear in a Location header,
# in the address bar, or in the browser history of a shared device. It travels in a
# two-minute HttpOnly cookie scoped to this device's page, and the page expires it as it
# reads it.
CSRF=$(awk '$6=="pd_csrf" {print $7}' "$JAR" | tail -1)
RESTORE_JAR=$(mktemp)
cp "$JAR" "$RESTORE_JAR"
RESTORE_HEAD=$(mktemp)
RESTORE_STATUS=$(curl -s -o /dev/null -D "$RESTORE_HEAD" -w '%{http_code}' -b "$RESTORE_JAR" -c "$RESTORE_JAR" \
  -d "csrf=$CSRF" "$BASE/f/$FAMILY/devices/$DEVICE/restore-code")
check "the restore-code POST redirects" "$RESTORE_STATUS" "303"
RESTORE_LOC=$(sed -n 's/^[Ll]ocation: *//p' "$RESTORE_HEAD" | tr -d '\r' | head -1)
# The redirect lands on the section that shows the code, so the parent sees it without
# scrolling; the fragment is not part of what the server received.
check "the redirect names the device page and nothing else" "${RESTORE_LOC%%#*}" "/f/$FAMILY/devices/$DEVICE"
[[ "$RESTORE_LOC" == */devices/"$DEVICE"#device-restore-code ]] && pass "and it points at the restore-code section" || bad "restore redirect fragment: $RESTORE_LOC"
RESTORE_COOKIE=$(sed -n 's/^[Ss]et-[Cc]ookie: *//p' "$RESTORE_HEAD" | tr -d '\r' | grep 'pd_restore_code' || true)
[ -n "$RESTORE_COOKIE" ] && pass "the code arrives in a cookie" || bad "no pd_restore_code cookie"
[[ "$RESTORE_COOKIE" == *"HttpOnly"* ]] && pass "the restore cookie is HttpOnly" || bad "restore cookie readable by script"
[[ "$RESTORE_COOKIE" == *"Path=/f/$FAMILY/devices/$DEVICE"* ]] && pass "the restore cookie is scoped to that one device" || bad "restore cookie path: ${RESTORE_COOKIE%%;*}"
[[ "$RESTORE_COOKIE" == *"Max-Age=120"* ]] && pass "and expires in two minutes" || bad "restore cookie lifetime: ${RESTORE_COOKIE##*;}"
rm -f "$RESTORE_HEAD"
RESTORE_PAGE=$(curl -s -b "$RESTORE_JAR" -c "$RESTORE_JAR" "$BASE/f/$FAMILY/devices/$DEVICE")
RESTORE_CODE=$(python3 -c '
import re, sys
m = re.search(r"class=\"restore-code\">\s*([A-Z0-9]+)", sys.stdin.read())
print(m.group(1) if m else "")
' <<<"$RESTORE_PAGE")
[ -n "$RESTORE_CODE" ] && pass "the device page shows the code once (${RESTORE_CODE:0:2}…)" || bad "no restore code on the device page"
RESTORE_AGAIN=$(curl -s -b "$RESTORE_JAR" -c "$RESTORE_JAR" "$BASE/f/$FAMILY/devices/$DEVICE")
grep -q 'class="restore-code"' <<<"$RESTORE_AGAIN" && bad "a reload showed the restore code again" || pass "a reload shows no restore code"
RESTORE_HASH=$(printf '%s' "$RESTORE_CODE" | sha256sum | cut -d' ' -f1)
RESTORE_ROWS=$("${PSQL[@]}" "select count(*) from public.restore_authorizations where device_id='$DEVICE' and code_hash='$RESTORE_HASH'")
check "the code the parent read is the row the backend created" "$RESTORE_ROWS" "1"
RESTORE_QUERY_STATUS=$(curl -s -o /dev/null -w '%{http_code}' -b "$RESTORE_JAR" "$BASE/f/$FAMILY/devices/$DEVICE?notice=ignored")
check "an ordinary query string still loads the device page" "$RESTORE_QUERY_STATUS" "200"
curl -s -b "$RESTORE_JAR" "$BASE/f/$FAMILY/devices/$DEVICE?notice=ignored" | grep -q 'class="restore-code"' \
  && bad "a consumed restore code was rendered again" || pass "the consumed code stayed one-time"
rm -f "$RESTORE_JAR"

echo "== existing-device recovery: pick the phone, read the code, keep the row =="
# Recovery is continuity, not pairing: the parent names one existing device, the code
# is bound to it, and issuing again while it is live returns the same code. Every
# assertion below is against the real RPC, and the device row is read before and after
# to prove nothing here creates, replaces or deletes one.
RECOVERY_JAR=$(mktemp)
cp "$JAR" "$RECOVERY_JAR"
RECOVERY_DEVICE_BEFORE=$("${PSQL[@]}" "select nickname || '|' || model || '|' || enrollment_state || '|' || family_id from public.devices where id='$DEVICE'")
RECOVERY_COUNT_BEFORE=$("${PSQL[@]}" "select count(*) from public.devices where family_id='$FAMILY'")
RECOVERY_PAGE=$(curl -s -b "$RECOVERY_JAR" "$BASE/f/$FAMILY/devices/$DEVICE")
grep -q 'Which phone is being recovered?' <<<"$RECOVERY_PAGE" && pass "the recovery panel asks which phone, as a list" || bad "no recovery target chooser"
grep -q "name=\"target\" value=\"$DEVICE\"" <<<"$RECOVERY_PAGE" && pass "the chooser offers this phone by id" || bad "this phone is not in the chooser"
grep -q "device $DEVICE · family $FAMILY" <<<"$RECOVERY_PAGE" && pass "each row names its device and family" || bad "no device/family facts in the chooser"
grep -q 'name="code"' <<<"$RECOVERY_PAGE" && bad "the page accepts a typed recovery code" || pass "there is no recover-by-code-alone field"

CSRF=$(awk '$6=="pd_csrf" {print $7}' "$RECOVERY_JAR" | tail -1)
RECOVERY_HEAD=$(mktemp)
RECOVERY_STATUS=$(curl -s -o /dev/null -D "$RECOVERY_HEAD" -w '%{http_code}' -b "$RECOVERY_JAR" -c "$RECOVERY_JAR" \
  --data-urlencode "csrf=$CSRF" --data-urlencode "target=$DEVICE" \
  "$BASE/f/$FAMILY/devices/$DEVICE/recovery-code")
check "issuing a recovery code redirects" "$RECOVERY_STATUS" "303"
RECOVERY_LOC=$(sed -n 's/^[Ll]ocation: *//p' "$RECOVERY_HEAD" | tr -d '\r' | head -1)
[[ "$RECOVERY_LOC" == */devices/"$DEVICE"#device-recovery-code ]] && pass "to the recovery section" || bad "recovery redirect: $RECOVERY_LOC"
[[ "$RECOVERY_LOC" == *"code="* ]] && bad "the recovery code is in the URL: $RECOVERY_LOC" || pass "the code is never in the URL"
RECOVERY_COOKIE=$(sed -n 's/^[Ss]et-[Cc]ookie: *//p' "$RECOVERY_HEAD" | tr -d '\r' | grep 'pd_device_recovery_code' || true)
[[ "$RECOVERY_COOKIE" == *"HttpOnly"* ]] && pass "the code arrives in an HttpOnly cookie" || bad "recovery cookie: ${RECOVERY_COOKIE%%;*}"
[[ "$RECOVERY_COOKIE" == *"Path=/f/$FAMILY/devices/$DEVICE"* ]] && pass "scoped to that one device" || bad "recovery cookie path: ${RECOVERY_COOKIE%%;*}"
rm -f "$RECOVERY_HEAD"

read_recovery_code() {
  python3 -c '
import re, sys
page = sys.stdin.read()
code = re.search(r"class=\"restore-code\">\s*([A-Z0-9]+)", page)
heading = re.search(r"id=\"device-recovery-code\"[^>]*>\s*<p><strong>([^<]+)", page)
print((code.group(1) if code else "") + "|" + (heading.group(1) if heading else ""))
'
}
RECOVERY_FIRST_PAGE=$(curl -s -b "$RECOVERY_JAR" -c "$RECOVERY_JAR" "$BASE/f/$FAMILY/devices/$DEVICE")
RECOVERY_FIRST=$(read_recovery_code <<<"$RECOVERY_FIRST_PAGE")
RECOVERY_CODE=${RECOVERY_FIRST%%|*}
[ -n "$RECOVERY_CODE" ] && pass "the device page shows the code once (${RECOVERY_CODE:0:2}…)" || bad "no recovery code on the device page"
# Either heading is honest on the first read: a fresh database mints, and a stack that
# already has a live unconsumed code for this phone returns the same one. What must hold
# is that the page names one of the two states rather than nothing.
[[ "$RECOVERY_FIRST" == *"|Recovery code issued for this phone" || "$RECOVERY_FIRST" == *"|This is the code you already had" ]] \
  && pass "and names its state (${RECOVERY_FIRST#*|})" || bad "first-code heading: ${RECOVERY_FIRST#*|}"
grep -q 'recovery-target-facts' <<<"$RECOVERY_FIRST_PAGE" && pass "the code is shown beside its target facts" || bad "no target facts beside the code"
grep -q "data-expires-at=" <<<"$RECOVERY_FIRST_PAGE" && pass "the expiry is machine-readable" || bad "no data-expires-at"
grep -q "<time datetime=" <<<"$RECOVERY_FIRST_PAGE" && pass "and rendered as a <time>" || bad "no <time> for the expiry"
grep -q 'This is not pairing' <<<"$RECOVERY_FIRST_PAGE" && pass "the copy distinguishes recovery from pairing" || bad "no not-pairing sentence"
RECOVERY_AGAIN=$(curl -s -b "$RECOVERY_JAR" -c "$RECOVERY_JAR" "$BASE/f/$FAMILY/devices/$DEVICE")
grep -q 'class="restore-code"' <<<"$RECOVERY_AGAIN" && bad "a reload showed the recovery code again" || pass "a reload shows no recovery code"

# The repeated recovery: same unconsumed code, said as a reuse, same row.
CSRF=$(awk '$6=="pd_csrf" {print $7}' "$RECOVERY_JAR" | tail -1)
curl -s -o /dev/null -b "$RECOVERY_JAR" -c "$RECOVERY_JAR" --data-urlencode "csrf=$CSRF" \
  --data-urlencode "target=$DEVICE" "$BASE/f/$FAMILY/devices/$DEVICE/recovery-code"
RECOVERY_SECOND=$(read_recovery_code <<<"$(curl -s -b "$RECOVERY_JAR" -c "$RECOVERY_JAR" "$BASE/f/$FAMILY/devices/$DEVICE")")
check "asking again returns the same unconsumed code" "${RECOVERY_SECOND%%|*}" "$RECOVERY_CODE"
[[ "$RECOVERY_SECOND" == *"|This is the code you already had" ]] && pass "and says it was reused, not minted" || bad "second heading: ${RECOVERY_SECOND#*|}"

# Revoke: the code stops working, no replacement is minted, and the row is untouched.
CSRF=$(awk '$6=="pd_csrf" {print $7}' "$RECOVERY_JAR" | tail -1)
REVOKE_LOC=$(curl -s -o /dev/null -w '%{redirect_url}' -b "$RECOVERY_JAR" -c "$RECOVERY_JAR" \
  --data-urlencode "csrf=$CSRF" --data-urlencode "confirm=revoke" \
  "$BASE/f/$FAMILY/devices/$DEVICE/recovery-code/revoke")
[[ "$REVOKE_LOC" == *"notice=recovery-revoked"* ]] && pass "revoking lands on its own notice" || bad "revoke redirect: $REVOKE_LOC"
REVOKED_ROWS=$("${PSQL[@]}" "select count(*) from public.device_recovery_authorizations where device_id='$DEVICE' and revoked_at is not null and consumed_at is null")
[ "${REVOKED_ROWS:-0}" -ge 1 ] && pass "the code row is revoked" || bad "nothing was revoked"
OPEN_ROWS=$("${PSQL[@]}" "select count(*) from public.device_recovery_authorizations where device_id='$DEVICE' and revoked_at is null and consumed_at is null")
check "revoking minted no replacement" "$OPEN_ROWS" "0"
REVOKE_AUDIT=$("${PSQL[@]}" "select count(*) from public.audit_log where family_id='$FAMILY' and action='REVOKE_DEVICE_RECOVERY_CODE'")
[ "${REVOKE_AUDIT:-0}" -ge 1 ] && pass "and it is in the audit chain" || bad "no REVOKE_DEVICE_RECOVERY_CODE audit entry"

RECOVERY_DEVICE_AFTER=$("${PSQL[@]}" "select nickname || '|' || model || '|' || enrollment_state || '|' || family_id from public.devices where id='$DEVICE'")
check "the device row is exactly as it was" "$RECOVERY_DEVICE_AFTER" "$RECOVERY_DEVICE_BEFORE"
RECOVERY_COUNT_AFTER=$("${PSQL[@]}" "select count(*) from public.devices where family_id='$FAMILY'")
check "and no device was added or removed" "$RECOVERY_COUNT_AFTER" "$RECOVERY_COUNT_BEFORE"
rm -f "$RECOVERY_JAR"

echo "== issue a pause command =="
CSRF=$(awk '$6=="pd_csrf" {print $7}' "$JAR" | tail -1)
QUEUED_BEFORE=$("${PSQL[@]}" "select count(*) from public.commands where device_id='$DEVICE' and kind='pause' and state='queued';")
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" -c "$JAR" \
  -d "csrf=$CSRF" -d "kind=pause" \
  "$BASE/f/$FAMILY/devices/$DEVICE/commands")
check "command POST redirects" "$CODE" "303"
QUEUED=$("${PSQL[@]}" "select count(*) from public.commands where device_id='$DEVICE' and kind='pause' and state='queued';")
check "the queued pause count increased by one" "$QUEUED" "$((QUEUED_BEFORE + 1))"

# T24: a preset *is* the pause. `CommandApplier.applyPause` ends a pause at the command's
# own expires_at, so the row the portal issued is the assertion — a form that rendered
# four options and always sent an hour would pass every HTML check above.
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" -c "$JAR" \
  -d "csrf=$CSRF" -d "kind=pause" -d "pause_minutes=15" \
  "$BASE/f/$FAMILY/devices/$DEVICE/commands")
check "a preset pause posts and redirects" "$CODE" "303"
PAUSE_TTL=$("${PSQL[@]}" "select round(extract(epoch from (expires_at - issued_at)))::int from public.commands where device_id='$DEVICE' and kind='pause' order by issued_at desc limit 1;")
check "a 15-minute preset becomes a 900-second command" "$PAUSE_TTL" "900"

# T37: an expired tab comes back to the page it was working on, with a sentence — not to a
# 400 page a reload would re-post, and not silently to the overview.
CSRF_HEAD=$(mktemp)
CSRF_CODE=$(curl -s -o /dev/null -D "$CSRF_HEAD" -w '%{http_code}' -b "$JAR" \
  -d "csrf=not-the-cookie" -d "kind=pause" \
  "$BASE/f/$FAMILY/devices/$DEVICE/commands")
check "a stale token is a redirect, not a 400" "$CSRF_CODE" "303"
CSRF_LOC=$(sed -n 's/^[Ll]ocation: *//p' "$CSRF_HEAD" | tr -d '\r' | head -1)
check "the stale token returns to the phone's page" "$CSRF_LOC" "/f/$FAMILY/devices/$DEVICE?error=session"
CSRF_BODY=$(curl -s -b "$JAR" "$BASE$CSRF_LOC")
grep -q 'role="alert"' <<<"$CSRF_BODY" && pass "the page announces the expired form" || bad "the expired form was silent"
grep -q "nothing was changed" <<<"$CSRF_BODY" && pass "and says that nothing was changed" || bad "no sentence about the refusal"
rm -f "$CSRF_HEAD"

echo "== a device belongs to the family in the path =="
# T47. A parent can be a member of two households, and row-level security then lets her
# read a phone in either one — so a page that reads the device by id alone renders the
# other household's phone under this family's name, navigation and controls. The path
# names one family; a phone that is not in it is not found here.
OTHER_FAMILY=d0d0d0d0-0000-0000-0000-000000000002
OTHER_DEVICE=d0d0d0d0-0000-0000-0000-0000000000d2
PARENT_ID=$("${PSQL[@]}" "select id from auth.users where email='$EMAIL';" | tr -d ' ')
[ -n "$PARENT_ID" ] && pass "the signed-in parent is identified for the second household" || bad "no parent id for $EMAIL"
"${PSQL[@]}" "insert into public.families (id, name, created_by) values ('$OTHER_FAMILY', 'Second household', '$PARENT_ID') on conflict (id) do nothing;" >/dev/null
"${PSQL[@]}" "insert into public.family_memberships (family_id, user_id, role, status) values ('$OTHER_FAMILY', '$PARENT_ID', 'owner', 'active') on conflict (family_id, user_id) do nothing;" >/dev/null
"${PSQL[@]}" "insert into public.devices (id, family_id, nickname, public_key_pem, key_fingerprint, enrollment_state, policy_state) values ('$OTHER_DEVICE', '$OTHER_FAMILY', 'Second phone', 'e2e-key', 'fp-e2e-other-family', 'active', 'active') on conflict (id) do nothing;" >/dev/null
OTHER_VISIBLE=$("${PSQL[@]}" "select count(*) from public.devices where id='$OTHER_DEVICE' and family_id='$OTHER_FAMILY';" | tr -d ' ')
check "the fixture phone exists in the second household" "$OTHER_VISIBLE" "1"

# The same session, the same row, two different paths: the family in the path decides.
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" "$BASE/f/$FAMILY/devices/$OTHER_DEVICE/managed")
check "another household's phone is not found on /managed" "$CODE" "404"
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" "$BASE/f/$FAMILY/devices/$OTHER_DEVICE/owner")
check "another household's phone is not found on /owner" "$CODE" "404"
# …and the check is scoped, not a blanket refusal: this family's own phone still renders.
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/managed")
check "this family's own phone still renders /managed" "$CODE" "200"
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/owner")
check "this family's own phone still renders /owner" "$CODE" "200"

# Put the fixtures back before anything else runs. `/` is the family chooser for a parent
# who belongs to two households, and every later assertion here — and every later run of
# this file — expects the one seeded family. The check is the scoping, not the second
# household; leaving it behind would quietly change the product's first page.
"${PSQL[@]}" "$REWIND delete from public.audit_log where family_id='$OTHER_FAMILY';" >/dev/null
"${PSQL[@]}" "delete from public.devices where id='$OTHER_DEVICE';" >/dev/null
"${PSQL[@]}" "delete from public.family_memberships where family_id='$OTHER_FAMILY';" >/dev/null
# `families` carries the same tenant guard as the evidence tables, so the rewind has to be
# in the same statement (it is transaction-local, and each psql call is its own transaction).
"${PSQL[@]}" "$REWIND delete from public.families where id='$OTHER_FAMILY';" >/dev/null
OTHER_LEFT=$("${PSQL[@]}" "select count(*) from public.families where id='$OTHER_FAMILY';" | tr -d ' ')
check "the second household is gone again" "$OTHER_LEFT" "0"

# The app-update and Device Owner controls must never appear for an ordinary phone.
# This fixture is deliberately promoted only after the ordinary command path above,
# so the page assertions below prove the managed-device boundary rather than relying
# on a globally managed seed.
"${PSQL[@]}" "update public.devices set info = coalesce(info, '{}'::jsonb) || jsonb_build_object('device_owner', 'true') where id='$DEVICE';" >/dev/null

echo "== queue an app-update check =="
BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE")
grep -q 'value="check_update"' <<<"$BODY" && pass "the portal offers an app-update check" || bad "app-update check control missing"
UPDATE_BEFORE=$("${PSQL[@]}" "select count(*) from public.commands where device_id='$DEVICE' and kind='check_update' and state='queued';")
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" -c "$JAR" \
  -d "csrf=$CSRF" -d "kind=check_update" \
  "$BASE/f/$FAMILY/devices/$DEVICE/commands")
check "app-update command POST redirects" "$CODE" "303"
UPDATE_AFTER=$("${PSQL[@]}" "select count(*) from public.commands where device_id='$DEVICE' and kind='check_update' and state='queued';")
check "the queued app-update count increased by one" "$UPDATE_AFTER" "$((UPDATE_BEFORE + 1))"

echo "== Device Owner unenrollment is guarded =="
BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE")
grep -q "Stop managing this phone" <<<"$BODY" && pass "the managed device offers Device Owner removal" || bad "unenrollment control missing"
grep -q "Type <strong>UNENROLL</strong>" <<<"$BODY" && pass "unenrollment asks for a typed confirmation" || bad "unenrollment confirmation missing"
UNENROLL_BEFORE=$("${PSQL[@]}" "select count(*) from public.commands where device_id='$DEVICE' and kind='unenroll_device_owner' and state='queued';")
WRONG=$(curl -s -o /dev/null -w '%{redirect_url}' -b "$JAR" -c "$JAR" \
  -d "csrf=$CSRF" -d "kind=unenroll_device_owner" -d "confirmation=nope" \
  "$BASE/f/$FAMILY/devices/$DEVICE/commands")
[[ "$WRONG" == *"error=Type+UNENROLL+to+confirm"* ]] && pass "an untyped unenrollment is refused" || bad "wrong unenrollment confirmation went to $WRONG"
UNENROLL_AFTER_WRONG=$("${PSQL[@]}" "select count(*) from public.commands where device_id='$DEVICE' and kind='unenroll_device_owner' and state='queued';")
check "a refused unenrollment queues nothing" "$UNENROLL_AFTER_WRONG" "$UNENROLL_BEFORE"

echo "== publish a policy =="
NEW_BODY='{"rules":{"apps":[{"package":"com.instagram.android","daily_budget_seconds":1800}],"exceptions":[{"kind":"emergency_calling"}]},"capture":{},"collection":{"required":[]}}'
# Keep the body: a 400 here is a validation sentence, and discarding it turns "publish is
# broken" into a hunt. The page states exactly what it refused and why.
CODE=$(curl -s -o /tmp/publish-response.html -w '%{http_code}' -b "$JAR" -c "$JAR" \
  --data-urlencode "csrf=$CSRF" --data-urlencode "mode=raw" --data-urlencode "raw_body=$NEW_BODY" \
  "$BASE/f/$FAMILY/devices/$DEVICE/policy")
if [ "$CODE" != "303" ]; then
  bad "publish redirects (got '$CODE'): $(grep -oE '<div class="notice[^>]*>[^<]*' /tmp/publish-response.html | sed 's/.*>//' | head -1)"
else
  pass "publish redirects ($CODE)"
fi

REV=$("${PSQL[@]}" "select current_revision from public.policies where device_id='$DEVICE';" | tr -d ' ')
# "Advanced by exactly one" asserts that nothing else published in between, which is not
# this test's business: a limit run, a device retry, or a second gate advances the same
# counter legitimately, and the check then fails as though publishing were broken. Assert
# what this test controls — that the counter moved, and that the revision now at the head
# carries the body published here.
if [ "${REV:-0}" -gt "${REV_BEFORE:-0}" ]; then
  pass "revision advanced ($REV_BEFORE → $REV)"
else
  bad "revision did not advance (still $REV)"
fi

SIG=$("${PSQL[@]}" "select length(signature) from public.policy_revisions where device_id='$DEVICE' and revision=$REV;")
[ "${SIG:-0}" -gt 40 ] && pass "revision $REV carries a real Ed25519 signature ($SIG chars)" || bad "signature missing or short (${SIG:-none})"

HASH=$("${PSQL[@]}" "select body_sha256 from public.policy_revisions where device_id='$DEVICE' and revision=$REV;")
[ -n "$HASH" ] && pass "body_sha256 recorded" || bad "no hash recorded"

echo "== an impatient second click is not a second revision =="
CODE=$(curl -s -D /tmp/pd-hdr -o /dev/null -w '%{http_code}' -b "$JAR" -c "$JAR" \
  --data-urlencode "csrf=$CSRF" --data-urlencode "mode=raw" --data-urlencode "raw_body=$NEW_BODY" \
  "$BASE/f/$FAMILY/devices/$DEVICE/policy")
check "repeat publish redirects" "$CODE" "303"
grep -qi "ok=unchanged" /tmp/pd-hdr && pass "an identical policy is reported unchanged" || bad "identical publish created a revision"
# Same reasoning: the unchanged report above is the assertion. The head may legitimately
# be a revision another publisher created, so compare the head's body to the body that was
# already in force rather than to the counter this test happened to read.
REV2=$("${PSQL[@]}" "select current_revision from public.policies where device_id='$DEVICE';" | tr -d ' ')
HASH2=$("${PSQL[@]}" "select body_sha256 from public.policy_revisions where device_id='$DEVICE' order by revision desc limit 1;")
[ "$HASH2" = "$HASH" ] && pass "an identical publish left the signed body unchanged (head $REV2)" || bad "the head body changed despite 'unchanged'"

echo "== the page says what just happened, and what is in force =="
PAGE=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/policy?ok=published")
grep -q "Saved as revision $REV" <<<"$PAGE" && pass "publishing confirms in a sentence, naming the revision" || bad "no confirmation sentence"
grep -q "not on the phone yet" <<<"$PAGE" && pass "an unconfirmed revision is labelled as not yet on the phone" || bad "in-force state missing"

echo "== a confirmed Device Owner unenrollment is signed and queued =="
UNENROLL_BEFORE_VALID=$("${PSQL[@]}" "select count(*) from public.commands where device_id='$DEVICE' and kind='unenroll_device_owner' and state='queued';")
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" -c "$JAR" \
  -d "csrf=$CSRF" -d "kind=unenroll_device_owner" -d "confirmation=UNENROLL" \
  "$BASE/f/$FAMILY/devices/$DEVICE/commands")
check "confirmed unenrollment redirects" "$CODE" "303"
UNENROLL_AFTER_VALID=$("${PSQL[@]}" "select count(*) from public.commands where device_id='$DEVICE' and kind='unenroll_device_owner' and state='queued';")
check "confirmed unenrollment queues one command" "$UNENROLL_AFTER_VALID" "$((UNENROLL_BEFORE_VALID + 1))"
AUTH_CANONICAL=$("${PSQL[@]}" "select length(payload->'authorization'->>'canonical') from public.commands where device_id='$DEVICE' and kind='unenroll_device_owner' order by issued_at desc limit 1;" | tr -d ' ')
[ "${AUTH_CANONICAL:-0}" -gt 40 ] && pass "the queued unenrollment carries a bound authorization" || bad "queued unenrollment lacks its authorization"

echo "== invalid policy is rejected =="
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" -c "$JAR" \
  --data-urlencode "csrf=$CSRF" --data-urlencode "mode=raw" --data-urlencode "raw_body={broken json" \
  "$BASE/f/$FAMILY/devices/$DEVICE/policy")
check "malformed JSON returns 400" "$CODE" "400"

echo "== a policy without an emergency exception is rejected =="
UNSAFE='{"rules":{"apps":[],"exceptions":[]}}'
BODY=$(curl -s -b "$JAR" -c "$JAR" --data-urlencode "csrf=$CSRF" --data-urlencode "mode=raw" --data-urlencode "raw_body=$UNSAFE" \
  "$BASE/f/$FAMILY/devices/$DEVICE/policy")
grep -q "rejected this policy" <<<"$BODY" && pass "server-side validation surfaced to the parent" || bad "no validation message"

echo "== the structured editor builds a valid policy =="
# Two rows, including a blank one that must be ignored: the editor has to turn
# minutes into seconds and drop empty inputs rather than publishing them.
BEFORE_APPS=$("${PSQL[@]}" "select coalesce(jsonb_array_length((select body from public.policy_revisions where device_id='$DEVICE' order by revision desc limit 1)->'rules'->'apps'), 0);")
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" -c "$JAR" \
  --data-urlencode "csrf=$CSRF" \
  --data-urlencode "app_package=com.android.chrome" --data-urlencode "app_minutes=45" \
  --data-urlencode "app_package=com.instagram.android" --data-urlencode "app_minutes=0" \
  --data-urlencode "app_package=" --data-urlencode "app_minutes=60" \
  "$BASE/f/$FAMILY/devices/$DEVICE/policy")
check "structured publish redirects" "$CODE" "303"

APPS=$("${PSQL[@]}" "select string_agg(a->>'package' || '=' || (a->>'daily_budget_seconds'), ',' order by a->>'package') from public.policy_revisions r, jsonb_array_elements(r.body->'rules'->'apps') a where r.device_id='$DEVICE' and r.revision=(select max(revision) from public.policy_revisions where device_id='$DEVICE');")
check "minutes became seconds, blank row dropped" "$APPS" "com.android.chrome=2700,com.instagram.android=0"

EXC=$("${PSQL[@]}" "select count(*) from public.policy_revisions r, jsonb_array_elements(r.body->'rules'->'exceptions') e where r.device_id='$DEVICE' and r.revision=(select max(revision) from public.policy_revisions where device_id='$DEVICE') and e->>'kind'='emergency_calling';")
check "the emergency exception is preserved" "$EXC" "1"

echo "== a bad package name is refused before publishing =="
BODY=$(curl -s -b "$JAR" -c "$JAR" --data-urlencode "csrf=$CSRF" \
  --data-urlencode "app_package=not a package" --data-urlencode "app_minutes=30" \
  "$BASE/f/$FAMILY/devices/$DEVICE/policy")
grep -q "is not a valid package name" <<<"$BODY" && pass "invalid package rejected locally" || bad "invalid package accepted"

echo "== a policy can require collection categories =="
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" -c "$JAR" \
  --data-urlencode "csrf=$CSRF" \
  --data-urlencode "app_package=com.android.chrome" --data-urlencode "app_minutes=45" \
  --data-urlencode "require_category=usage" --data-urlencode "require_category=notifications" \
  "$BASE/f/$FAMILY/devices/$DEVICE/policy")
check "publish with requirements redirects" "$CODE" "303"

REQUIRED=$("${PSQL[@]}" "select body #> '{rules,collection,required}' from public.policy_revisions where device_id='$DEVICE' order by revision desc limit 1;")
check "the requirements are stored" "$REQUIRED" '["usage", "notifications"]'

BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE")
grep -q "Collection the policy requires" <<<"$BODY" && pass "the device page names the requirement" || bad "requirement not shown"
grep -q "has not agreed to it" <<<"$BODY" && pass "an unmet requirement is a visible gap" || bad "gap not surfaced"

echo "== an unknown device is a 404, not a crash =="
# Previously the POST handlers dereferenced a null device and returned 500 with a
# stack trace; a missing device must look exactly like a family you cannot see.
UNKNOWN=00000000-0000-0000-0000-00000000dead
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" -c "$JAR" \
  --data-urlencode "csrf=$CSRF" -d "kind=pause" \
  "$BASE/f/$FAMILY/devices/$UNKNOWN/commands")
check "command POST to an unknown device" "$CODE" "404"
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" -c "$JAR" \
  --data-urlencode "csrf=$CSRF" --data-urlencode 'body={"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]}}' \
  "$BASE/f/$FAMILY/devices/$UNKNOWN/policy")
check "policy POST to an unknown device" "$CODE" "404"

echo "== a device rejection is explained =="
# A rejected policy means the limits are not in force, so the portal must say so
# in words a parent can act on rather than showing a status code.
"${PSQL[@]}" "$REWIND delete from public.policy_acknowledgements where device_id='$DEVICE' and revision=999;" >/dev/null
"${PSQL[@]}" "insert into public.policy_acknowledgements (family_id, device_id, revision, result, reason_code) values ('$FAMILY','$DEVICE',999,'rejected','signature_invalid');" >/dev/null
BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE")
grep -q "refused revision 999" <<<"$BODY" && pass "the rejection is surfaced on the device page" || bad "rejection not shown"
grep -q "did not verify against the key" <<<"$BODY" && pass "the reason is explained in plain language" || bad "reason not explained"
grep -q "not in force" <<<"$BODY" && pass "the consequence is stated" || bad "consequence not stated"
"${PSQL[@]}" "$REWIND delete from public.policy_acknowledgements where device_id='$DEVICE' and revision=999;" >/dev/null

echo "== a child's request can be answered =="
# The block screen tells a child to ask a parent. This is that ask, end to end.
"${PSQL[@]}" "delete from public.time_requests where device_id='$DEVICE';" >/dev/null
REQ=$("${PSQL[@]}" "insert into public.time_requests (family_id, device_id, package_name, minutes_requested, note) values ('$FAMILY','$DEVICE','com.android.chrome',15,'one more video') returning id;" | head -1 | tr -d '[:space:]')
BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE")
grep -q "Asks waiting for an answer" <<<"$BODY" && pass "the request appears on the device page" || bad "request not shown"
# The same ask is answerable from two pages, so each form says which page it is on: the
# answer has to come back there, with the sentence that says what happened.
grep -q "name=\"return_to\" value=\"/f/$FAMILY/devices/$DEVICE\"" <<<"$BODY" \
  && pass "the ask on the phone's page remembers that page" || bad "the device-page ask carries no return_to"
REQS=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/requests")
grep -q "name=\"return_to\" value=\"/f/$FAMILY/requests\"" <<<"$REQS" \
  && pass "the ask on Requests remembers Requests" || bad "the Requests form carries no return_to"

# The count belongs to the frame, not to one page: a parent who is looking at the overview
# or at the phone has to see that a child is waiting without opening Requests first. The
# expected number is read from the database, so a row left behind by another block cannot
# make this assertion quietly mean something else.
WANT=$("${PSQL[@]}" "select count(*) from public.time_requests where family_id='$FAMILY' and state='pending';" | tr -d '[:space:]')
[ "${WANT:-0}" -ge 1 ] && pass "the family has $WANT waiting ask(s) to count" || bad "no pending ask to count"
HOME_NAV=$(curl -s -b "$JAR" "$BASE/f/$FAMILY" | sed -n '/<nav aria-label="Family navigation">/,/<\/nav>/p')
grep -q "href=\"/f/$FAMILY/requests\"[^>]*>Requests <span class=\"pill\" aria-hidden=\"true\">$WANT</span><span class=\"sr-only\">($WANT pending)</span></a>" <<<"$HOME_NAV" \
  && pass "the header counts the waiting asks beside Requests" || bad "the header does not count the ask"
grep -q "href=\"/f/$FAMILY\" aria-current=\"page\">Home</a>" <<<"$HOME_NAV" \
  && pass "the header marks the page it is on" || bad "the header does not mark the current page"
PHONE_NAV=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE" | sed -n '/<nav aria-label="Family navigation">/,/<\/nav>/p')
grep -q "($WANT pending)" <<<"$PHONE_NAV" \
  && pass "the count travels to the phone's own page" || bad "the count is only on the overview"
REQ_NAV=$(sed -n '/<nav aria-label="Family navigation">/,/<\/nav>/p' <<<"$REQS")
grep -q "href=\"/f/$FAMILY/requests\" aria-current=\"page\">Requests" <<<"$REQ_NAV" \
  && pass "Requests marks itself as the current page" || bad "Requests is not marked current"

echo "== a child entity can be merged into another phone, and deleted, from the device page =="
# The card's two actions, against the real stack. A second phone is a fixture row of
# this family (the seed has one), removed again at the end of this block; the seeded
# phone is the survivor, so nothing later in this script loses its device.
#
# The audit chain is append-only and survives the run, so every count below is a delta
# against a baseline: a second run of this script must assert the same one entry.
ENTITY_DEVICE=d0d0d0d0-0000-0000-0000-0000000000d9
ENTITY_DELETE_DEVICE=d0d0d0d0-0000-0000-0000-0000000000d8
"${PSQL[@]}" "$REWIND delete from public.commands where device_id in ('$ENTITY_DEVICE','$ENTITY_DELETE_DEVICE');" >/dev/null
"${PSQL[@]}" "$REWIND delete from public.device_aliases where device_id in ('$ENTITY_DEVICE','$ENTITY_DELETE_DEVICE');" >/dev/null
"${PSQL[@]}" "$REWIND delete from public.devices where id in ('$ENTITY_DEVICE','$ENTITY_DELETE_DEVICE');" >/dev/null
MERGE_AUDIT_BEFORE=$("${PSQL[@]}" "select count(*) from public.audit_log where family_id='$FAMILY' and action='MERGE_CHILD_ENTITIES' and detail->>'source'='$ENTITY_DEVICE';" | tr -d ' ')
DELETE_AUDIT_BEFORE=$("${PSQL[@]}" "select count(*) from public.audit_log where family_id='$FAMILY' and action='DELETE_CHILD_ENTITY' and detail->>'source'='$ENTITY_DELETE_DEVICE';" | tr -d ' ')
"${PSQL[@]}" "insert into public.devices (id, family_id, nickname, public_key_pem, key_fingerprint, enrollment_state, policy_state, install_id, created_at)
  values ('$ENTITY_DEVICE', '$FAMILY', 'Old duplicate', 'entity-key', 'fp-e2e-entity', 'active', 'active', 'install-e2e-entity', now() - interval '2 days');" >/dev/null
"${PSQL[@]}" "insert into public.commands (family_id, device_id, kind, expires_at, state)
  values ('$FAMILY', '$ENTITY_DEVICE', 'pause', now() + interval '1 hour', 'queued');" >/dev/null

ENTITY_BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$ENTITY_DEVICE")
grep -q 'id="child-entity"' <<<"$ENTITY_BODY" && pass "the device page offers the delete/merge card" || bad "no child-entity card"
grep -q "/devices/$ENTITY_DEVICE/merge-child-entity" <<<"$ENTITY_BODY" \
  && pass "the merge form posts from this phone" || bad "no merge form"
ENTITY_CSRF=$(sed -n 's/.*name="csrf" value="\([^"]*\)".*/\1/p' <<<"$ENTITY_BODY" | head -1)

# A merge without the typed name changes nothing.
ENTITY_WRONG=$(curl -s -o /dev/null -w '%{redirect_url}' -b "$JAR" -c "$JAR" \
  -d "csrf=$ENTITY_CSRF" -d "confirm=nope" -d "survivor=$DEVICE" \
  "$BASE/f/$FAMILY/devices/$ENTITY_DEVICE/merge-child-entity")
[[ "$ENTITY_WRONG" == *"error=confirm-name"* ]] && pass "a merge without the name is refused" || bad "wrong merge confirmation went to $ENTITY_WRONG"
ENTITY_TOMBSTONE=$("${PSQL[@]}" "select coalesce(tombstone_kind,'') from public.devices where id='$ENTITY_DEVICE';" | tr -d ' ')
check "the refused merge left the row alone" "$ENTITY_TOMBSTONE" ""

# The real merge: the source is tombstoned, its identifiers become the survivor's
# aliases, its queued command is cancelled, and exactly one audit entry names all three.
ENTITY_MERGE=$(curl -s -o /dev/null -w '%{http_code} %{redirect_url}' -b "$JAR" -c "$JAR" \
  -d "csrf=$ENTITY_CSRF" -d "confirm=Old duplicate" -d "survivor=$DEVICE" \
  "$BASE/f/$FAMILY/devices/$ENTITY_DEVICE/merge-child-entity")
check "the merge redirects" "${ENTITY_MERGE%% *}" "303"
check "to the survivor it kept" "${ENTITY_MERGE#* }" "$BASE/f/$FAMILY/devices/$DEVICE?notice=device-merged"
check "the source row is a tombstone naming the survivor" \
  "$("${PSQL[@]}" "select tombstone_kind || '|' || merged_into_device_id from public.devices where id='$ENTITY_DEVICE';" | tr -d ' ')" \
  "merged|$DEVICE"
check "its install id is an alias of the survivor" \
  "$("${PSQL[@]}" "select count(*) from public.device_aliases where device_id='$ENTITY_DEVICE' and survivor_device_id='$DEVICE' and alias_kind='install_id' and alias_value='install-e2e-entity';" | tr -d ' ')" \
  "1"
check "its queued command was cancelled, not left deliverable" \
  "$("${PSQL[@]}" "select state from public.commands where device_id='$ENTITY_DEVICE';" | tr -d ' ')" \
  "cancelled"
check "one audit entry names actor, source and survivor" \
  "$("${PSQL[@]}" "select count(*) - $MERGE_AUDIT_BEFORE from public.audit_log where family_id='$FAMILY' and action='MERGE_CHILD_ENTITIES' and detail->>'source'='$ENTITY_DEVICE' and detail->>'survivor'='$DEVICE' and detail->>'actor' is not null;" | tr -d ' ')" \
  "1"
ENTITY_RETRY=$(curl -s -o /dev/null -w '%{redirect_url}' -b "$JAR" -c "$JAR" \
  -d "csrf=$ENTITY_CSRF" -d "confirm=Old duplicate" -d "survivor=$DEVICE" \
  "$BASE/f/$FAMILY/devices/$ENTITY_DEVICE/merge-child-entity")
[[ "$ENTITY_RETRY" == *"notice=device-already-tombstoned"* ]] && pass "a retry is idempotent and says so" || bad "retry went to $ENTITY_RETRY"
check "and wrote no second audit entry" \
  "$("${PSQL[@]}" "select count(*) - $MERGE_AUDIT_BEFORE from public.audit_log where family_id='$FAMILY' and action='MERGE_CHILD_ENTITIES' and detail->>'source'='$ENTITY_DEVICE';" | tr -d ' ')" \
  "1"

# A delete on a third row: tombstoned as deleted, with its own audit entry.
"${PSQL[@]}" "insert into public.devices (id, family_id, nickname, public_key_pem, key_fingerprint, enrollment_state, policy_state, install_id, created_at)
  values ('$ENTITY_DELETE_DEVICE', '$FAMILY', 'Lost phone', 'entity-key-2', 'fp-e2e-entity-2', 'active', 'active', 'install-e2e-entity-2', now() - interval '2 days');" >/dev/null
DELETE_BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$ENTITY_DELETE_DEVICE")
DELETE_CSRF=$(sed -n 's/.*name="csrf" value="\([^"]*\)".*/\1/p' <<<"$DELETE_BODY" | head -1)
ENTITY_DELETE=$(curl -s -o /dev/null -w '%{http_code} %{redirect_url}' -b "$JAR" -c "$JAR" \
  -d "csrf=$DELETE_CSRF" -d "confirm=Lost phone" \
  "$BASE/f/$FAMILY/devices/$ENTITY_DELETE_DEVICE/delete-child-entity")
check "the delete redirects" "${ENTITY_DELETE%% *}" "303"
check "to its own notice" "${ENTITY_DELETE#* }" "$BASE/f/$FAMILY/devices/$ENTITY_DELETE_DEVICE?notice=device-deleted#child-entity"
check "the row is a deleted tombstone, detached from any account" \
  "$("${PSQL[@]}" "select tombstone_kind || '|' || coalesce(user_id::text,'none') from public.devices where id='$ENTITY_DELETE_DEVICE';" | tr -d ' ')" \
  "deleted|none"
check "and it has its own audit entry" \
  "$("${PSQL[@]}" "select count(*) - $DELETE_AUDIT_BEFORE from public.audit_log where family_id='$FAMILY' and action='DELETE_CHILD_ENTITY' and detail->>'source'='$ENTITY_DELETE_DEVICE';" | tr -d ' ')" \
  "1"

# The survivor still renders as a live phone (nothing above touched it).
SURVIVOR_CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE")
check "the survivor's page still renders" "$SURVIVOR_CODE" "200"

# The two fixture rows go. Their audit entries stay - the chain is append-only - which is
# why the counts above are deltas.
"${PSQL[@]}" "$REWIND delete from public.commands where device_id in ('$ENTITY_DEVICE','$ENTITY_DELETE_DEVICE');" >/dev/null
"${PSQL[@]}" "$REWIND delete from public.device_aliases where device_id in ('$ENTITY_DEVICE','$ENTITY_DELETE_DEVICE');" >/dev/null
"${PSQL[@]}" "$REWIND delete from public.devices where id in ('$ENTITY_DEVICE','$ENTITY_DELETE_DEVICE');" >/dev/null

echo "== a phone can be removed from the family, and only deliberately =="
BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE")
grep -q "Remove this phone" <<<"$BODY" && pass "the device page offers removal" || bad "no removal control"
# The confirmation is the phone's own name: two handsets a scroll apart can share a word
# (REMOVE fits both) but cannot share a name. The expected label is HTML-escaped, because
# the page escapes it and a name is whatever the child typed.
NICKNAME=$("${PSQL[@]}" "select nickname from public.devices where id='$DEVICE';" | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//')
NICKNAME_HTML=$(python3 -c 'import html,sys;print(html.escape(sys.argv[1], quote=True))' "$NICKNAME")
grep -qF "Type <strong>$NICKNAME_HTML</strong> to confirm" <<<"$BODY" \
  && pass "removal asks for this phone's name" || bad "removal does not ask for '$NICKNAME'"
grep -q "Type <strong>UNENROLL</strong>" <<<"$BODY" \
  && pass "offboarding still asks for the v0.5.3 word" || bad "the UNENROLL guard went missing"
CSRF_REMOVE=$(sed -n 's/.*name="csrf" value="\([^"]*\)".*/\1/p' <<<"$BODY" | head -1)
# The name is checked on the server, not by disabling the button: a wrong name must
# change nothing, and the phone must still be reporting afterwards.
WRONG=$(curl -s -o /dev/null -w '%{redirect_url}' -b "$JAR" -c "$JAR" \
  -d "csrf=$CSRF_REMOVE" -d "confirm=nope" "$BASE/f/$FAMILY/devices/$DEVICE/remove")
[[ "$WRONG" == *"error=confirm-name"* ]] && pass "a removal without the name is refused" || bad "wrong confirmation went to $WRONG"
WRONG_BODY=$(curl -s -b "$JAR" "$WRONG")
grep -q "not this phone" <<<"$WRONG_BODY" \
  && pass "the refusal says what was wrong, on the page it came from" || bad "the refused removal said nothing"
STATE=$("${PSQL[@]}" "select enrollment_state from public.devices where id='$DEVICE'" | tr -d ' ')
[ "$STATE" = "active" ] && pass "the phone is untouched after a refused removal" || bad "state became $STATE"
grep -q "one more video" <<<"$BODY" && pass "the child's note is shown" || bad "note missing"


echo "== starting over on the phone is confirmed by its name, and queues nothing otherwise =="
# The route that erases a diary reads the same name the page printed. A refused reset must
# not have queued a command: the phone applies whatever is in the queue on its next check-in.
RESET_BEFORE=$("${PSQL[@]}" "select count(*) from public.commands where device_id='$DEVICE' and kind='reset_device';")
RESET_WRONG=$(curl -s -o /dev/null -w '%{redirect_url}' -b "$JAR" -c "$JAR" \
  -d "csrf=$CSRF_REMOVE" -d "kind=reset_device" -d "confirm=nope" "$BASE/f/$FAMILY/devices/$DEVICE/commands")
[[ "$RESET_WRONG" == *"error=confirm-reset"* ]] && pass "a reset without the name is refused" || bad "wrong reset confirmation went to $RESET_WRONG"
RESET_AFTER=$("${PSQL[@]}" "select count(*) from public.commands where device_id='$DEVICE' and kind='reset_device';")
check "a refused reset queues nothing" "$RESET_AFTER" "$RESET_BEFORE"

ANSWER=$(curl -s -o /dev/null -w '%{http_code} %{redirect_url}' -b "$JAR" -c "$JAR" \
  --data-urlencode "csrf=$CSRF" --data-urlencode "decision=approve" --data-urlencode "minutes=20" \
  --data-urlencode "return_to=/f/$FAMILY/requests" \
  "$BASE/f/$FAMILY/time-requests/$REQ")
check "approving redirects" "${ANSWER%% *}" "303"
check "the answer returns to the page it was given on" "${ANSWER#* }" \
  "$BASE/f/$FAMILY/requests?notice=time-request-approved"

STATE=$("${PSQL[@]}" "select state from public.time_requests where id='$REQ';")
check "the request is approved" "$STATE" "approved"

BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/requests?notice=time-request-approved")
grep -q "Time granted" <<<"$BODY" && pass "Requests confirms the grant" || bad "no confirmation on Requests"

# Denying from the phone's page must come back to the phone's page, not to Requests: the
# parent is looking at the phone, and the confirmation belongs where the control was.
REQ2=$("${PSQL[@]}" "insert into public.time_requests (family_id, device_id, package_name, minutes_requested, note) values ('$FAMILY','$DEVICE','com.android.chrome',15,'again') returning id;" | head -1 | tr -d '[:space:]')
DENIED=$(curl -s -o /dev/null -w '%{http_code} %{redirect_url}' -b "$JAR" -c "$JAR" \
  --data-urlencode "csrf=$CSRF" --data-urlencode "decision=deny" --data-urlencode "minutes=15" \
  --data-urlencode "return_to=/f/$FAMILY/devices/$DEVICE" \
  "$BASE/f/$FAMILY/time-requests/$REQ2")
check "denying redirects" "${DENIED%% *}" "303"
check "and returns to the phone's own page" "${DENIED#* }" \
  "$BASE/f/$FAMILY/devices/$DEVICE?notice=time-request-denied"
STATE=$("${PSQL[@]}" "select state from public.time_requests where id='$REQ2';")
check "the denied request is denied" "$STATE" "denied"
BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE?notice=time-request-denied")
grep -q "No time added" <<<"$BODY" && pass "the phone's page says no time was added" || bad "no denial sentence"

GRANTED=$("${PSQL[@]}" "select payload->>'minutes' from public.commands where device_id='$DEVICE' and kind='bonus_time' order by issued_at desc limit 1;")
check "approval issued a bonus the device can act on" "$GRANTED" "20"


echo "== a child's ask is answerable from the family overview =="
# The overview is the page a parent opens first, so a child who is waiting must be
# visible there — not one click away on Requests — and the answer has to come back to
# the page it was given on, with the sentence that says what happened.
# Both asks exist before either is answered. REQ4 is on a fixture phone of its own:
# the RPC refuses a grant within 15 minutes of a denial on that phone, and the table
# allows only one pending request per (device, app). The quick answer is granted before
# the overview denial so the test exercises the control, not the cooldown.
QUICK_DEVICE=d0d0d0d0-0000-0000-0000-0000000000d7
"${PSQL[@]}" "insert into public.devices (id, family_id, nickname, public_key_pem, key_fingerprint, enrollment_state, policy_state, install_id, created_at)
  values ('$QUICK_DEVICE', '$FAMILY', 'Quick phone', 'quick-key', 'fp-e2e-quick', 'active', 'active', 'install-e2e-quick', now());" >/dev/null
REQ3=$("${PSQL[@]}" "insert into public.time_requests (family_id, device_id, package_name, minutes_requested, note) values ('$FAMILY','$DEVICE','com.android.chrome',15,'from home') returning id;" | head -1 | tr -d '[:space:]')
REQ4=$("${PSQL[@]}" "insert into public.time_requests (family_id, device_id, package_name, minutes_requested, note) values ('$FAMILY','$QUICK_DEVICE','com.android.settings',15,'half an hour please') returning id;" | head -1 | tr -d '[:space:]')
HOME_PAGE=$(curl -s -b "$JAR" "$BASE/f/$FAMILY")
ASKS=$(sed -n '/id="asks-waiting"/,/<\/section>/p' <<<"$HOME_PAGE")
[ -n "$ASKS" ] && pass "the overview leads with the ask" || bad "the overview does not list the ask"
grep -q "name=\"return_to\" value=\"/f/$FAMILY\"" <<<"$ASKS" \
  && pass "the overview's answer stays on the overview" || bad "the overview form carries no return_to"
grep -q "aria-label=\"+15m: Approve 15 more minutes for Chrome on " <<<"$ASKS" \
  && pass "the quarter-hour answer names the app and the phone" || bad "the quarter-hour button is not named"
grep -q "aria-label=\"Decline: Deny the request for Chrome on " <<<"$ASKS" \
  && pass "the refusal names the app and the phone" || bad "the refusal button is not named"
grep -q "<time datetime=\"20" <<<"$ASKS" \
  && pass "the ask carries a machine-readable time" || bad "the ask has no <time datetime>"
grep -q "<script" <<<"$ASKS" && bad "the ask section needs script" || pass "answering needs no script"

# The queue's answers are one field, not a form to fill in: `grant=30` has to become a
# thirty-minute bonus on the phone, because the button the parent pressed is what the route
# reads. The reason the child typed is a chip beside the ask rather than a paragraph the
# table has to widen for. This reads the same overview, before the quick grant below.
QUEUE=$HOME_PAGE
grep -q "name=\"grant\" value=\"15\" aria-label=\"+15m: Approve 15 more minutes for " <<<"$QUEUE" \
  && pass "a quarter hour is one click, named for its app and phone" || bad "the queue has no +15m answer"
grep -q "name=\"grant\" value=\"30\" aria-label=\"+30m: Approve 30 more minutes for " <<<"$QUEUE" \
  && pass "half an hour is one click" || bad "the queue has no +30m answer"
grep -q "class=\"pill reason\">half an hour please<" <<<"$QUEUE" \
  && pass "the child's reason is a chip beside the ask" || bad "the reason is not a chip"
QUICK=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" -c "$JAR" \
  --data-urlencode "csrf=$CSRF" --data-urlencode "grant=30" --data-urlencode "return_to=/f/$FAMILY" \
  "$BASE/f/$FAMILY/time-requests/$REQ4")
check "a quick answer is one post" "$QUICK" "303"
GRANTED_QUICK=$("${PSQL[@]}" "select payload->>'minutes' from public.commands where device_id='$QUICK_DEVICE' and kind='bonus_time' order by issued_at desc limit 1;" | tr -d '[:space:]')
check "the answer granted what the button said" "$GRANTED_QUICK" "30"

# The overview denial is the other half of the same control: a refusal from the overview
# redirects home and records the denial without adding time.
OVERVIEW_ANSWER=$(curl -s -o /dev/null -w '%{http_code} %{redirect_url}' -b "$JAR" -c "$JAR" \
  --data-urlencode "csrf=$CSRF" --data-urlencode "decision=deny" --data-urlencode "minutes=15" \
  --data-urlencode "return_to=/f/$FAMILY" \
  "$BASE/f/$FAMILY/time-requests/$REQ3")
check "denying from the overview redirects" "${OVERVIEW_ANSWER%% *}" "303"
check "and comes back to the overview" "${OVERVIEW_ANSWER#* }" "$BASE/f/$FAMILY?notice=time-request-denied"
BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY?notice=time-request-denied")
grep -q "No time added" <<<"$BODY" && pass "the overview says no time was added" || bad "the overview is silent about the answer"
STATE=$("${PSQL[@]}" "select state from public.time_requests where id='$REQ3';")
check "the overview's denial is recorded" "$STATE" "denied"

BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$QUICK_DEVICE")
grep -q "Asks waiting for an answer" <<<"$BODY" && bad "answered request still listed" || pass "the answered request leaves the queue"
"${PSQL[@]}" "delete from public.time_requests where device_id='$DEVICE';" >/dev/null

# A badge that outlives the ask it counts is worse than no badge: it would send a parent
# to a page with nothing on it. Read from a page other than the one the answer landed on,
# so the frame — not that page's own query — has to be what forgot.
LEFT=$("${PSQL[@]}" "select count(*) from public.time_requests where family_id='$FAMILY' and state='pending';" | tr -d '[:space:]')
check "no ask is left in the family" "$LEFT" "0"
QUIET_NAV=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$QUICK_DEVICE" | sed -n '/<nav aria-label="Family navigation">/,/<\/nav>/p')
grep -q "pending)" <<<"$QUIET_NAV" && bad "the header still counts an answered ask" || pass "an answered ask leaves the header count"

# The fixture phone existed only for this control; remove it so later sections see the
# seeded family shape. The device delete cascades the granted request (the guard allows
# cascade deletes; a direct request delete is refused).
"${PSQL[@]}" "delete from public.devices where id='$QUICK_DEVICE';" >/dev/null

echo "== capture settings say whether they saved =="
# A capture toggle is its own POST with its own sentence: the old route answered a
# refused RPC with a 400 page, which lost the controls the parent was using.
CAP=$(curl -s -o /dev/null -w '%{http_code} %{redirect_url}' -b "$JAR" -c "$JAR" \
  --data-urlencode "csrf=$CSRF" --data-urlencode "action=retention" --data-urlencode "days=14" \
  "$BASE/f/$FAMILY/devices/$DEVICE/capture")
check "saving retention redirects" "${CAP%% *}" "303"
check "and names the confirmation" "${CAP#* }" "$BASE/f/$FAMILY/devices/$DEVICE?notice=capture-saved"
BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE?notice=capture-saved")
grep -q "Capture settings saved" <<<"$BODY" && pass "the phone's page confirms the setting" || bad "no capture confirmation"
DAYS=$("${PSQL[@]}" "select default_days from public.retention_settings where device_id='$DEVICE';" | tr -d ' ')
check "the retention window was stored" "$DAYS" "14"

# 365 days is outside the RPC's own 1..90 range, so this is the refusal path a real
# parent hits by typing: it must not be a dead end, and it must not have saved anything.
BAD_CAP=$(curl -s -o /dev/null -w '%{http_code} %{redirect_url}' -b "$JAR" -c "$JAR" \
  --data-urlencode "csrf=$CSRF" --data-urlencode "action=retention" --data-urlencode "days=365" \
  "$BASE/f/$FAMILY/devices/$DEVICE/capture")
check "a refused retention still redirects" "${BAD_CAP%% *}" "303"
check "with the failure flash" "${BAD_CAP#* }" "$BASE/f/$FAMILY/devices/$DEVICE?error=capture-failed"
BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE?error=capture-failed")
grep -q "That capture setting was not saved" <<<"$BODY" && pass "the refusal is explained in place" || bad "no capture failure sentence"
DAYS=$("${PSQL[@]}" "select default_days from public.retention_settings where device_id='$DEVICE';" | tr -d ' ')
check "the refused change stored nothing" "$DAYS" "14"
# Leave the seeded window behind for whatever runs next.
"${PSQL[@]}" "update public.retention_settings set default_days = 7 where device_id='$DEVICE';" >/dev/null

echo "== a capture block is published as policy state =="
BLOCK_PKG=com.instagram.android
# The policy the click starts from, and its digest: the block must be a real edit, and
# every assertion below compares the new revision against it rather than a constant. If
# the app were already blocked the click would be a no-op and this would fail for the
# wrong reason, so say that up front.
BLOCK_REV=$("${PSQL[@]}" "select current_revision from public.policies where device_id='$DEVICE';" | tr -d ' ')
BEFORE_BLOCKED=$("${PSQL[@]}" "select coalesce(body #> '{rules,capture,blocked_apps}', '[]'::jsonb) from public.policy_revisions where device_id='$DEVICE' and revision=$BLOCK_REV;" | tr -d ' ')
BLOCK_HASH=$("${PSQL[@]}" "select body_sha256 from public.policy_revisions where device_id='$DEVICE' and revision=$BLOCK_REV;" | tr -d ' ')
check "the app is not already blocked, so the click is a real edit" \
  "$(python3 -c 'import json,sys; print("t" if sys.argv[2] in json.loads(sys.argv[1]) else "f")' "$BEFORE_BLOCKED" "$BLOCK_PKG")" "f"
BLOCK=$(curl -s -o /dev/null -w '%{http_code} %{redirect_url}' -b "$JAR" -c "$JAR" \
  --data-urlencode "csrf=$CSRF" --data-urlencode "action=block" \
  --data-urlencode "package=$BLOCK_PKG" --data-urlencode "expected_revision=$BLOCK_REV" \
  "$BASE/f/$FAMILY/devices/$DEVICE/capture")
check "blocking an app redirects" "${BLOCK%% *}" "303"
BLOCK_URL="${BLOCK#* }"
if grep -Eq "notice=capture-reconciled&reconciled=1&revision=$((BLOCK_REV + 1))&applied=[0-9]+&added=[0-9]+&removed=[0-9]+" <<<"$BLOCK_URL"; then
  pass "blocking an app reconciles the projection and reports its counts"
else
  bad "blocking an app did not reconcile with counts ($BLOCK_URL)"
fi
BLOCK_NEW_REV=$((BLOCK_REV + 1))
# The policy, not just the projection: the click must have published a new signed
# revision whose rules.capture.blocked_apps contains the package. The old behaviour
# (writing app_capture_blocks directly) leaves this body untouched and fails here, before
# any row-shape check.
BLOCK_POLICY_HAS=$("${PSQL[@]}" "select coalesce((body #> '{rules,capture,blocked_apps}') @> to_jsonb(ARRAY['$BLOCK_PKG']), false) from public.policy_revisions where device_id='$DEVICE' and revision=$BLOCK_NEW_REV;" | tr -d ' ')
check "the new signed policy lists the blocked app" "$BLOCK_POLICY_HAS" "t"
check "the policy moved to the revision the click published" \
  "$("${PSQL[@]}" "select current_revision from public.policies where device_id='$DEVICE';" | tr -d ' ')" "$BLOCK_NEW_REV"
# The projection row is stamped with that revision's own id and body digest. This is the
# assertion a direct row write cannot pass: it carries no policy_revision/policy_sha256,
# or points at a revision that does not list the package, or keeps the old digest.
BLOCK_ROWS=$("${PSQL[@]}" "select count(*) from public.app_capture_blocks where device_id='$DEVICE' and package_name='$BLOCK_PKG';" | tr -d ' ')
check "there is exactly one projection row for the app" "$BLOCK_ROWS" "1"
BLOCK_PROOF=$("${PSQL[@]}" "select coalesce((
  b.policy_revision = $BLOCK_NEW_REV
  and b.policy_revision_id = (select id from public.policy_revisions where device_id='$DEVICE' and revision=$BLOCK_NEW_REV)
  and b.policy_sha256 = (select body_sha256 from public.policy_revisions where device_id='$DEVICE' and revision=$BLOCK_NEW_REV)
  and b.policy_sha256 <> '$BLOCK_HASH'
  and b.signature is not null
  and b.signed_payload_sha256 is not null
), false)
from public.app_capture_blocks b
where b.device_id='$DEVICE' and b.package_name='$BLOCK_PKG';" | tr -d ' ')
check "the projection row carries the newest signed revision and digest" "$BLOCK_PROOF" "t"
# The parent-facing policy read (the projection the device page renders) lists the package.
# rpc_my_capture_policy_v1 is the device's own read and resolves the device from the
# caller's auth.uid(), so a parent token gets FORBIDDEN rather than this device; the
# parent-facing rpc_capture_policy_v1 and the device page are asserted here instead.
BLOCKED_LIST=$(
  curl -s -X POST "$API/rest/v1/rpc/rpc_capture_policy_v1" \
    -H "apikey: $ANON" -H "Authorization: Bearer $ACCESS" -H 'content-type: application/json' \
    -d "{\"p_device\":\"$DEVICE\"}" \
  | python3 -c 'import json,sys; print("\n".join(json.load(sys.stdin).get("blocked", [])))'
)
grep -qxF "$BLOCK_PKG" <<<"$BLOCKED_LIST" && pass "the capture policy lists the blocked app" || bad "the capture policy does not list $BLOCK_PKG"
BODY=$(curl -s -b "$JAR" "$BLOCK_URL")
grep -q "Reconciled from signed policy revision $BLOCK_NEW_REV" <<<"$BODY" && pass "the page shows the reconcile counts" || bad "reconcile counts missing"
grep -q "from policy rev $BLOCK_NEW_REV" <<<"$BODY" && pass "the block names the policy revision and digest it came from" || bad "block provenance label missing"
grep -q "<td data-label=\"App\">$BLOCK_PKG" <<<"$BODY" && pass "the device page lists the blocked package" || bad "the device page does not list $BLOCK_PKG as blocked"
UNBLOCK_REV=$("${PSQL[@]}" "select current_revision from public.policies where device_id='$DEVICE';" | tr -d ' ')
UNBLOCK=$(curl -s -o /dev/null -w '%{http_code} %{redirect_url}' -b "$JAR" -c "$JAR" \
  --data-urlencode "csrf=$CSRF" --data-urlencode "action=unblock" \
  --data-urlencode "package=$BLOCK_PKG" --data-urlencode "expected_revision=$UNBLOCK_REV" \
  "$BASE/f/$FAMILY/devices/$DEVICE/capture")
check "unblocking an app also publishes" "${UNBLOCK%% *}" "303"
UNBLOCK_URL="${UNBLOCK#* }"
if grep -Eq "notice=capture-reconciled&reconciled=1&revision=$((UNBLOCK_REV + 1))&applied=[0-9]+&added=0&removed=1" <<<"$UNBLOCK_URL"; then
  pass "unblocking reconciles the projection with the removal counted"
else
  bad "unblocking did not reconcile with the removal counted ($UNBLOCK_URL)"
fi
UNBLOCK_NEW_REV=$((UNBLOCK_REV + 1))
# The unblock published a new revision that no longer lists the package, and the
# projection row is gone: the policy no longer blocks it, so rpc_apply removes the row
# instead of leaving it stamped on a revision that no longer blocks it.
UNBLOCK_POLICY_CLEAN=$("${PSQL[@]}" "select coalesce((body #> '{rules,capture,blocked_apps}') @> to_jsonb(ARRAY['$BLOCK_PKG']), false) from public.policy_revisions where device_id='$DEVICE' and revision=$UNBLOCK_NEW_REV;" | tr -d ' ')
check "the new signed policy no longer lists the app" "$UNBLOCK_POLICY_CLEAN" "f"
check "the policy moved to the revision the unblock published" \
  "$("${PSQL[@]}" "select current_revision from public.policies where device_id='$DEVICE';" | tr -d ' ')" "$UNBLOCK_NEW_REV"
check "the projection row for the app is removed" \
  "$("${PSQL[@]}" "select count(*) from public.app_capture_blocks where device_id='$DEVICE' and package_name='$BLOCK_PKG';" | tr -d ' ')" "0"
# Cleanup: the blocked list is exactly what it was before the click, so the run leaves
# the device in its original capture state. (The next run also republishes a policy with
# an empty capture block before it gets here, so a rerun starts from the same place.)
AFTER_BLOCKED=$("${PSQL[@]}" "select coalesce(body #> '{rules,capture,blocked_apps}', '[]'::jsonb) from public.policy_revisions where device_id='$DEVICE' and revision=$UNBLOCK_NEW_REV;" | tr -d ' ')
check "the policy's blocked list is back to its pre-click contents" "$AFTER_BLOCKED" "$BEFORE_BLOCKED"
UNBLOCKED_LIST=$(
  curl -s -X POST "$API/rest/v1/rpc/rpc_capture_policy_v1" \
    -H "apikey: $ANON" -H "Authorization: Bearer $ACCESS" -H 'content-type: application/json' \
    -d "{\"p_device\":\"$DEVICE\"}" \
  | python3 -c 'import json,sys; print("\n".join(json.load(sys.stdin).get("blocked", [])))'
)
grep -qxF "$BLOCK_PKG" <<<"$UNBLOCKED_LIST" && bad "the capture policy still lists $BLOCK_PKG" || pass "the capture policy no longer lists the app"
UNBLOCK_PAGE=$(curl -s -b "$JAR" "$UNBLOCK_URL")
grep -q "<td data-label=\"App\">$BLOCK_PKG" <<<"$UNBLOCK_PAGE" && bad "the device page still lists the app as blocked" || pass "the device page no longer lists the app as blocked"

echo "== the diary groups a conversation =="
"${PSQL[@]}" "delete from public.device_events where device_id='$DEVICE' and event_type='NOTIFICATION_POSTED';" >/dev/null
"${PSQL[@]}" "insert into public.device_events (family_id, device_id, event_id, event_type, observed_at, recorded_at, consent_category, payload, retention_expires_at) values
 ('$FAMILY','$DEVICE',gen_random_uuid(),'NOTIFICATION_POSTED', now() - interval '30 minutes', now(), 'notification_text', '{\"package\":\"com.example.chat\",\"notification_key\":\"e2e-k1\",\"group_key\":\"chat\",\"category\":\"msg\",\"title\":\"Parent\",\"text\":\"first\"}', now() + interval '72 hours'),
 ('$FAMILY','$DEVICE',gen_random_uuid(),'NOTIFICATION_POSTED', now() - interval '20 minutes', now(), 'notification_text', '{\"package\":\"com.example.chat\",\"notification_key\":\"e2e-k1\",\"group_key\":\"chat\",\"category\":\"msg\",\"title\":\"Parent\",\"text\":\"second\"}', now() + interval '72 hours'),
 ('$FAMILY','$DEVICE',gen_random_uuid(),'NOTIFICATION_POSTED', now() - interval '10 minutes', now(), 'notification_text', '{\"package\":\"com.example.chat\",\"notification_key\":\"e2e-k1\",\"group_key\":\"chat\",\"category\":\"msg\",\"title\":\"Parent\",\"text\":\"third\"}', now() + interval '72 hours'),
 ('$FAMILY','$DEVICE',gen_random_uuid(),'NOTIFICATION_POSTED', now() - interval '5 minutes', now(), 'notifications', '{\"package\":\"com.example.mail\",\"notification_key\":\"e2e-k2\",\"category\":\"email\"}', now() + interval '72 hours');" >/dev/null
BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/diary")
grep -q "third" <<<"$BODY" && pass "the diary shows the newest content" || bad "newest content missing"
grep -q "3 updates" <<<"$BODY" && pass "the update count is shown" || bad "update count missing"
grep -q "first" <<<"$BODY" && bad "an older update leaked into the digest" || pass "older updates are collapsed away"
grep -q "No text recorded" <<<"$BODY" && pass "an event without consent says so plainly" || bad "missing consent note"
"${PSQL[@]}" "delete from public.device_events where device_id='$DEVICE' and event_type='NOTIFICATION_POSTED';" >/dev/null

echo "== device identity and last location are shown =="
"${PSQL[@]}" "update public.devices set info = '{\"manufacturer\":\"Google\",\"model\":\"Pixel 7a\",\"release\":\"13\",\"sdk_int\":\"33\",\"locale\":\"en-US\",\"timezone\":\"America/Los_Angeles\",\"screen_width_px\":\"1080\",\"density_dpi\":\"420\",\"abi\":\"arm64-v8a\",\"app_version\":\"0.1.0\"}'::jsonb where id='$DEVICE';" >/dev/null
"${PSQL[@]}" "delete from public.device_events where device_id='$DEVICE' and event_type='LOCATION_SAMPLE';" >/dev/null
"${PSQL[@]}" "insert into public.device_events (family_id, device_id, event_id, event_type, observed_at, recorded_at, consent_category, payload, retention_expires_at) values ('$FAMILY','$DEVICE',gen_random_uuid(),'LOCATION_SAMPLE', now() - interval '3 minutes', now(), 'location', '{\"latitude\":39.53,\"longitude\":-119.81,\"accuracy_m\":12,\"provider\":\"gps\",\"precision\":\"coarse\",\"is_mocked\":false}', now() + interval '72 hours');" >/dev/null
BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE")
grep -q "Pixel 7a" <<<"$BODY" && pass "the device reports what it is" || bad "device identity missing"
grep -q "America/Los_Angeles" <<<"$BODY" && pass "locale and time zone are shown" || bad "time zone missing"
grep -q "Last location" <<<"$BODY" && pass "the last position is shown" || bad "location missing"
grep -q "approximate (~1 km)" <<<"$BODY" && pass "the precision is stated, not implied" || bad "precision not stated"
grep -q "39.53, -119.81" <<<"$BODY" && pass "coarse coordinates are displayed as stored" || bad "coordinates missing"

echo "== the diary exposes every captured field =="
"${PSQL[@]}" "delete from public.device_events where device_id='$DEVICE' and event_type='NOTIFICATION_POSTED';" >/dev/null
"${PSQL[@]}" "insert into public.device_events (family_id, device_id, event_id, event_type, observed_at, recorded_at, consent_category, payload, retention_expires_at) values ('$FAMILY','$DEVICE',gen_random_uuid(),'NOTIFICATION_POSTED', now() - interval '2 minutes', now(), 'notification_text', '{\"package\":\"com.example.chat\",\"notification_key\":\"e2e-meta\",\"group_key\":\"chat\",\"category\":\"msg\",\"channel_id\":\"messages\",\"priority\":\"2\",\"visibility\":\"1\",\"actions\":\"1\",\"title\":\"Parent\",\"text\":\"dinner at 7\",\"content_hash\":\"abc123\"}', now() + interval '72 hours');" >/dev/null
BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/diary")
grep -q "All captured fields" <<<"$BODY" && pass "the diary exposes the full metadata" || bad "metadata not exposed"
grep -q "channel_id" <<<"$BODY" && pass "channel is listed" || bad "channel missing"
grep -q "content_hash" <<<"$BODY" && pass "the dedupe hash is visible" || bad "hash missing"
"${PSQL[@]}" "delete from public.device_events where device_id='$DEVICE' and event_type in ('NOTIFICATION_POSTED','LOCATION_SAMPLE');" >/dev/null

echo "== search finds what the diary recorded =="
"${PSQL[@]}" "delete from public.device_events where device_id='$DEVICE' and event_type in ('NOTIFICATION_POSTED','APP_FOREGROUND_STARTED');" >/dev/null
"${PSQL[@]}" "insert into public.device_events (family_id, device_id, event_id, event_type, observed_at, recorded_at, consent_category, payload, retention_expires_at) values ('$FAMILY','$DEVICE',gen_random_uuid(),'NOTIFICATION_POSTED', now() - interval '2 hours', now(), 'notification_text', '{\"package\":\"com.example.chat\",\"package_name\":\"com.example.chat\",\"label\":\"Chat\",\"title\":\"Parent\",\"text\":\"homework is due tomorrow\"}', now() + interval '72 hours');" >/dev/null
"${PSQL[@]}" "insert into public.device_events (family_id, device_id, event_id, event_type, observed_at, recorded_at, consent_category, payload, retention_expires_at) values ('$FAMILY','$DEVICE',gen_random_uuid(),'APP_FOREGROUND_STARTED', now() - interval '1 hour', now(), 'usage', '{\"package_name\":\"com.example.chat\",\"label\":\"Chat\"}', now() + interval '72 hours');" >/dev/null

BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/diary")
grep -q "What happened" <<<"$BODY" && pass "the diary shows a timeline" || bad "timeline missing"
grep -q ">opened<" <<<"$BODY" && pass "an app open appears in the timeline" || bad "app open missing from timeline"
# The week above the list, drawn from the stats RPC's own per-day counts rather than from
# the hundred-row activity feed: the feed cannot see a quiet day the feed did not reach.
grep -q '<h2>This week</h2>' <<<"$BODY" && pass "the diary opens with the week's shape" || bad "week strip missing"
grep -q 'class="chart-svg chart-strip"' <<<"$BODY" && pass "the week is a chart, not a paragraph" || bad "strip svg missing"
grep -q 'How much was recorded, last 7 days' <<<"$BODY" && pass "the strip's table is captioned" || bad "strip table missing"

BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/diary?q=homework")
grep -q "<mark>homework</mark>" <<<"$BODY" && pass "search highlights the hit" || bad "search highlight missing"
grep -q "1 match" <<<"$BODY" && pass "search reports how many matched" || bad "match count missing"

BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/diary?q=homew")
grep -q "<mark>homework</mark>" <<<"$BODY" && pass "a prefix finds the word" || bad "prefix search failed"

BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/diary?q=type%3Anotification")
grep -q "1 match" <<<"$BODY" && pass "type: narrows to notifications" || bad "type filter failed"

# in: resolves against the device's inventory, so the test needs the app to be in it.
# The inventory guard (20261221010000) accepts a row only when it carries a batch
# proof's signature material, so this fixture writes exactly what a signed phone report
# would: one proof, one row bound to it, the row's digest in the signed payload.
INV_APPS='[{"package":"com.example.chat","label":"Chat","version_name":"1.0","is_system":false,"quarantined":false}]'
INV_PROOF=$("${PSQL[@]}" "select public.pd_record_device_batch_proof('$FAMILY','$DEVICE','$INV_APPS'::jsonb,
  jsonb_build_object(
    'proof_signature', repeat('s',64),
    'device_key_fingerprint', (select key_fingerprint from public.devices where id='$DEVICE'),
    'signed_payload_sha256', public.canonical_device_app_batch_sha256('$DEVICE','$INV_APPS'::jsonb),
    'signed_row_count', 1));" | tr -d ' ')
"${PSQL[@]}" "insert into public.device_apps
  (device_id, package_name, label, version_name, is_system, sync_proof_id,
   signature, signature_scheme, signature_key_fingerprint, signed_payload_sha256)
  values ('$DEVICE','com.example.chat','Chat','1.0',false,'$INV_PROOF',
          repeat('s',64), 'Ed25519',
          (select key_fingerprint from public.devices where id='$DEVICE'),
          encode(extensions.digest(public.canonical_device_app_row('$DEVICE','com.example.chat','Chat','1.0',false,false),'sha256'),'hex'))
  on conflict (device_id, package_name) do update
    set removed_at = null, label = excluded.label, sync_proof_id = excluded.sync_proof_id,
        signature = excluded.signature, signature_scheme = excluded.signature_scheme,
        signature_key_fingerprint = excluded.signature_key_fingerprint,
        signed_payload_sha256 = excluded.signed_payload_sha256;" >/dev/null
BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/diary?q=in%3Achat")
# A filter on its own carries no search terms, so there is nothing to highlight;
# what matters is that it resolved the label and narrowed the result set.
grep -q "2 matches" <<<"$BODY" && pass "in: resolves an app label to its package" || bad "in: filter failed"
grep -q "· in Chat" <<<"$BODY" && pass "the search says the app's name, not its package" || bad "resolved label not shown"

BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/diary?q=homework+notfoundword")
grep -q "No matches" <<<"$BODY" && pass "two words are both required" || bad "AND semantics wrong"
# A zero result is a dead end unless it offers the next question; both offers are
# plain links, because this page has no script.
grep -q 'q=homework">Search for' <<<"$BODY" && pass "a search with no matches offers each word alone" || bad "single-word recovery missing"
grep -q "Show every diary entry" <<<"$BODY" && pass "a search with no matches offers the whole diary" || bad "clear-search recovery missing"
"${PSQL[@]}" "update public.device_apps set removed_at = now() where device_id='$DEVICE' and package_name='com.example.chat';" >/dev/null

"${PSQL[@]}" "delete from public.device_events where device_id='$DEVICE' and event_type in ('NOTIFICATION_POSTED','APP_FOREGROUND_STARTED');" >/dev/null

echo "== statistics and export =="
"${PSQL[@]}" "insert into public.device_events (family_id, device_id, event_id, event_type, observed_at, recorded_at, consent_category, payload, retention_expires_at) values ('$FAMILY','$DEVICE',gen_random_uuid(),'NOTIFICATION_POSTED', now() - interval '1 hour', now(), 'notification_text', '{\"package_name\":\"com.example.chat\",\"label\":\"Chat\",\"title\":\"Parent\",\"text\":\"export me\"}', now() + interval '72 hours');" >/dev/null

BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/stats")
grep -q "Capture health" <<<"$BODY" && pass "the stats page renders health" || bad "stats health missing"
grep -q "By day" <<<"$BODY" && pass "the stats page breaks the week into days" || bad "daily table missing"
grep -q "Take a copy" <<<"$BODY" && pass "the stats page offers an export" || bad "export links missing"

# The three charts, live: an SVG a screen reader can name, the numbers again as a table,
# a day the phone did not report drawn as a gap, and the second series of the two-series
# chart separated by hatching rather than by hue alone (WCAG 1.4.1).
grep -q 'role="img"' <<<"$BODY" && pass "the stats page draws the charts as images" || bad "no accessible chart rendered"
grep -q 'aria-labelledby="screen-time-title screen-time-desc"' <<<"$BODY" \
  && pass "the screen-time chart is named by its title and description" || bad "chart has no accessible name"
grep -q '<caption>Screen time, last 7 days</caption>' <<<"$BODY" \
  && pass "the chart's numbers are a table with a caption" || bad "screen-time table missing"
# The seeded phone reported usage on two of the seven days, so the other five must say so
# instead of drawing a zero.
grep -q 'No report' <<<"$BODY" && pass "a day the phone did not report is not drawn as zero" || bad "no-report day missing"
grep -q 'fill="url(#rhythm-hatch)"' <<<"$BODY" \
  && pass "the two-series chart hatches its second series" || bad "hatch pattern missing"
grep -q '<th scope="col">App opens</th>' <<<"$BODY" \
  && pass "the by-day table states the numbers the chart is made of" || bad "by-day columns missing"

# The allowance. The policy published earlier in this run set com.android.chrome to 45
# minutes a day, and the seeded phone reported 90 minutes today, so the rule is drawn and
# the part above it is hatched. The note says what the line means, because a hatched bar
# with no sentence is an accusation a parent cannot check.
grep -q 'class="chart-budget"' <<<"$BODY" \
  && pass "the daily allowance is a dashed rule on the screen-time chart" || bad "allowance rule missing"
grep -q 'fill="url(#screen-time-hatch)"' <<<"$BODY" \
  && pass "the part of a bar above the allowance is hatched" || bad "over-allowance hatch missing"
grep -q 'The dashed line is the allowance your app limits add up to' <<<"$BODY" \
  && pass "the allowance says what it is, in words" || bad "allowance note missing"
grep -q 'Allowed, this window' <<<"$BODY" \
  && pass "the app table states each app's allowance for the window" || bad "app allowance column missing"

# The numbers are a disclosure that starts open: a screen reader must reach the table, and
# so must a reader who prints the page.
[ "$(grep -c 'class="chart-table" open' <<<"$BODY")" -ge 2 ] \
  && pass "each drawing carries its numbers as an open disclosure" || bad "chart table not open"

# The bar a parent reads a figure off is full strength, and the charts are painted from the
# theme's own tokens rather than an inline style the CSP would drop.
CSS_BODY=$(curl -s "$BASE/assets/portal.css")
grep -q '\.meter {.*opacity: 1' <<<"$CSS_BODY" && pass "the meter bar is drawn at full strength" || bad "meter still faded"
grep -q '\.chart-bar { fill: var(--accent)' <<<"$CSS_BODY" && pass "the chart bars take their colour from the theme" || bad "chart CSS missing"

# The export must be verifiable: the served bytes and the advertised hash agree.
curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/export?format=json" -o /tmp/pd-export.json -D /tmp/pd-export.headers
HEADER_SHA=$(grep -i "^x-manifest-sha256:" /tmp/pd-export.headers | tr -d '\r' | awk '{print $2}')
FILE_SHA=$(sha256sum /tmp/pd-export.json | awk '{print $1}')
[ -n "$HEADER_SHA" ] && [ "$HEADER_SHA" = "$FILE_SHA" ] && pass "the export hash matches the file" || bad "export hash mismatch (${HEADER_SHA:0:12} vs ${FILE_SHA:0:12})"
grep -q "export me" /tmp/pd-export.json && pass "the export contains the event" || bad "event missing from export"
# JSON is text, not a spreadsheet: RFC 8259 says an implementation must not put a
# byte-order mark on it, and a parser that is handed one is entitled to refuse.
[ "$(head -c 3 /tmp/pd-export.json | od -An -tx1 | tr -d ' \n')" != "efbbbf" ] && pass "the JSON export carries no mark" || bad "json export begins with a byte-order mark"

curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/export?format=csv" -o /tmp/pd-export.csv -D /tmp/pd-export-csv.headers
CSV_SHA=$(grep -i "^x-manifest-sha256:" /tmp/pd-export-csv.headers | tr -d '\r' | awk '{print $2}')
CSV_FILE_SHA=$(sha256sum /tmp/pd-export.csv | awk '{print $1}')
[ "$CSV_SHA" = "$CSV_FILE_SHA" ] && pass "the CSV hash matches its file" || bad "csv hash mismatch"
head -1 /tmp/pd-export.csv | grep -q "event_id,event_type" && pass "the CSV has a header row" || bad "csv header missing"
# Excel reads a CSV in the machine's legacy encoding unless a UTF-8 mark tells it
# otherwise, so the file begins with EF BB BF — inside the bytes the manifest hashes,
# which is why the hash above still agrees.
[ "$(head -c 3 /tmp/pd-export.csv | od -An -tx1 | tr -d ' \n')" = "efbbbf" ] && pass "the CSV opens in Excel as UTF-8" || bad "csv has no UTF-8 byte-order mark"
# The name is a header value and the nickname is whatever the child typed, so the served
# name must be plain ASCII with no path, quote or control character left in it.
CSV_NAME=$(grep -i "^content-disposition:" /tmp/pd-export-csv.headers | tr -d '\r' | sed -E 's/.*filename="([^"]*)".*/\1/')
grep -qE '^phone-diary-[A-Za-z0-9][A-Za-z0-9_-]*-[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{6}\.csv$' <<<"$CSV_NAME" && pass "the CSV filename is a safe name" || bad "csv filename is not safe (${CSV_NAME:-none})"

curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/export?format=json&manifest=1" | grep -q '"sha256"' && pass "the manifest can be fetched on its own" || bad "manifest endpoint missing"

# Cross-family access to the stats and export must fail closed.
# A family this parent is not a member of. Using an id that does not exist keeps
# the check honest: the route must refuse before it reveals whether it exists.
FAM_OTHER=99999999-9999-9999-9999-999999999999
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" "$BASE/f/$FAM_OTHER/devices/$DEVICE/stats")
[ "$CODE" = "404" ] || [ "$CODE" = "403" ] && pass "another family cannot read these stats" || bad "cross-family stats returned $CODE"

"${PSQL[@]}" "delete from public.device_events where device_id='$DEVICE' and event_type='NOTIFICATION_POSTED';" >/dev/null

echo "== demo and theme =="
# The demo must work with no session at all, and must contain no form that writes.
DEMO_BODY=$(curl -s "$BASE/demo")
grep -q "invented data" <<<"$DEMO_BODY" && pass "the demo renders without a session" || bad "demo did not render"
grep -q 'method="post"' <<<"$DEMO_BODY" && bad "the demo contains a writing form" || pass "the demo has no forms that write"
grep -q "Take a copy" <<<"$DEMO_BODY" && pass "the demo shows what a parent would get" || bad "demo stats missing"
grep -q '<meta name="robots" content="noindex">' <<<"$DEMO_BODY" \
  && pass "the invented page stays out of search results" || bad "the demo is indexable"
grep -qi "illustrative" <<<"$DEMO_BODY" && pass "the banner says the data is illustrative" || bad "the demo does not label its data"

# Every control on the demo has to go somewhere. The page is composed from the real device
# and stats pages, so it inherited their subnav — Home, Device status, Limits, Stats,
# Advanced collection, Diary — pointed at /f/demo-family/..., and every one of those is
# behind the session guard: a visitor who has installed nothing clicked "Diary" and was
# asked to sign in. This walks the links the page actually serves rather than a list of the
# ones anyone remembered to change.
grep -q 'href="/f/' <<<"$DEMO_BODY" && bad "the demo still links into the guarded family routes" || pass "no demo link leaves the invented family"
DEMO_ACTIONS=$(grep -o 'action="[^"]*"' <<<"$DEMO_BODY" || true)
[ "$DEMO_ACTIONS" = 'action="/language"' ] && pass "the demo carries only the locale form action" || {
  [ -z "$DEMO_ACTIONS" ] && pass "the demo carries no form action" || bad "the demo carries an unexpected form action: $DEMO_ACTIONS"
}

DEMO_LINKS=$(grep -o 'href="[^"]*"' <<<"$DEMO_BODY" | sed 's/^href="//;s/"$//' | sort -u)
DEMO_LINK_FAIL=0
DEMO_LINK_COUNT=0
while IFS= read -r link; do
  [ -n "$link" ] || continue
  DEMO_LINK_COUNT=$((DEMO_LINK_COUNT + 1))
  case "$link" in
    "#"*)
      # An anchor is a link too, and a fragment with no id is a link to nowhere.
      grep -q "id=\"${link#\#}\"" <<<"$DEMO_BODY" \
        || { bad "demo anchor $link has no target on the page"; DEMO_LINK_FAIL=1; }
      ;;
    http* | mailto:*)
      ;;
    *)
      # -L and a Referer: the theme links redirect back to the page that asked, so
      # following them lands on the demo itself rather than on a bare "/".
      code=$(curl -s -o /dev/null -w '%{http_code}' -L -H "Referer: $BASE/demo" "$BASE$link")
      [ "$code" = "200" ] || { bad "demo link $link answered $code"; DEMO_LINK_FAIL=1; }
      ;;
  esac
done <<<"$DEMO_LINKS"
[ "$DEMO_LINK_FAIL" = "0" ] && pass "all $DEMO_LINK_COUNT demo links resolve (200, or an anchor that exists)"

THEME_LOC=$(curl -s -o /dev/null -w '%{http_code} %{redirect_url}' "$BASE/theme?set=oled&back=/demo")
[ "${THEME_LOC%% *}" = "303" ] && pass "theme switching redirects back" || bad "theme switch returned ${THEME_LOC%% *}"
curl -s -b "pd_theme=oled" "$BASE/demo" | grep -q 'class="theme-oled"' && pass "the chosen theme is painted" || bad "theme class missing"
# W02-19's two high-contrast modes are themes like the other three: the route stores the
# cookie and the document carries the class the stylesheet paints.
HC_LOC=$(curl -s -o /dev/null -w '%{http_code}' "$BASE/theme?set=hc-dark&back=/demo")
[ "$HC_LOC" = "303" ] && pass "the high-contrast theme is accepted" || bad "hc-dark switch returned $HC_LOC"
curl -s -b "pd_theme=hc-light" "$BASE/demo" | grep -q 'class="theme-hc-light"' && pass "the high-contrast theme is painted" || bad "hc-light class missing"
curl -s "$BASE/demo" | grep -q 'href="/preferences' && pass "the header links to preferences" || bad "no preferences link in header"
curl -s "$BASE/preferences" | grep -q 'href="/theme?set=hc-dark' && pass "the preferences page offers the high-contrast modes" || bad "no high-contrast theme option"

# An open redirect here would be handed to a parent in an email, so it must refuse.
EVIL=$(curl -s -o /dev/null -D - "$BASE/theme?set=dark&back=//evil.example" | grep -i "^location:" | tr -d '\r' | awk '{print $2}')
[ "$EVIL" = "/" ] && pass "the theme redirect refuses an off-site target" || bad "open redirect to $EVIL"

# T27: the header links carry no back, so the return address is Referer — validated. A
# switch that worked only from `/` would have looked fine to the two checks above.
REF_LOC=$(curl -s -o /dev/null -D - -H "Referer: $BASE/f/$FAMILY/reports" "$BASE/theme?set=dark" | grep -i "^location:" | tr -d '\r' | awk '{print $2}')
check "a same-origin referer returns to that page" "$REF_LOC" "/f/$FAMILY/reports"
EVIL_REF=$(curl -s -o /dev/null -D - -H "Referer: https://evil.example/f/$FAMILY" "$BASE/theme?set=dark" | grep -i "^location:" | tr -d '\r' | awk '{print $2}')
check "a cross-origin referer is refused" "$EVIL_REF" "/"

echo "== reports =="
BODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/reports")
grep -q "Usage reports" <<<"$BODY" && pass "reports page renders" || bad "reports page missing"
grep -q "Freya phone" <<<"$BODY" && pass "report row present" || bad "report row missing"

echo "== daily summaries and explained alerts =="
# A summarized day the page can show, placed thirty days back: inside the 90-day window
# and outside every other assertion's week, so nothing else in this gate moves.
SUM_DATE=$("${PSQL[@]}" "select (current_date - 30)::text;" | tr -d ' ')
"${PSQL[@]}" "insert into public.daily_summaries (family_id, device_id, local_date, timezone,
    total_foreground_seconds, top_apps, completeness, aggregation_version, bucket_rows)
  values ('$FAMILY','$DEVICE','$SUM_DATE','UTC',5400,
    '[{\"package\":\"com.android.chrome\",\"seconds\":5400}]'::jsonb,'complete',1,1)
  on conflict (device_id, local_date, aggregation_version) do update
    set total_foreground_seconds = 5400, completeness = 'complete', bucket_rows = 1;" >/dev/null
SUM_ID=$("${PSQL[@]}" "select id::text from public.daily_summaries
  where device_id='$DEVICE' and local_date='$SUM_DATE' and aggregation_version=1;" | tr -d ' ')
"${PSQL[@]}" "insert into public.alerts (family_id, device_id, kind, severity, dedupe_key, evidence, evidence_refs)
  values ('$FAMILY','$DEVICE','GUARD_DISABLED_BURST','warning','e2e-61:$DEVICE',
    jsonb_build_object('event_count',3,'threshold',3,'window_hours',24,'last_at',now()),
    jsonb_build_array(jsonb_build_object('type','daily_summary','id','$SUM_ID','local_date','$SUM_DATE')))
  on conflict do nothing;" >/dev/null

REPORT=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/reports?days=90")
grep -q "Day by day" <<<"$REPORT" && pass "the day-by-day summaries render" || bad "no summary section"
grep -q "id=\"summary-$DEVICE-$SUM_DATE\"" <<<"$REPORT" \
  && pass "each day is an anchor an alert can point at" || bad "no anchor for the summarized day"
grep -q "1h 30m" <<<"$REPORT" && pass "and carries the figure the summary holds" || bad "summary figure missing"
grep -q "The time-limit switch was turned off more than once" <<<"$REPORT" \
  && pass "the alert is explained in words" || bad "alert sentence missing"
grep -q "#summary-$DEVICE-$SUM_DATE" <<<"$REPORT" \
  && pass "the alert links to the row it was computed from" || bad "no evidence link"
ACK_CSRF=$(sed -n 's/.*name="csrf" value="\([^"]*\)".*/\1/p' <<<"$REPORT" | head -1)
ALERT_ID=$("${PSQL[@]}" "select id::text from public.alerts where dedupe_key='e2e-61:$DEVICE';" | tr -d ' ')
ACK_LOC=$(curl -s -o /dev/null -D - -b "$JAR" -c "$JAR" -d "csrf=$ACK_CSRF" \
  "$BASE/f/$FAMILY/alerts/$ALERT_ID/ack" | tr -d '\r' | grep -i '^location:' | awk '{print $2}')
check "acknowledging an alert returns to the queue" "$ACK_LOC" "/f/$FAMILY/reports?notice=alert-acknowledged"
AFTER=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/reports?days=90&notice=alert-acknowledged")
grep -q "Alert acknowledged" <<<"$AFTER" && pass "the confirmation says what acknowledging did" || bad "no acknowledgement sentence"
grep -q "/alerts/$ALERT_ID/ack" <<<"$AFTER" && bad "an answered alert still offers the button" \
  || pass "an answered alert offers no second acknowledgement"
check "the alert is acknowledged in the database" \
  "$("${PSQL[@]}" "select state from public.alerts where id='$ALERT_ID';" | tr -d ' ')" "acknowledged"
# The rows this section made are removed: the seeded family is shared by every later
# assertion, and by the next run of this gate.
"${PSQL[@]}" "delete from public.alerts where dedupe_key='e2e-61:$DEVICE';
  delete from public.daily_summaries where device_id='$DEVICE' and local_date='$SUM_DATE' and aggregation_version=1;" >/dev/null

echo "== limits and advanced are separate pages, and neither clobbers the other =="
# The search box only exists once the phone has reported apps; give the harness one,
# rather than asserting a control that cannot appear on an empty inventory. Written
# with the signature material the inventory guard requires, like the in: fixture.
LIMITS_APPS='[{"package":"com.instagram.android","label":"Instagram","version_name":"1.0","is_system":false,"quarantined":false}]'
LIMITS_PROOF=$("${PSQL[@]}" "select public.pd_record_device_batch_proof('$FAMILY','$DEVICE','$LIMITS_APPS'::jsonb,
  jsonb_build_object(
    'proof_signature', repeat('t',64),
    'device_key_fingerprint', (select key_fingerprint from public.devices where id='$DEVICE'),
    'signed_payload_sha256', public.canonical_device_app_batch_sha256('$DEVICE','$LIMITS_APPS'::jsonb),
    'signed_row_count', 1));" | tr -d ' ')
"${PSQL[@]}" "insert into public.device_apps
  (device_id, package_name, label, version_name, is_system, sync_proof_id,
   signature, signature_scheme, signature_key_fingerprint, signed_payload_sha256)
  values ('$DEVICE','com.instagram.android','Instagram','1.0',false,'$LIMITS_PROOF',
          repeat('t',64), 'Ed25519',
          (select key_fingerprint from public.devices where id='$DEVICE'),
          encode(extensions.digest(public.canonical_device_app_row('$DEVICE','com.instagram.android','Instagram','1.0',false,false),'sha256'),'hex'))
  on conflict (device_id, package_name) do update
    set removed_at = null, sync_proof_id = excluded.sync_proof_id,
        signature = excluded.signature, signature_scheme = excluded.signature_scheme,
        signature_key_fingerprint = excluded.signature_key_fingerprint,
        signed_payload_sha256 = excluded.signed_payload_sha256;" >/dev/null
LIMITS=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/policy")
grep -q "Find an app" <<<"$LIMITS" && pass "the limits page offers an app search" || bad "no app search"
grep -q "How often the phone reports" <<<"$LIMITS" && bad "interval tuning is still on the limits page" || pass "interval tuning is off the limits page"
grep -q 'name="app_package"' <<<"$LIMITS" && bad "manual package rows are still on the limits page" || pass "manual package rows are gone from the limits page"
# The parent opening this page to check "did my limit save?" should see the answer before
# the list; the list is a named group, and each row points at the sentence that explains a
# minute. The count is only rendered when a limit exists, so ask the database which case
# this run is in rather than assuming one.
LEGEND_AT=$(grep -bo '<legend>Daily limits</legend>' <<<"$LIMITS" | head -1 | cut -d: -f1)
COUNT_AT=$(grep -bo 'id="limits-count"' <<<"$LIMITS" | head -1 | cut -d: -f1)
HINT_AT=$(grep -bo 'id="daily-limits-hint"' <<<"$LIMITS" | head -1 | cut -d: -f1)
if [ -z "$LEGEND_AT" ] || [ -z "$HINT_AT" ]; then
  bad "the daily limits are not a named group with a hint (legend=$LEGEND_AT hint=$HINT_AT)"
else
  pass "the daily limits are a labelled fieldset"
fi
grep -q 'aria-describedby="daily-limits-hint"' <<<"$LIMITS" \
  && pass "a row points at the sentence that explains a minute" || bad "no row points at the hint"
LIMITED_APPS=$("${PSQL[@]}" "select coalesce(jsonb_array_length((select body from public.policy_revisions where device_id='$DEVICE' order by revision desc limit 1)->'rules'->'apps'), 0);" | tr -d ' ')
if [ "${LIMITED_APPS:-0}" -gt 0 ]; then
  if [ -n "$COUNT_AT" ] && [ "$COUNT_AT" -lt "$LEGEND_AT" ]; then
    pass "the count of limits comes before the list it counts"
  else
    bad "the limits count is missing or buried (count=$COUNT_AT legend=$LEGEND_AT)"
  fi
else
  [ -z "$COUNT_AT" ] && pass "no limits yet, so no count - one sentence, not two" || bad "an empty policy still claims a count"
fi

ADV=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/policy/advanced")
grep -q "How often the phone reports" <<<"$ADV" && pass "the advanced page holds the intervals" || bad "advanced page missing intervals"
grep -q "What this policy requires collected" <<<"$ADV" && pass "and the collection requirements" || bad "advanced page missing collection"
# Bedtime is its own group, its two fields are time inputs, and the hint says the thing a
# parent second-guesses: that a bedtime may start after it ends because it crosses midnight.
grep -q '<legend>Bedtime</legend>' <<<"$ADV" && pass "the bedtime is its own group" || bad "the bedtime is not grouped"
grep -q 'id="bedtime-hint"' <<<"$ADV" && pass "and it explains the overnight case" || bad "no bedtime hint"
grep -q 'name="device_owner_bedtime_start"[^>]*type="time"' <<<"$ADV" && pass "the bedtime start is a time input" || bad "the bedtime start is not a time input"
grep -q 'aria-describedby="bedtime-hint"' <<<"$ADV" && pass "the bedtime fields point at the hint" || bad "the bedtime fields ignore the hint"

# The device page must lead with what happened, not with the phone's SDK level.
DEVICE_PAGE=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE")
# Either heading: a phone paired minutes ago correctly says "Since this phone was set
# up", and the check is about order, not about the word.
USAGE_AT=$(grep -boE ">(Today|Since this phone was set up)<" <<<"$DEVICE_PAGE" | head -1 | cut -d: -f1)
DETAILS_AT=$(grep -bo "Phone details" <<<"$DEVICE_PAGE" | head -1 | cut -d: -f1)
RESET_AT=$(grep -bo "Start over on this phone" <<<"$DEVICE_PAGE" | head -1 | cut -d: -f1)
if [ -n "$USAGE_AT" ] && [ -n "$DETAILS_AT" ] && [ "$USAGE_AT" -lt "$DETAILS_AT" ]; then
  pass "usage comes before the phone's details"
else
  bad "the page still leads with hardware (usage=$USAGE_AT details=$DETAILS_AT)"
fi
if [ -n "$RESET_AT" ] && [ "$RESET_AT" -gt "$DETAILS_AT" ]; then
  pass "starting over sits after the details, at the end"
else
  bad "reset is not at the end (reset=$RESET_AT details=$DETAILS_AT)"
fi

# A limits-only publish must carry the collection half forward. The forms are separate
# pages now, so this is the failure mode the split introduces.
# Give the advanced half a value worth preserving: with an empty capture object the
# "survived" assertion below passes trivially and proves nothing.
APP_PKG=$("${PSQL[@]}" "select body->'rules'->'apps'->0->>'package' from public.policy_revisions where device_id='$DEVICE' order by revision desc limit 1;" | tr -d ' ')
APP_BEFORE=$("${PSQL[@]}" "select body->'rules'->'apps'->0->>'daily_budget_seconds' from public.policy_revisions where device_id='$DEVICE' order by revision desc limit 1;" | tr -d ' ')
ADV_CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" -c "$JAR" \
  --data-urlencode "csrf=$CSRF" --data-urlencode "mode=editor" --data-urlencode "section=advanced" \
  --data-urlencode "capture_sync=20" --data-urlencode "require_category=usage" \
  --data-urlencode "require_category=notifications" \
  "$BASE/f/$FAMILY/devices/$DEVICE/policy")
check "an advanced-only publish redirects" "$ADV_CODE" "303"
CAPTURE_BEFORE=$("${PSQL[@]}" "select body->'rules'->'capture' from public.policy_revisions where device_id='$DEVICE' order by revision desc limit 1;")
grep -q '20' <<<"$CAPTURE_BEFORE" && pass "the advanced publish stored its interval ($CAPTURE_BEFORE)" || bad "advanced publish did not store the interval"
# …and it must not have wiped the limits, which are the other page's job. Whichever
# app happens to carry a limit at this point is the one to check — hard-coding a package
# here made the assertion test the harness's own history instead of the code.
APP_AFTER_ADV=$("${PSQL[@]}" "select (select a->>'daily_budget_seconds' from jsonb_array_elements(body->'rules'->'apps') a where a->>'package'='${APP_PKG:-none}') from public.policy_revisions where device_id='$DEVICE' order by revision desc limit 1;" | tr -d ' ')
if [ -n "${APP_PKG:-}" ] && [ "${APP_BEFORE:-}" != "0" ]; then
  check "the app limit for $APP_PKG survived the advanced publish" "$APP_AFTER_ADV" "$APP_BEFORE"
else
  pass "no app limit existed yet - the advanced publish had nothing to preserve"
fi
REQ_BEFORE=$("${PSQL[@]}" "select body->'rules'->'collection'->'required' from public.policy_revisions where device_id='$DEVICE' order by revision desc limit 1;")
PKG=$("${PSQL[@]}" "select package_name from public.device_apps where device_id='$DEVICE' and removed_at is null order by package_name limit 1;" | tr -d ' ')
KEY=$(printf '%s' "$PKG" | tr -c 'A-Za-z0-9' '_')
if [ -n "$PKG" ]; then
  CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" -c "$JAR" \
    --data-urlencode "csrf=$CSRF" --data-urlencode "mode=editor" --data-urlencode "section=limits" \
    --data-urlencode 'exceptions=[{"kind":"emergency_calling"}]' \
    --data-urlencode "pick_${KEY}=on" --data-urlencode "minutes_${KEY}=45" \
    "$BASE/f/$FAMILY/devices/$DEVICE/policy")
  check "a limits-only publish redirects" "$CODE" "303"
  CAPTURE_AFTER=$("${PSQL[@]}" "select body->'rules'->'capture' from public.policy_revisions where device_id='$DEVICE' order by revision desc limit 1;")
  REQ_AFTER=$("${PSQL[@]}" "select body->'rules'->'collection'->'required' from public.policy_revisions where device_id='$DEVICE' order by revision desc limit 1;")
  check "capture settings survived a limits-only publish" "$CAPTURE_AFTER" "$CAPTURE_BEFORE"
  check "collection requirements survived a limits-only publish" "$REQ_AFTER" "$REQ_BEFORE"
  SYNC=$("${PSQL[@]}" "select body->'rules'->'capture'->>'sync_minutes' from public.policy_revisions where device_id='$DEVICE' order by revision desc limit 1;")
  check "the 20-minute sync interval survived the limits publish" "$SYNC" "20"
  MIN=$("${PSQL[@]}" "select (select a->>'daily_budget_seconds' from jsonb_array_elements(body->'rules'->'apps') a where a->>'package'='$PKG') from public.policy_revisions where device_id='$DEVICE' order by revision desc limit 1;")
  check "the new limit is 45 minutes for $PKG" "$MIN" "2700"
else
  pass "no reported apps to limit (inventory empty) - skipped the clobber check"
fi

echo "== a bedtime may cross midnight, and one with no length is refused =="
# 21:00 -> 07:00 starts after it ends because it crosses midnight. It is the normal
# bedtime, so refusing `start > end` would make the only case a bedtime exists for
# unsettable; what cannot mean anything is both times the same, which is zero minutes or
# a whole day and leaves Android to pick one.
REV_BEFORE_BEDTIME=$("${PSQL[@]}" "select current_revision from public.policies where device_id='$DEVICE';" | tr -d ' ')
BEDTIME=$(curl -s -w '\n%{http_code}' -b "$JAR" -c "$JAR" \
  --data-urlencode "csrf=$CSRF" --data-urlencode "mode=editor" --data-urlencode "section=advanced" \
  --data-urlencode "managed_device_owner=on" \
  --data-urlencode "device_owner_hardening_profile=standard" \
  --data-urlencode "device_owner_enforcement_mode=overlay" \
  --data-urlencode "device_owner_bedtime_start=21:00" \
  --data-urlencode "device_owner_bedtime_end=07:00" \
  "$BASE/f/$FAMILY/devices/$DEVICE/policy")
BEDTIME_CODE=$(tail -1 <<<"$BEDTIME")
check "an overnight bedtime is accepted" "$BEDTIME_CODE" "303"
BEDTIME_START=$("${PSQL[@]}" "select body #>> '{device_owner,bedtime,start}' from public.policy_revisions where device_id='$DEVICE' order by revision desc limit 1;" | tr -d ' ')
BEDTIME_END=$("${PSQL[@]}" "select body #>> '{device_owner,bedtime,end}' from public.policy_revisions where device_id='$DEVICE' order by revision desc limit 1;" | tr -d ' ')
check "the bedtime starts when she said" "${BEDTIME_START:-}" "21:00"
check "and ends the next morning" "${BEDTIME_END:-}" "07:00"
REV_AFTER_BEDTIME=$("${PSQL[@]}" "select current_revision from public.policies where device_id='$DEVICE';" | tr -d ' ')
check "the overnight bedtime published a revision" "$REV_AFTER_BEDTIME" "$((REV_BEFORE_BEDTIME + 1))"
BEDTIME_PAGE=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/policy/advanced")
grep -q "Bedtime runs from 21:00 to 07:00, crossing midnight" <<<"$BEDTIME_PAGE" \
  && pass "the page says what the window means" || bad "the overnight window is not explained"
grep -q "10 hours" <<<"$BEDTIME_PAGE" && pass "and how long it lasts" || bad "the window has no length"

REV_BEFORE_SAME=$("${PSQL[@]}" "select current_revision from public.policies where device_id='$DEVICE';" | tr -d ' ')
SAME=$(curl -s -w '\n%{http_code}' -b "$JAR" -c "$JAR" \
  --data-urlencode "csrf=$CSRF" --data-urlencode "mode=editor" --data-urlencode "section=advanced" \
  --data-urlencode "managed_device_owner=on" \
  --data-urlencode "device_owner_bedtime_start=21:00" \
  --data-urlencode "device_owner_bedtime_end=21:00" \
  "$BASE/f/$FAMILY/devices/$DEVICE/policy")
SAME_CODE=$(tail -1 <<<"$SAME")
SAME_BODY=$(sed '$d' <<<"$SAME")
check "a bedtime with no length is refused" "$SAME_CODE" "400"
grep -q "Bedtime must end at a different time than it starts" <<<"$SAME_BODY" \
  && pass "the sentence names the fix" || bad "no bedtime sentence"
grep -q 'name="device_owner_bedtime_end"[^>]*value="21:00"' <<<"$SAME_BODY" \
  && pass "the time she chose is still in the box" || bad "the refused time was replaced"
grep -q "Managed device controls" <<<"$SAME_BODY" \
  && pass "the refusal is the page she posted from" || bad "the refusal rendered another page"
REV_AFTER_SAME=$("${PSQL[@]}" "select current_revision from public.policies where device_id='$DEVICE';" | tr -d ' ')
check "nothing was published" "$REV_AFTER_SAME" "$REV_BEFORE_SAME"

echo "== a refused interval comes back as the page it was posted from =="
# The old route dropped the out-of-range interval, published the rest, and said the
# policy was saved. A refusal now re-renders the advanced editor with the number she
# typed and a sentence beside the field — and publishes nothing.
REV_BEFORE_REFUSAL=$("${PSQL[@]}" "select current_revision from public.policies where device_id='$DEVICE';" | tr -d ' ')
REFUSED=$(curl -s -w '\n%{http_code}' -b "$JAR" -c "$JAR" \
  --data-urlencode "csrf=$CSRF" --data-urlencode "mode=editor" --data-urlencode "section=advanced" \
  --data-urlencode "capture_screen_text=4" --data-urlencode "capture_sync=20" \
  "$BASE/f/$FAMILY/devices/$DEVICE/policy")
REFUSED_CODE=$(tail -1 <<<"$REFUSED")
REFUSED_BODY=$(sed '$d' <<<"$REFUSED")
check "an out-of-range interval is refused" "$REFUSED_CODE" "400"
grep -q "Screen text interval must be between 5 and 600 seconds" <<<"$REFUSED_BODY" \
  && pass "the sentence names the field and its range" || bad "no field sentence"
grep -q 'name="capture_screen_text"[^>]*value="4"' <<<"$REFUSED_BODY" \
  && pass "the number she typed is still in the box" || bad "the refused value was replaced"
grep -q "How often the phone reports" <<<"$REFUSED_BODY" \
  && pass "the page is the advanced editor she posted from" || bad "the refusal rendered another page"
grep -q "Publish these limits" <<<"$REFUSED_BODY" \
  && bad "the refusal rendered the limits page" || pass "and not the limits page"
REV_AFTER_REFUSAL=$("${PSQL[@]}" "select current_revision from public.policies where device_id='$DEVICE';" | tr -d ' ')
check "nothing was published" "$REV_AFTER_REFUSAL" "$REV_BEFORE_REFUSAL"

echo "== nothing depends on inline styles, which the CSP drops =="
# style-src 'self' means any style="…" is silently discarded: the page renders, just
# wrong, and no error reaches the parent. Both the templates and the served pages are
# checked, because either one can reintroduce it.
if grep -rn 'style="' ../portal/src/*.js >/dev/null 2>&1; then
  bad "a template still contains an inline style attribute"
else
  pass "no template contains an inline style attribute"
fi
for path in "/" "/f/$FAMILY" "/f/$FAMILY/devices/$DEVICE" "/f/$FAMILY/devices/$DEVICE/policy"; do
  body=$(curl -sL -b "$JAR" -c "$JAR" "$BASE$path")  # -L: "/" is a 303 to the family
  # An empty body would pass the check below by containing nothing at all.
  grep -q '<html' <<<"$body" || bad "served page $path did not render"
  if grep -q ' style="' <<<"$body"; then
    bad "served page $path still carries an inline style"
  else
    pass "served page $path carries none"
  fi
done
CSP=$(curl -s -D - -o /dev/null -b "$JAR" "$BASE/f/$FAMILY" | tr -d '\r' | sed -n 's/^[Cc]ontent-[Ss]ecurity-[Pp]olicy: //p')
[[ "$CSP" == *"style-src 'self'"* ]] && pass "the CSP still forbids inline styles" || bad "style-src is not 'self': $CSP"

echo "== the tick-list is inside the publish form, and its fields work =="
# A checkbox outside the form submits nothing, so ticking an app and publishing replied
# "Nothing changed" however many times a parent tried. Every publish above used the
# raw_body editor, so the form a real parent uses was never exercised.
PAGE_HTML=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/policy")
FORM_HAS_PICKS=$(printf '%s' "$PAGE_HTML" | python3 -c '
import re, sys
html = sys.stdin.read()
forms = re.findall(r"<form\b[^>]*method=\"post\"[^>]*>(.*?)</form>", html, re.S | re.I)
print("yes" if any("name=\"pick_" in f for f in forms) else "no")
')
check "app checkboxes are inside the publish form" "$FORM_HAS_PICKS" "yes"

REV_BEFORE_TICK=$("${PSQL[@]}" "select current_revision from public.policies where device_id='$DEVICE';" | tr -d ' ')
# The minutes vary, because publishing the same body twice is correctly reported as
# unchanged. Deriving them from the revision cycled every ten runs (45..90, then 45
# again), so the eleventh run published an identical body, got no new revision, and
# failed a correct page. The clock does not repeat within a minute.
MINUTES=$((15 + $(date +%s) % 200))
EXPECTED_SECONDS=$((MINUTES * 60))
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" -c "$JAR" \
  --data-urlencode "csrf=$CSRF" --data-urlencode "mode=editor" --data-urlencode "section=limits" \
  --data-urlencode "pick_com_instagram_android=on" --data-urlencode "minutes_com_instagram_android=$MINUTES" \
  "$BASE/f/$FAMILY/devices/$DEVICE/policy")
check "publishing a ticked app redirects" "$CODE" "303"
REV_AFTER_TICK=$("${PSQL[@]}" "select current_revision from public.policies where device_id='$DEVICE';" | tr -d ' ')
check "the ticked app published a revision" "$REV_AFTER_TICK" "$((REV_BEFORE_TICK + 1))"
TICKED=$("${PSQL[@]}" "select coalesce(body->'rules'->'apps'->0->>'daily_budget_seconds','none') from public.policy_revisions where device_id='$DEVICE' and revision=$REV_AFTER_TICK;" | tr -d ' ')
check "the limit reached the signed body" "$TICKED" "$EXPECTED_SECONDS"

echo "== a phone that cannot collect what the policy asks for says so =="
# The collection-gaps mechanism already covers "the family has not consented". This is
# the other half, and the one that produced silence on the test device: consent given,
# operating system refusing. The phone reports its capabilities; the page must turn a
# denial into a sentence, because an empty location card is otherwise unexplained.
LOCBODY=$(mktemp)
cat > "$LOCBODY" <<'JSON'
{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}],"capture":{"location_seconds":600},"collection":{"required":["location"]}}}
JSON
PD_BODY_FILE="$LOCBODY" PD_PARENT_EMAIL="$EMAIL" PD_PARENT_PASSWORD="$PASSWORD" \
  bash "$(dirname "$0")/../../tools/publish-policy.sh" "$DEVICE" 3600 >/dev/null 2>&1 || true
rm -f "$LOCBODY"
"${PSQL[@]}" "insert into public.device_capabilities (device_id, capability, state) values ('$DEVICE','location','denied') on conflict (device_id, capability) do update set state='denied', checked_at=now();" >/dev/null
CAPBODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE")
grep -qi "cannot collect everything" <<<"$CAPBODY" && pass "a denied capability is surfaced" || bad "no capability warning"
grep -qi "location permission is switched off" <<<"$CAPBODY" && pass "…and names the setting to change" || bad "warning does not say what to fix"
"${PSQL[@]}" "update public.device_capabilities set state='granted', checked_at=now() where device_id='$DEVICE' and capability='location';" >/dev/null
CLEARBODY=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE")
grep -qi "cannot collect everything" <<<"$CLEARBODY" && bad "the warning persists after the capability is granted" || pass "the warning clears when the phone can collect again"

echo "== sessions are server-side, listed, and revocable =="
LIVE=$("${PSQL[@]}" "select count(*) from public.portal_sessions s join auth.users u on u.id = s.user_id
  where u.email = '$EMAIL' and s.revoked_at is null" | tr -d ' ')
# At least one: the harness signs in more than once on purpose, and each sign-in is its
# own session by design.
[ "$LIVE" -ge 1 ] && pass "signing in created a live session row ($LIVE)" || bad "no live session row"
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" "$BASE/account/sessions")
check "the sessions page renders" "$CODE" "200"

# The list now answers two questions it used to leave implicit: which row is this browser,
# and how do I end just that other one? "Sign out everywhere" was the only control, so the
# safe action cost the session the parent was using.
SESSBODY=$(curl -s -b "$JAR" "$BASE/account/sessions")
grep -q 'Current session' <<<"$SESSBODY" && pass "the browser holding the session is badged" || bad "no current-session badge"
grep -qE '<time datetime="[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9:.]+Z" title="[^"]+ UTC">' <<<"$SESSBODY" \
  && pass "session times are machine-readable, and name the exact moment" || bad "no titled <time datetime> on the session list"

# A second sign-in is a second session, and the first one ends it. This is the property
# that makes the list useful: before it, ending a laptop left at work ended the parent too.
JAR2=$(mktemp)
HASH_SESSION=$(curl -s -X POST "$API/auth/v1/admin/generate_link" \
  -H "apikey: $SRK" -H "Authorization: Bearer $SRK" -H 'content-type: application/json' \
  -d "{\"type\":\"magiclink\",\"email\":\"$EMAIL\"}" \
  | python3 -c 'import json,sys;print(json.load(sys.stdin).get("hashed_token") or "")')
[ -n "$HASH_SESSION" ] && pass "a second sign-in link was minted" || bad "no second token"
CODE=$(pay_magic_link "$BASE" "$JAR2" "$HASH_SESSION" | cut -d' ' -f1)
check "the second browser signs in" "$CODE" "303"
SID2=$("${PSQL[@]}" "select s.id from public.portal_sessions s join auth.users u on u.id=s.user_id where u.email='$EMAIL' and s.revoked_at is null order by s.created_at desc limit 1" | tr -d '[:space:]')
[ -n "$SID2" ] && pass "the second session has a server-side id" || bad "no server-side id for the second session"
CSRF=$(awk '$6=="pd_csrf" {print $7}' "$JAR" | tail -1)
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" -d "csrf=$CSRF" "$BASE/account/sessions/$SID2/end")
check "the first browser ends the second" "$CODE" "303"
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR2" "$BASE/f/$FAMILY")
check "the ended browser is refused" "$CODE" "303"
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" "$BASE/f/$FAMILY")
check "…and the browser that ended it is still signed in" "$CODE" "200"
rm -f "$JAR2"

# The ordinary case, which neither existing control covered: a laptop left at work while
# the parent reads the list on the phone in their hand. "Sign out everywhere" would end
# the session doing the signing, and ending rows one at a time means guessing which
# browser is the missing one. One press ends the others and keeps this one.
JAR3=$(mktemp)
HASH_OTHER=$(curl -s -X POST "$API/auth/v1/admin/generate_link" \
  -H "apikey: $SRK" -H "Authorization: Bearer $SRK" -H 'content-type: application/json' \
  -d "{\"type\":\"magiclink\",\"email\":\"$EMAIL\"}" \
  | python3 -c 'import json,sys;print(json.load(sys.stdin).get("hashed_token") or "")')
[ -n "$HASH_OTHER" ] && pass "a third sign-in link was minted" || bad "no third token"
CODE=$(pay_magic_link "$BASE" "$JAR3" "$HASH_OTHER" | cut -d' ' -f1)
check "the third browser signs in" "$CODE" "303"
WITH_OTHER=$(curl -s -b "$JAR" "$BASE/account/sessions")
grep -q 'action="/account/sessions/end-others"' <<<"$WITH_OTHER" \
  && pass "the list offers to sign out the other sessions" || bad "no bulk sign-out while another session is live"
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" -d "csrf=$CSRF" "$BASE/account/sessions/end-others")
check "signing out the other sessions redirects to the list" "$CODE" "303"
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR3" "$BASE/f/$FAMILY")
check "…the other browser stops on its next click" "$CODE" "303"
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" "$BASE/f/$FAMILY")
check "…and the browser that pressed it is still signed in" "$CODE" "200"
OTHERS_ENDED=$("${PSQL[@]}" "select count(*) from public.portal_sessions s join auth.users u on u.id = s.user_id
  where u.email = '$EMAIL' and s.revoked_reason = 'signed out other sessions'" | tr -d ' ')
[ "${OTHERS_ENDED:-0}" -ge 1 ] && pass "the rows record which action ended them ($OTHERS_ENDED)" || bad "no 'signed out other sessions' row"
rm -f "$JAR3"

# The property that made this worth building: a copy of the cookie taken before
# sign-out must stop working the moment the row is revoked. Deleting a cookie only
# removes it from the browser that did the deleting.
cp "$JAR" "$JAR.before-signout"

echo "== an offline bundle carries a policy out and the diary back =="
# The phone's half of this format cannot run here, so tools/sneakernet-bundle.mjs stands in
# for it: the same format, driven by the portal's implementation. The Android implementation
# is pinned to the same bytes by sneakernet-parity-vectors.json, which both test suites read.
BUNDLE_PASS="correct horse battery"
POLICY_FILE=$(mktemp)
CSRF=$(awk '$6=="pd_csrf" {print $7}' "$JAR" | tail -1)
CODE=$(curl -s -o "$POLICY_FILE" -w '%{http_code}' -b "$JAR" \
  --data-urlencode "csrf=$CSRF" --data-urlencode "passphrase=$BUNDLE_PASS" \
  "$BASE/f/$FAMILY/devices/$DEVICE/sneakernet/policy")
check "a policy bundle downloads as a file" "$CODE" "200"
check "…and the file is a bundle, not a page" "$(head -c 4 "$POLICY_FILE")" "PDSN"
OPENED=$(node "$ROOT/tools/sneakernet-bundle.mjs" open --passphrase "$BUNDLE_PASS" < "$POLICY_FILE" \
  | python3 -c 'import json,sys;b=json.load(sys.stdin);print(b["kind"], b["device_id"], 1 if b["policy"]["signature"] else 0)' 2>/dev/null)
check "the phone reads a signed policy out of it, with the passphrase" "$OPENED" "policy $DEVICE 1"

EVENTS_FILE=$(mktemp)
node "$ROOT/tools/sneakernet-bundle.mjs" events --family "$FAMILY" --device "$DEVICE" --passphrase "$BUNDLE_PASS" > "$EVENTS_FILE"
# Counted as a change, not as a total: this suite runs repeatedly against one local
# database, so an absolute count would pass on a fresh seed and fail on the second run
# while proving exactly the same thing.
BEFORE=$("${PSQL[@]}" "select count(*) from public.device_events where device_id='$DEVICE' and source='sneakernet'" | tr -d ' ')
LOC=$(curl -s -o /dev/null -w '%{redirect_url}' -b "$JAR" \
  -F "csrf=$CSRF" -F "passphrase=$BUNDLE_PASS" -F "bundle=@$EVENTS_FILE" \
  "$BASE/f/$FAMILY/devices/$DEVICE/sneakernet/events")
[[ "$LOC" == *"notice=bundle-imported"* ]] && pass "an events bundle is imported" || bad "import went to: $LOC"
IMPORTED=$("${PSQL[@]}" "select count(*) from public.device_events where device_id='$DEVICE' and source='sneakernet'" | tr -d ' ')
check "the carried entries are in the diary" "$IMPORTED" "$((BEFORE + 1))"

OTHER_FILE=$(mktemp)
node "$ROOT/tools/sneakernet-bundle.mjs" events --family "$FAMILY" --device "d0d0d0d0-0000-0000-0000-0000000000ff" --passphrase "$BUNDLE_PASS" > "$OTHER_FILE"
LOC=$(curl -s -o /dev/null -w '%{redirect_url}' -b "$JAR" \
  -F "csrf=$CSRF" -F "passphrase=$BUNDLE_PASS" -F "bundle=@$OTHER_FILE" \
  "$BASE/f/$FAMILY/devices/$DEVICE/sneakernet/events")
[[ "$LOC" == *"error=bundle-wrong-device"* ]] && pass "a bundle for another phone is refused by name" || bad "wrong-device bundle went to: $LOC"
STILL=$("${PSQL[@]}" "select count(*) from public.device_events where device_id='$DEVICE' and source='sneakernet'" | tr -d ' ')
check "…and nothing from it was stored" "$STILL" "$IMPORTED"

LOC=$(curl -s -o /dev/null -w '%{redirect_url}' -b "$JAR" \
  -F "csrf=$CSRF" -F "passphrase=a completely different sentence" -F "bundle=@$EVENTS_FILE" \
  "$BASE/f/$FAMILY/devices/$DEVICE/sneakernet/events")
[[ "$LOC" == *"error=bundle-not-bundle"* ]] && pass "the wrong passphrase is a refusal, not a partial import" || bad "wrong passphrase went to: $LOC"

echo "== sensitive reads and family deletion =="
# The diary and the export are Class D reads. The page is only served after the family's
# audit chain has the entry, so counting rows around the request proves the handler wrote
# one — a rendered page alone would not.
audit_count() { "${PSQL[@]}" "select count(*) from public.audit_log where family_id='$FAMILY' and action='READ_SENSITIVE_DATA'" | tr -d ' '; }
last_category() { "${PSQL[@]}" "select coalesce(detail->>'category','') from public.audit_log where family_id='$FAMILY' and action='READ_SENSITIVE_DATA' order by created_at desc limit 1" | tr -d ' '; }

BEFORE=$(audit_count)
curl -s -o /dev/null -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/diary"
AFTER=$(audit_count)
# Two readers, two entries: the diary feed (`rpc_read_diary_v1`) and the context snapshot
# above it (`rpc_latest_context_snapshot_v1`). The page cannot render without both, so a
# delta of two is the honest count — one would mean a content read went unrecorded.
check "opening the diary writes an audit entry" "$AFTER" "$((BEFORE + 2))"
check "…and the entry names the read, not the content" "$(last_category)" "diary"
CONTENT=$("${PSQL[@]}" "select coalesce(detail::text,'') from public.audit_log where family_id='$FAMILY' and action='READ_SENSITIVE_DATA' order by created_at desc limit 1")
[[ "$CONTENT" == *"payload"* || "$CONTENT" == *"text"* ]] && bad "the audit detail carries content: $CONTENT" || pass "the audit detail carries only the allowlisted keys"

BEFORE=$(audit_count)
curl -s -o /dev/null -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/export?format=json"
AFTER=$(audit_count)
check "downloading the export writes an audit entry" "$AFTER" "$((BEFORE + 1))"
check "…named as an export" "$(last_category)" "export"

# The overview offers the deletion control to the owner and nobody else, and the form's
# refusal path is a sentence rather than a 400 page. The seeded family is never actually
# deleted: pgTAP `59` proves the purge, and this harness must survive to run again.
PAGE=$(curl -s -b "$JAR" "$BASE/f/$FAMILY")
grep -q 'id="delete-family"' <<<"$PAGE" && pass "the owner is offered the way to delete the family" || bad "no deletion control on the overview"
FAMILY_NAME=$("${PSQL[@]}" "select name from public.families where id='$FAMILY'" | tr -d ' ')
LOC=$(curl -s -o /dev/null -w '%{redirect_url}' -b "$JAR" --data-urlencode "csrf=$CSRF" --data-urlencode "confirm=not this family" "$BASE/f/$FAMILY/delete")
[[ "$LOC" == *"error=confirm-family"* ]] && pass "a wrong family name deletes nothing" || bad "wrong-name deletion went to: $LOC"
STATE=$("${PSQL[@]}" "select deletion_state from public.families where id='$FAMILY'" | tr -d ' ')
check "…and the family is still active" "$STATE" "active"
JOBS=$("${PSQL[@]}" "select count(*) from public.deletion_jobs where family_id='$FAMILY'" | tr -d ' ')
check "…with no deletion queued" "$JOBS" "0"
LOC=$(curl -s -o /dev/null -w '%{redirect_url}' -b "$JAR" --data-urlencode "csrf=not-the-cookie" --data-urlencode "confirm=$FAMILY_NAME" "$BASE/f/$FAMILY/delete")
[[ "$LOC" == *"error=session"* ]] && pass "a stale deletion form is refused" || bad "stale-token deletion went to: $LOC"
CODE=$(curl -s -o /dev/null -w '%{http_code}' "$BASE/deletion-receipt/$(printf 'f%.0s' $(seq 1 64))")
check "an unknown receipt code is not found" "$CODE" "404"

echo "== households, roles and two-parent policy edits =="
# Two more adults, made the way the product makes them: through the auth admin, because a
# hand-written auth.users row misses the columns GoTrue looks up and the next admin call
# answers "Database error finding user". public.users is created lazily by ensure_user(),
# so the membership needs it first.
make_adult() {
  local email=$1
  local id
  id=$(docker exec -i "$DB_CONTAINER" psql -U postgres -tAc "select id from auth.users where email = '$email'" | tr -d '[:space:]')
  if [ -z "$id" ]; then
    id=$(curl -s -X POST "$API/auth/v1/admin/users" \
      -H "apikey: $SRK" -H "Authorization: Bearer $SRK" -H 'content-type: application/json' \
      -d "{\"email\":\"$email\",\"password\":\"local-dev-password-1\",\"email_confirm\":true}" |
      python3 -c 'import json,sys;print(json.load(sys.stdin).get("id",""))')
  fi
  echo "$id"
}
sign_in_as() {
  local email=$1 jar=$2
  local hash
  hash=$(curl -s -X POST "$API/auth/v1/admin/generate_link" \
    -H "apikey: $SRK" -H "Authorization: Bearer $SRK" -H 'content-type: application/json' \
    -d "{\"type\":\"magiclink\",\"email\":\"$email\"}" |
    python3 -c 'import json,sys;print(json.load(sys.stdin).get("hashed_token",""))')
  pay_magic_link "$BASE" "$jar" "$hash" >/dev/null
  # A page render mints the double-submit cookie; posting without it is a 303 to
  # ?error=session, which reads like a broken form rather than a missing token.
  curl -s -o /dev/null -b "$jar" -c "$jar" "$BASE/f/$FAMILY"
  awk '$6=="pd_csrf" {print $7}' "$jar" | tail -1
}

CO_ID=$(make_adult "coparent@local.test")
VIEW_ID=$(make_adult "viewer@local.test")
for pair in "$CO_ID:parent" "$VIEW_ID:viewer"; do
  uid=${pair%%:*}; role=${pair##*:}
  "${PSQL[@]}" "insert into public.users (id, display_name) values ('$uid', '$role') on conflict (id) do nothing" >/dev/null
  "${PSQL[@]}" "insert into public.family_memberships (family_id, user_id, role, status)
    values ('$FAMILY', '$uid', '$role', 'active')
    on conflict (family_id, user_id) do update set role = excluded.role, status = 'active'" >/dev/null
done
[ -n "$CO_ID" ] && [ -n "$VIEW_ID" ] && pass "a co-parent and a viewer are in the household" || bad "could not make the extra adults"

CO_JAR=$(mktemp); VIEW_JAR=$(mktemp)
# The token rotates as forms are posted, so read the one this browser has now.
CSRF=$(awk '$6=="pd_csrf" {print $7}' "$JAR" | tail -1)
CO_CSRF=$(sign_in_as "coparent@local.test" "$CO_JAR")
VIEW_CSRF=$(sign_in_as "viewer@local.test" "$VIEW_JAR")

HOUSE=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/household")
[[ "$HOUSE" == *"Adults in this household"* ]] && pass "the household page renders for an owner" || bad "no household page"
[[ "$HOUSE" == *"$CO_ID"* || "$HOUSE" == *"parent"* ]] && pass "it lists the adults with their tier" || bad "no member rows"
[[ "$HOUSE" == *"/household/members/$CO_ID/role"* ]] && pass "an owner is offered a role control" || bad "no role control"
VIEW_HOUSE=$(curl -s -b "$VIEW_JAR" "$BASE/f/$FAMILY/household")
[[ "$VIEW_HOUSE" == *'name="role"'* ]] && bad "a viewer was sent a role control" || pass "a viewer is offered no role control"
[[ "$VIEW_HOUSE" == *"Only an owner can change these"* ]] && pass "…and is told why" || bad "no explanation for the viewer"

# The tier is enforced by the database, and the page says so rather than pretending.
LOC=$(curl -s -o /dev/null -w '%{redirect_url}' -b "$VIEW_JAR" -X POST \
  -d "csrf=$VIEW_CSRF&role=owner" "$BASE/f/$FAMILY/household/members/$CO_ID/role")
[[ "$LOC" == *"error=role-forbidden"* ]] && pass "a viewer's role change is refused by rule" || bad "viewer role change went to: $LOC"
ROLE_NOW=$("${PSQL[@]}" "select role from public.family_memberships where family_id='$FAMILY' and user_id='$CO_ID'" | tr -d '[:space:]')
check "…and the role did not change" "$ROLE_NOW" "parent"

# Two parents, one policy. The co-parent publishes first; the parent's form still carries
# the revision it was drawn from, so their publish must be a conflict, not an overwrite.
REV=$("${PSQL[@]}" "select current_revision from public.policies where device_id='$DEVICE'" | tr -d '[:space:]')
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" -X POST \
  -d "csrf=$CSRF&mode=editor&section=limits&exceptions=%5B%7B%22kind%22%3A%22emergency_calling%22%7D%5D&expected_revision=$REV&app_package=com.example.chat&app_minutes=30" \
  "$BASE/f/$FAMILY/devices/$DEVICE/policy")
check "the parent publishes a starting limit" "$CODE" "303"
R1=$("${PSQL[@]}" "select current_revision from public.policies where device_id='$DEVICE'" | tr -d '[:space:]')
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$CO_JAR" -X POST \
  -d "csrf=$CO_CSRF&mode=editor&section=limits&exceptions=%5B%7B%22kind%22%3A%22emergency_calling%22%7D%5D&expected_revision=$R1&app_package=com.example.chat&app_minutes=45" \
  "$BASE/f/$FAMILY/devices/$DEVICE/policy")
check "the co-parent publishes on top of it" "$CODE" "303"
R2=$("${PSQL[@]}" "select current_revision from public.policies where device_id='$DEVICE'" | tr -d '[:space:]')
check "…one revision later" "$R2" "$((R1 + 1))"

MERGE_PAGE=$(mktemp)
CODE=$(curl -s -o "$MERGE_PAGE" -w '%{http_code}' -b "$JAR" -X POST \
  -d "csrf=$CSRF&mode=editor&section=limits&exceptions=%5B%7B%22kind%22%3A%22emergency_calling%22%7D%5D&expected_revision=$R1&app_package=com.example.chat&app_minutes=20" \
  "$BASE/f/$FAMILY/devices/$DEVICE/policy")
check "a stale publish is a 409" "$CODE" "409"
grep -q "45 minutes a day" "$MERGE_PAGE" && pass "the merge page shows the co-parent's value" || bad "no co-parent value"
grep -q "20 minutes a day" "$MERGE_PAGE" && pass "…and the value this parent typed" || bad "no own value"
grep -q "Nothing has been lost" "$MERGE_PAGE" && pass "…and says nothing was lost" || bad "no reassurance sentence"
AFTER=$("${PSQL[@]}" "select current_revision from public.policies where device_id='$DEVICE'" | tr -d '[:space:]')
check "the refused publish changed nothing" "$AFTER" "$R2"

# Taking her own value for the field both of them changed, and publishing the merge.
MERGE_BASE=$(sed -n 's/.*name="merge_base" value="\([^"]*\)".*/\1/p' "$MERGE_PAGE" | head -1)
MERGE_THEIRS=$(sed -n 's/.*name="merge_theirs" value="\([^"]*\)".*/\1/p' "$MERGE_PAGE" | head -1)
MERGE_MINE=$(python3 - "$MERGE_PAGE" <<'PYEOF'
import html, re, sys
page = open(sys.argv[1], encoding="utf-8").read()
match = re.search(r'name="merge_mine" value="([^"]*)"', page)
print(html.unescape(match.group(1)) if match else "")
PYEOF
)
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" -X POST \
  --data-urlencode "csrf=$CSRF" --data-urlencode "mode=merge" --data-urlencode "section=limits" \
  --data-urlencode "merge_base=$MERGE_BASE" --data-urlencode "merge_theirs=$MERGE_THEIRS" \
  --data-urlencode "merge_mine=$MERGE_MINE" --data-urlencode "merge_0=mine" \
  "$BASE/f/$FAMILY/devices/$DEVICE/policy")
check "the merged policy publishes" "$CODE" "303"
FINAL=$("${PSQL[@]}" "select current_revision from public.policies where device_id='$DEVICE'" | tr -d '[:space:]')
check "…as exactly one more revision" "$FINAL" "$((R2 + 1))"
CHOSEN=$("${PSQL[@]}" "select b->>'daily_budget_seconds' from public.policy_revisions pr, jsonb_array_elements(pr.body->'rules'->'apps') b
  where pr.device_id='$DEVICE' and pr.revision=$FINAL and b->>'package'='com.example.chat'" | tr -d '[:space:]')
check "…carrying the value she chose" "$CHOSEN" "1200"

# The household page draws the child, not the phone: one budget per child.
HOUSE=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/household")
[[ "$HOUSE" == *"used today"* || "$HOUSE" == *"Nothing is limited today"* ]] && pass "the household page shows the shared figure" || bad "no shared figure"
rm -f "$MERGE_PAGE"

echo "== a viewer gets a 403 and a plain sentence, not a 500/503 or FORBIDDEN =="
# The tier is enforced by the database. The portal must turn that refusal into a page a
# parent can read: 403, naming the record, with no SQLSTATE and no FORBIDDEN in the body.
VIEW_PROBES=(
  "/f/$FAMILY"
  "/f/$FAMILY/devices/$DEVICE/diary"
  "/f/$FAMILY/devices/$DEVICE/diary?q=test"
  "/f/$FAMILY/devices/$DEVICE/calls"
  "/f/$FAMILY/devices/$DEVICE/stats"
  "/f/$FAMILY/devices/$DEVICE/export?format=json"
  "/f/$FAMILY/devices/$DEVICE/sms"
  "/f/$FAMILY/devices/$DEVICE"
)
VIEW_BODY=$(mktemp)
for path in "${VIEW_PROBES[@]}"; do
  # The export has a per-IP ceiling of six per ten minutes and the parent's own downloads
  # share that bucket; a viewer on a separate loopback address gets its own, so this checks
  # the refusal rather than the rate limiter.
  CODE=$(curl --interface 127.0.0.2 -s -o "$VIEW_BODY" -w '%{http_code}' -b "$VIEW_JAR" "$BASE$path")
  if [ "$CODE" = "403" ] && ! grep -q "FORBIDDEN" "$VIEW_BODY" && grep -qi "viewer" "$VIEW_BODY"; then
    pass "a viewer is refused 403 with a plain sentence: $path"
  else
    bad "viewer got HTTP $CODE on $path (want 403, plain sentence, no FORBIDDEN)"
  fi
done

# The restore-code POST used to put the database's word in the redirect. It must come
# back to the phone's page with a sentence and nothing issued.
# The token rotates as forms are posted, and the role POST above consumed the one
# sign_in_as read. A page load mints the cookie this browser has now; the restore POST
# must use that, or the check would fail on a stale token and blame the portal.
curl -s -o /dev/null -b "$VIEW_JAR" -c "$VIEW_JAR" "$BASE/f/$FAMILY/household"
VIEW_CSRF=$(awk '$6=="pd_csrf" {print $7}' "$VIEW_JAR" | tail -1)
RESTORE_LOC=$(curl -s -o /dev/null -w '%{redirect_url}' -b "$VIEW_JAR" -c "$VIEW_JAR" \
  -d "csrf=$VIEW_CSRF" "$BASE/f/$FAMILY/devices/$DEVICE/restore-code")
case "$RESTORE_LOC" in
  *error=restore-forbidden*) pass "a viewer's restore-code POST redirects to the plain refusal" ;;
  *) bad "a viewer's restore-code POST went to: $RESTORE_LOC" ;;
esac
RESTORE_BODY=$(curl -s -b "$VIEW_JAR" "$RESTORE_LOC")
grep -q "FORBIDDEN" <<<"$RESTORE_BODY" && bad "the restore refusal redirect leaks FORBIDDEN" || pass "…and the redirect carries no FORBIDDEN"
# The sentence itself is a page a parent sees when the code cannot be issued; ask for it
# directly so the check does not depend on the viewer being allowed to open the phone page.
PARENT_RESTORE=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE?error=restore-forbidden")
grep -qi "nothing was issued" <<<"$PARENT_RESTORE" && pass "the refusal catalog renders its sentence" || bad "the restore-refusal sentence is missing from the page"
grep -q "FORBIDDEN" <<<"$PARENT_RESTORE" && bad "the refusal page leaks FORBIDDEN" || pass "…and leaks no FORBIDDEN"
rm -f "$VIEW_BODY"

echo "== SMS has a portal surface: threads, messages, and search rows that name themselves =="
# Comms events are collected and RPC-readable; before this they had no page and search
# showed the raw event type with an empty meta block. Insert the two kinds the finding
# names, with the consent the collector would have recorded, and read them back.
"${PSQL[@]}" "delete from public.device_events where event_id::text like 'bbbb0000-0000-0000-0000-0000000000%'; insert into public.device_events (family_id, device_id, event_id, event_type, observed_at, recorded_at, payload, retention_expires_at, consent_category) values
 ('$FAMILY','$DEVICE','bbbb0000-0000-0000-0000-000000000001','CALL_LOG', now() - interval '2 hours', now(), '{\"call_type\":\"incoming\",\"number\":\"+155****0001\",\"duration_seconds\":65}', now() + interval '7 days', 'call_log'),
 ('$FAMILY','$DEVICE','bbbb0000-0000-0000-0000-000000000002','SMS_MESSAGE', now() - interval '90 minutes', now(), '{\"address\":\"+155****0001\",\"direction\":\"incoming\",\"text\":\"Dinner at seven\"}', now() + interval '7 days', 'sms_text'),
 ('$FAMILY','$DEVICE','bbbb0000-0000-0000-0000-000000000003','SMS_METADATA', now() - interval '80 minutes', now(), '{\"address\":\"+155****0001\",\"direction\":\"outgoing\"}', now() + interval '7 days', 'sms_text'),
 ('$FAMILY','$DEVICE','bbbb0000-0000-0000-0000-000000000004','SMS_MESSAGE', now() - interval '30 minutes', now(), '{\"address\":\"+155****0002\",\"direction\":\"incoming\",\"text\":\"Other thread here\"}', now() + interval '7 days', 'sms_text');" >/dev/null

SMS_THREADS=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/sms")
grep -q "SMS · Freya phone" <<<"$SMS_THREADS" && pass "the SMS page renders the phone's threads" || bad "no SMS threads page"
grep -q "+155\*\*\*\*0001" <<<"$SMS_THREADS" && pass "a conversation is listed by its peer" || bad "no conversation peer in the thread list"
grep -q "2 messages" <<<"$SMS_THREADS" && pass "a thread counts its messages" || bad "a thread has no message count"
SMS_MSGS=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/sms?peer=%2B155%2A%2A%2A%2A0001")
grep -q "Dinner at seven" <<<"$SMS_MSGS" && pass "a thread shows the message body" || bad "the SMS thread has no message body"
grep -qi "No text was captured" <<<"$SMS_MSGS" && pass "a metadata-only message says so instead of a blank" || bad "a metadata-only message is silent"

SEARCH_CALLS=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/diary?q=type%3ACALL_LOG")
grep -q "Open call log" <<<"$SEARCH_CALLS" && pass "a CALL_LOG search result links to the call log" || bad "a CALL_LOG search result has no call-log link"
grep -q "Call recorded" <<<"$SEARCH_CALLS" && pass "…and a safe snippet instead of an empty meta block" || bad "a CALL_LOG result has no snippet"
grep -q "· CALL_LOG" <<<"$SEARCH_CALLS" && bad "a CALL_LOG search result still shows the raw event type" || pass "…and does not show the raw event type"

SEARCH_SMS=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/diary?q=type%3ASMS_MESSAGE")
grep -q "Open SMS threads" <<<"$SEARCH_SMS" && pass "an SMS search result links to the SMS threads" || bad "an SMS search result has no SMS link"
grep -q "SMS message" <<<"$SEARCH_SMS" && pass "…and names the event as a message" || bad "an SMS result still shows the raw event type"
grep -q "· SMS_MESSAGE" <<<"$SEARCH_SMS" && bad "an SMS search result still shows the raw event type" || pass "…and does not show the raw event type"

# A lexical search that hits a text keeps the real snippet (the database's headline), not
# just the label.
grep -q "at seven" <<< "$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/diary?q=Dinner")" \
  && pass "a lexical search shows the matched text" || bad "a lexical search lost the snippet"

# The call log and SMS are reachable from the device and diary navigation, not only by URL.
DEVICE_NAV=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE")
grep -q "href=\"/f/$FAMILY/devices/$DEVICE/calls\"" <<<"$DEVICE_NAV" && pass "the device page links the call log" || bad "the device page does not link the call log"
grep -q "href=\"/f/$FAMILY/devices/$DEVICE/sms\"" <<<"$DEVICE_NAV" && pass "the device page links SMS" || bad "the device page does not link SMS"
DIARY_NAV=$(curl -s -b "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/diary")
grep -q "href=\"/f/$FAMILY/devices/$DEVICE/calls\"" <<<"$DIARY_NAV" && pass "the diary page links the call log" || bad "the diary page does not link the call log"

# The fixture rows are not part of the seed: take them back out so the next run starts
# from the same database.
"${PSQL[@]}" "delete from public.device_events where event_id::text like 'bbbb0000-0000-0000-0000-0000000000%';" >/dev/null

# The accounts stay (the audit chain names them and is append-only); the membership goes,
# so a second run of this script starts from the same household.
for uid in "$CO_ID" "$VIEW_ID"; do
  "${PSQL[@]}" "delete from public.family_memberships where family_id='$FAMILY' and user_id='$uid'" >/dev/null
done
rm -f "$CO_JAR" "$VIEW_JAR"

echo "== sign out =="
# A GET must never end a session. Prefetchers, link scanners, and any page that can
# include an <img src="/sign-out"> fire it with the parent's cookies attached, so the
# route that used to sign out on a GET now only asks.
GETBODY=$(curl -s -b "$JAR" -c "$JAR" "$BASE/sign-out")
grep -q "Sign out of Phone Diary?" <<<"$GETBODY" && pass "GET /sign-out asks first" || bad "GET /sign-out did not ask"
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" "$BASE/f/$FAMILY")
check "…and the session survives the GET" "$CODE" "200"

# A POST without the double-submit token is refused, and refused without touching the
# session: the failure mode of a forged request has to be "nothing happened". The refusal
# is the central guard's, and it answers a form post with a 303 back to the page the form
# lives on — the sign-out page, which reads ?error=session and says nothing was ended.
CSRF=$(awk '$6=="pd_csrf" {print $7}' "$JAR" | tail -1)
REFUSED=$(curl -s -o /dev/null -w '%{http_code} %{redirect_url}' -b "$JAR" -c "$JAR" -X POST "$BASE/sign-out")
check "a POST with no CSRF token is refused" "${REFUSED%% *}" "303"
check "…back to the sign-out page, saying so" "${REFUSED##* }" "$BASE/sign-out?error=session"
REFUSED=$(curl -s -o /dev/null -w '%{http_code} %{redirect_url}' -b "$JAR" -d "csrf=not-the-cookie" "$BASE/sign-out")
check "a POST with a mismatched CSRF token is refused" "${REFUSED%% *}" "303"
check "…and lands on the same page" "${REFUSED##* }" "$BASE/sign-out?error=session"
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" "$BASE/f/$FAMILY")
check "…and the session survives both refusals" "$CODE" "200"

# A cross-site request is not an expired form: it gets a 403 and a sentence, because a
# redirect would tell the parent a story about her own tab that is not true.
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" -H "Origin: https://evil.example" \
  -H "Sec-Fetch-Site: cross-site" -d "csrf=$CSRF" "$BASE/sign-out")
check "a POST from another site is refused outright" "$CODE" "403"
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" "$BASE/f/$FAMILY")
check "…and it too changed nothing" "$CODE" "200"

CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" -c "$JAR" -d "csrf=$CSRF" "$BASE/sign-out")
check "sign-out redirects" "$CODE" "303"
CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" "$BASE/f/$FAMILY")
check "protected page redirects after sign-out" "$CODE" "303"

CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR.before-signout" "$BASE/f/$FAMILY")
check "a copy of the cookie taken before sign-out is refused" "$CODE" "303"
REVOKED=$("${PSQL[@]}" "select count(*) from public.portal_sessions s join auth.users u on u.id = s.user_id
  where u.email = '$EMAIL' and s.revoked_reason = 'signed out'" | tr -d ' ')
[ "$REVOKED" -ge 1 ] && pass "the row records why it ended ($REVOKED)" || bad "no revoked row"

echo
if [ "$fail" -eq 0 ]; then echo "PORTAL E2E: PASS"; else echo "PORTAL E2E: FAIL"; fi
exit "$fail"
