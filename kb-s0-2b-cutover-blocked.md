# KB-S0-2B / Packet 30 — cutover blocked

**Decision:** Do not set `ENFORCE_ENVELOPE_V2_ONLY=true`.

## Preconditions

- **Fleet audit:** PASS only for the local Supabase registry's empty fleet (0 active enrolled devices, 0 capable devices). Hosted/production was not queried, so production readiness remains unverified.
- **Dependency memo:** **BLOCKED**, not GO. The four declared S0-4A dependency cards remain live `todo` rather than `done`; at least one upstream dependency is still `running` and other parents remain unsatisfied. See `kb-s0-4a-dependency-memo.md` from parent task `t_c7f38d2f`.

The failed dependency precondition means this task made **no sign-policy change** and wrote no cutover record. The effective source still reads `ENFORCE_ENVELOPE_V2_ONLY` from the deployment environment in `supabase/functions/sign-policy/index.ts:161`.

## Required before retry

1. Reconcile and close the declared S0-4A dependency cards and their unsatisfied parents.
2. Run the fleet readiness query against the authorized hosted/production registry and preserve the returned evidence.
3. Proceed only after the dependency verdict is **GO** and hosted fleet readiness confirms 100% `envelope_v2=true`.

## Rollback and activation notes

Once authorized, rollback is the single inverse change: set `ENFORCE_ENVELOPE_V2_ONLY=false` (or remove the deployment variable so the comparison evaluates false). The flag is read from `Deno.env` when each request is handled; changing the deployed environment requires the platform's sign-policy function redeploy/reload for running instances to receive the new value. No reload/restart was performed by this blocked task.
