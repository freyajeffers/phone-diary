#!/usr/bin/env bash
# Opening a magic link the way a parent does.
#
# The emailed link is a GET, and this portal refuses to spend a token on a GET: mail
# clients and link scanners fetch a link before the parent does, so a sign-in that happens
# on the first fetch happens for the scanner. The link therefore renders a page with one
# button, and the button posts the token back. Two requests, and the harness has to make
# both or it is testing an address nobody signs in through.
#
#   pay_magic_link BASE JAR TOKEN_HASH  -> "<status> <redirect target>" of the POST
#
# The token is read out of the page rather than out of the cookie jar on purpose: the CSRF
# cookie is HttpOnly, and the form value is the same value the browser would submit.
pay_magic_link() {
  local base=$1 jar=$2 hash=$3 page csrf
  page=$(curl -s -b "$jar" -c "$jar" "$base/auth/callback?token_hash=$hash&type=magiclink")
  csrf=$(sed -n 's/.*name="csrf" value="\([^"]*\)".*/\1/p' <<<"$page" | head -1)
  if [ -z "$csrf" ]; then
    # A 0 status is not a status any HTTP response returns: it says the confirmation page
    # did not render, which is a different fault from the POST being refused.
    printf '0 %s\n' "no-confirmation-page"
    return 0
  fi
  curl -s -b "$jar" -c "$jar" -o /dev/null -w '%{http_code} %{redirect_url}' \
    --data-urlencode "csrf=$csrf" --data-urlencode "token_hash=$hash" -d "type=magiclink" \
    "$base/auth/callback"
}
