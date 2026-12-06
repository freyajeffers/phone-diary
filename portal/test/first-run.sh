#!/usr/bin/env bash
# First-run walkthrough over HTTP, as a parent who has never used the product:
# sign in → chooser → create a family → get a pairing code. Also checks that a
# double-submitted form does not make two families.
set -uo pipefail

# Location-independent: the checkout's path and the database container's name are both
# environment details. Hardcoding them meant these tests only ran on one machine — CI
# failed on the very first run with "No such file or directory" from a `cd`.
ROOT=${ROOT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)}
DB_CONTAINER=${DB_CONTAINER:-$(docker ps --filter "name=supabase_db_" --format '{{.Names}}' | head -1)}
if [ -z "${DB_CONTAINER:-}" ]; then
  echo "error: no supabase_db_* container is running; start the stack with: supabase start" >&2
  exit 1
fi
BASE=${BASE:-http://127.0.0.1:8091}
JAR=$(mktemp)
# A fresh address per run, and never an inherited one: a shell that exports EMAIL (as a
# developer's might) otherwise makes the harness test an existing account and fail on
# "email exists", and a leftover unconfirmed account makes the minted link look
# expired — both harness artefacts, not product states.
EMAIL="doreen.firstrun.$(date +%s%N)@example.com"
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
g() { grep -qi -- "$2" <<<"$1"; }

SRK=$(cd "$ROOT" && npx supabase status -o env 2>/dev/null | sed -n 's/^SERVICE_ROLE_KEY="\(.*\)"$/\1/p')
API=$(cd "$ROOT" && npx supabase status -o env 2>/dev/null | sed -n 's/^API_URL="\(.*\)"$/\1/p')

# A real new parent arrives through signInWithOtp, which creates the account. This
# script mints the link directly, so it has to create the confirmed account first —
# generate_link on an unknown address returns a signup token that /verify refuses.
CREATED=$(curl -s -o /tmp/firstrun-user.json -w '%{http_code}' -X POST "$API/auth/v1/admin/users" \
  -H "apikey: $SRK" -H "Authorization: Bearer $SRK" -H 'content-type: application/json' \
  -d "{\"email\":\"$EMAIL\",\"email_confirm\":true}")

# A re-run against a fixed address is legitimate, so an existing account is not an
# error — but it must be confirmed, or generate_link returns a signup token that
# /verify refuses and the failure looks like a broken sign-in.
if [ "$CREATED" = "422" ]; then
  EXISTING=$(curl -s "$API/auth/v1/admin/users?page=1&per_page=200&filter=$EMAIL" \
    -H "apikey: $SRK" -H "Authorization: Bearer $SRK" |
    python3 -c 'import json,sys;d=json.load(sys.stdin);u=(d.get("users") or [{}]);print(u[0].get("id","") if u else "")')
  if [ -n "$EXISTING" ]; then
    curl -s -o /dev/null -X PUT "$API/auth/v1/admin/users/$EXISTING" \
      -H "apikey: $SRK" -H "Authorization: Bearer $SRK" -H 'content-type: application/json' \
      -d '{"email_confirm":true}'
    CREATED="200 (existing account, confirmed)"
  fi
fi
case "$CREATED" in
  200*) pass "a confirmed account exists for $EMAIL" ;;
  *)    bad "could not prepare $EMAIL (HTTP $CREATED): $(head -c 120 /tmp/firstrun-user.json)"; exit 1 ;;
esac

HASH=$(curl -s -X POST "$API/auth/v1/admin/generate_link" \
  -H "apikey: $SRK" -H "Authorization: Bearer $SRK" -H 'content-type: application/json' \
  -d "{\"type\":\"magiclink\",\"email\":\"$EMAIL\"}" |
  python3 -c 'import json,sys;print(json.load(sys.stdin).get("hashed_token",""))')
[ -n "$HASH" ] && pass "a brand-new address gets a magic link" || { bad "no token"; exit 1; }

CB=$(curl -s -b "$JAR" -c "$JAR" -o /dev/null -w "%{http_code} %{redirect_url}" "$BASE/auth/callback?token_hash=$HASH&type=magiclink")
[[ "$CB" == 303* && "$CB" != *sign-in* ]] && pass "the link signs the parent in ($CB)" || bad "callback: $CB"

echo "== a new account cannot land on a dead end =="
read -r CODE LOC <<<"$(curl -s -b "$JAR" -c "$JAR" -o /dev/null -w '%{http_code} %{redirect_url}' "$BASE/")"
[ "$CODE" = "303" ] && pass "GET / redirects (303)" || bad "GET / returned $CODE"
[[ "$LOC" == */start ]] && pass "…to /start, not to an instruction" || bad "redirected to $LOC"

echo "== the chooser states both paths =="
PAGE=$(curl -s -b "$JAR" -c "$JAR" "$BASE/start")
g "$PAGE" "Start a new family" && pass "offers starting a family" || bad "no create panel"
g "$PAGE" "Join a family that already exists" && pass "offers joining one" || bad "no join panel"
g "$PAGE" "Create our family" && pass "create has a button" || bad "no create button"
g "$PAGE" "Join the family" && pass "join has a button" || bad "no join button"
g "$PAGE" "create one from the app" && bad "the old dead-end sentence is still there" || pass "the old instruction is gone"
CSRF=$(sed -n 's/.*name="csrf" value="\([^"]*\)".*/\1/p' <<<"$PAGE" | head -1)
[ -n "$CSRF" ] && pass "CSRF token present" || bad "no CSRF token"

echo "== creating a family, twice, as an impatient parent =="
L1=$(curl -s -b "$JAR" -c "$JAR" -o /dev/null -w '%{redirect_url}' \
  -d "csrf=$CSRF" --data-urlencode "name=The Winslow household" "$BASE/start/family")
L2=$(curl -s -b "$JAR" -c "$JAR" -o /dev/null -w '%{redirect_url}' \
  -d "csrf=$CSRF" --data-urlencode "name=The Winslow household" "$BASE/start/family")
[[ "$L1" == */f/* ]] && pass "first submit redirects to the family" || bad "first submit went to $L1"
[[ "$L2" == */f/* ]] && pass "second submit is not an error page" || bad "second submit went to $L2"
F1=${L1#*/f/}; F1=${F1%%\?*}
F2=${L2#*/f/}; F2=${F2%%\?*}
[ "$F1" = "$F2" ] && pass "both submits name the same family" || bad "two different families: $F1 vs $F2"

COUNT=$(docker exec "$DB_CONTAINER" psql -U postgres -tAc \
  "select count(*) from public.families f join auth.users u on u.id=f.created_by where u.email='$EMAIL'" | tr -d ' ')
[ "$COUNT" = "1" ] && pass "the database holds exactly one family ($COUNT)" || bad "families in database: $COUNT"
MEMBERS=$(docker exec "$DB_CONTAINER" psql -U postgres -tAc \
  "select count(*) from public.family_memberships m join auth.users u on u.id=m.user_id where u.email='$EMAIL' and m.role='owner'" | tr -d ' ')
[ "$MEMBERS" = "1" ] && pass "and exactly one owner membership" || bad "owner memberships: $MEMBERS"

echo "== the family page says what just happened, and offers the code =="
FAMPAGE=$(curl -s -b "$JAR" -c "$JAR" "$BASE/f/${F1}?notice=family-created")
g "$FAMPAGE" "Your family is set up" && pass "confirms the family was created" || bad "no confirmation sentence"
g "$FAMPAGE" "Get a pairing code" && pass "offers a pairing code" || bad "no way to obtain a code"

echo "== the code exists and looks like a code =="
# The POST redirects and hands the code over in a one-time cookie: following the redirect is
# what the browser does, and it is why a reload no longer re-issues.
CODEFORM=$(curl -sL -b "$JAR" -c "$JAR" -d "csrf=$CSRF" "$BASE/f/${F1}/pairing-code")
CODE8=$(sed -n 's/.*class="code">\([A-Z0-9]\{4\}-[A-Z0-9]\{4\}\)<.*/\1/p' <<<"$CODEFORM" | head -1)
[ -n "$CODE8" ] && pass "an 8-character code is displayed, grouped for typing ($(echo "$CODE8" | cut -c1-2)…)" || bad "no code in the response"
g "$CODEFORM" "Pairing code" && pass "labelled as a pairing code" || bad "code not labelled"
# The same code as a picture, from the route a real parent reaches — the unit tests
# render the panel directly and would not notice a route that stopped passing the code
# through. 37 = 29 modules of a version 3 symbol (31 bytes at level M) + 4 of quiet zone
# on each side; if a payload or an error-correction level ever changes, this is the line
# that says so.
g "$CODEFORM" 'viewBox="0 0 37 37"' && pass "drawn as a QR square beside the letters" || bad "no pairing square on the page"
g "$CODEFORM" '<path fill="#000000"' && pass "and the square has modules in it" || bad "the QR square is empty"


echo "== a reloaded code form replaces the code, rather than leaving two live =="
CODE_A=$(grep -o 'class="code">[A-Z0-9-]*' <<<"$CODEFORM" | head -1 | sed 's/.*>//')
SECOND=$(curl -sL -b "$JAR" -c "$JAR" -d "csrf=$CSRF" "$BASE/f/${F1}/pairing-code")
CODE_B=$(grep -o 'class="code">[A-Z0-9-]*' <<<"$SECOND" | head -1 | sed 's/.*>//')
[ -n "$CODE_A" ] && [ -n "$CODE_B" ] && pass "both requests returned a code" || bad "a request returned no code"
[ "$CODE_A" != "$CODE_B" ] && pass "the second request issues a different code" || bad "the same code came back twice"
g "$SECOND" "replaces this one" && pass "the page says asking again replaces the code" || bad "no replacement notice"
LIVE=$(docker exec "$DB_CONTAINER" psql -U postgres -tAc \
  "select count(*) from public.enrollment_sessions where family_id='$F1' and consumed_at is null and expires_at > now()" | tr -d ' ')
[ "$LIVE" = "1" ] && pass "exactly one live code remains ($LIVE)" || bad "live codes: $LIVE"

echo "== reloading the page no longer cancels the code just read out =="
# The code used to be rendered in the POST response, so a reload repeated the POST and
# issued a different code — silently cancelling the one on the way to the child's phone.
RELOAD=$(curl -s -b "$JAR" -c "$JAR" "$BASE/f/${F1}")
grep -q 'class="code"' <<<"$RELOAD" && bad "a plain reload showed another code" || pass "a reload shows no new code"
LIVE2=$(docker exec "$DB_CONTAINER" psql -U postgres -tAc \
  "select count(*) from public.enrollment_sessions where family_id='$F1' and consumed_at is null and expires_at > now()" | tr -d ' ')
[ "$LIVE2" = "1" ] && pass "the code from before the reload is still the only live one ($LIVE2)" || bad "live codes after reload: $LIVE2"

echo "== the other parent can be invited, and can join =="
# The invite POST redirects (Post-Redirect-Get): the link is rendered by the overview the
# redirect lands on, carried in a one-time cookie. Rendering it in the POST response meant
# a reload re-posted and issued a second invite — cancelling the one being copied.
INVHEAD=$(mktemp)
INVSTATUS=$(curl -s -o /dev/null -D "$INVHEAD" -w '%{http_code}' -b "$JAR" -c "$JAR" \
  -d "csrf=$CSRF" "$BASE/f/${F1}/invite")
[ "$INVSTATUS" = "303" ] && pass "creating an invite redirects (303)" || bad "invite POST returned $INVSTATUS"
INVLOC=$(sed -n 's/^[Ll]ocation: *//p' "$INVHEAD" | tr -d '\r' | head -1)
[ "$INVLOC" = "/f/${F1}" ] && pass "…to the family overview, with no token in the URL" || bad "invite redirect went to $INVLOC"
INVCOOKIE=$(sed -n 's/^[Ss]et-[Cc]ookie: *//p' "$INVHEAD" | tr -d '\r' | grep 'pd_invite_created' || true)
[ -n "$INVCOOKIE" ] && pass "the token is handed over in a cookie" || bad "no pd_invite_created cookie"
[[ "$INVCOOKIE" == *"HttpOnly"* ]] && pass "the invite cookie is HttpOnly" || bad "invite cookie readable by script"
rm -f "$INVHEAD"
INVPAGE=$(curl -s -b "$JAR" -c "$JAR" "$BASE/f/${F1}")
LINKFOUND=$(sed -n 's/.*class="invite">\([^<]*\)<.*/\1/p' <<<"$INVPAGE" | head -1)
[ -n "$LINKFOUND" ] && pass "an invite link is produced" || bad "no invite link in the page"
g "$INVPAGE" "send this to the other parent" && pass "the link says what to do with it" || bad "no instruction"
INVAGAIN=$(curl -s -b "$JAR" -c "$JAR" "$BASE/f/${F1}")
grep -q 'class="invite"' <<<"$INVAGAIN" && bad "a reload showed the invite link again" || pass "a reload shows no invite link (it was read once)"

# A second adult: new account, clicks the link, lands on the chooser with it filled in.
EMAIL2="doreen.coparent.$(date +%s)@example.com"
curl -s -o /dev/null -X POST "$API/auth/v1/admin/users" \
  -H "apikey: $SRK" -H "Authorization: Bearer $SRK" -H 'content-type: application/json' \
  -d "{\"email\":\"$EMAIL2\",\"email_confirm\":true}"
HASH2=$(curl -s -X POST "$API/auth/v1/admin/generate_link" \
  -H "apikey: $SRK" -H "Authorization: Bearer $SRK" -H 'content-type: application/json' \
  -d "{\"type\":\"magiclink\",\"email\":\"$EMAIL2\"}" |
  python3 -c 'import json,sys;print(json.load(sys.stdin).get("hashed_token",""))')
JAR2=$(mktemp)
curl -s -b "$JAR2" -c "$JAR2" -o /dev/null "$BASE/auth/callback?token_hash=$HASH2&type=magiclink"

TOKEN=${LINKFOUND##*/}
curl -s -b "$JAR2" -c "$JAR2" -o /dev/null "$BASE/join/${TOKEN}"
CHOSEN=$(curl -s -b "$JAR2" -c "$JAR2" "$BASE/start")
[ -n "$TOKEN" ] || bad "no invite token to carry (an empty pattern would match anything)"
g "$CHOSEN" "$TOKEN" && pass "clicking the link fills the join form for the second parent" || bad "the invite token was not carried through sign-in"

CSRF2=$(sed -n 's/.*name="csrf" value="\([^"]*\)".*/\1/p' <<<"$CHOSEN" | head -1)
JOINED=$(curl -s -b "$JAR2" -c "$JAR2" -o /dev/null -w '%{redirect_url}' \
  -d "csrf=$CSRF2" --data-urlencode "token=$TOKEN" "$BASE/start/join")
[[ "$JOINED" == *"/f/${F1}"* ]] && pass "the second parent lands in the same family" || bad "join redirected to $JOINED"

PARENTS=$(docker exec "$DB_CONTAINER" psql -U postgres -tAc \
  "select count(*) from public.family_memberships where family_id='$F1' and role in ('owner','parent') and status='active'" | tr -d ' ')
[ "$PARENTS" = "2" ] && pass "the family now has two active parents" || bad "active parents: $PARENTS"

# An invite link is also what a parent with a family of her own clicks — and /start sent
# her straight back to her own overview, so the link looked like it did nothing. It now
# asks, on a page whose button is a POST.
ASK=$(curl -s -b "$JAR2" -c "$JAR2" "$BASE/join/${TOKEN}")
g "$ASK" "Join this family" && pass "an existing parent is asked before an invite is accepted" || bad "no confirmation page for an existing parent"
g "$ASK" "name=\"token\"" && pass "…and the page carries the token forward" || bad "the ask page lost the token"
g "$ASK" "Start a new family" && bad "an existing parent was shown the first-run chooser" || pass "the ask page is not the first-run chooser"

REUSE=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR2" -c "$JAR2" \
  -d "csrf=$CSRF2" --data-urlencode "token=$TOKEN" "$BASE/start/join")
[ "$REUSE" = "400" ] && pass "a spent invite is refused with a page, not a stack trace" || bad "reused invite returned $REUSE"

# This script creates an account, a family and two members on every run, and nothing
# removed them: forty runs left forty households in the development database, which is
# both noise and a misleading "how many families exist" answer. Remove what this run made.
# PD_KEEP_TEST_DATA=1 leaves it in place for debugging.
if [ "${PD_KEEP_TEST_DATA:-0}" != "1" ] && command -v docker >/dev/null 2>&1; then
  docker exec supabase_db_phone-diary psql -U postgres -q -c "
    do \$\$
    declare r record; ids uuid[];
    begin
      select array_agg(distinct m.family_id) into ids
      from public.family_memberships m join auth.users u on u.id = m.user_id
      where u.email in ('$EMAIL', '${EMAIL2:-}');
      if ids is not null then
        for r in select table_name from information_schema.columns
                 where table_schema='public' and column_name='family_id' loop
          begin
            execute format('delete from public.%I where family_id = any(\$1)', r.table_name) using ids;
          exception when others then null;
          end;
        end loop;
        delete from public.families where id = any(ids);
      end if;
      delete from public.users where id in (select id from auth.users where email in ('$EMAIL', '${EMAIL2:-}'));
      delete from auth.users where email in ('$EMAIL', '${EMAIL2:-}');
    end \$\$;" >/dev/null 2>&1 || true
fi

echo
[ "$fail" = "0" ] && echo "FIRST RUN OK" || echo "FIRST RUN FAILED"
exit "$fail"
