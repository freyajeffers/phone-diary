#!/usr/bin/env bash
# Ask notify-push to wake the phones that have a command waiting.
#
# This is the one-minute tick that used to be a `pg_cron` job calling `pg_net` with a
# service-role key read out of Vault. KB-S0-1A3 removed that: a key that bypasses every
# policy in the schema does not belong in a table inside it. The host holds
# `NOTIFY_PUSH_WEBHOOK_SECRET`, which opens exactly one endpoint — notify-push — and that
# endpoint can only send a content-free "sync now".
#
# The request body is empty on purpose: notify-push asks `job_push_due_v1` what is due, and a
# caller-supplied list could only ever narrow that set. An unset secret is a refusal here
# rather than an unauthenticated call, so a misconfigured timer fails loudly in the journal.
set -euo pipefail

: "${PD_SUPABASE_URL:?PD_SUPABASE_URL is required (see deploy/systemd/README.md)}"
: "${NOTIFY_PUSH_WEBHOOK_SECRET:?NOTIFY_PUSH_WEBHOOK_SECRET is required (see deploy/systemd/README.md)}"

url="${PD_SUPABASE_URL%/}/functions/v1/notify-push"

# --fail-with-body so a 401/500 from the function is a failed unit rather than a silent 200.
# --max-time keeps a hung function from holding the oneshot for the whole StartTimeout.
exec curl --silent --show-error --fail-with-body \
  --max-time 15 \
  --request POST \
  --header 'content-type: application/json' \
  --header "Authorization: Bearer ${NOTIFY_PUSH_WEBHOOK_SECRET}" \
  --data '{}' \
  "$url"
