#!/usr/bin/env bash
# The RPC catalog must list the four closed parent reads the portal calls.
#
# These were added after the catalog was written; without a check the next
# read-only RPC can be shipped while the documentation still omits it.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
fail=0

for rpc in rpc_call_log_v1 rpc_sms_threads_v1 rpc_sms_messages_v1 rpc_file_inventory_v1; do
  if grep -Fq "| \`$rpc(" "$root/docs/03-backend-api.md"; then
    echo "ok   - catalog lists $rpc"
  else
    echo "FAIL - catalog omits $rpc" >&2
    fail=1
  fi
  if grep -RqE "create (or replace )?function public\.${rpc}\(" "$root/supabase/migrations"; then
    echo "ok   - migration defines $rpc"
  else
    echo "FAIL - no migration defines $rpc" >&2
    fail=1
  fi
done

echo
if [[ $fail -eq 0 ]]; then echo "RPC CATALOG: PASS"; else echo "RPC CATALOG: FAIL" >&2; fi
exit "$fail"
