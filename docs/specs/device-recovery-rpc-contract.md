# Existing-device recovery: RPC contract

Status: implemented in `supabase/migrations/20261221210000_s0_4a4_recovery_parent_auth_hardening.sql`,
proven by `supabase/tests/85_recovery_parent_auth.sql` (61 assertions) and
`supabase/tests/71_existing_device_recovery.sql` (21 assertions).

Recovery is **continuity**, not pairing. A parent names one existing device; the phone
that already belongs to that device row presents the code and its unchanged `install_id`;
the server re-binds only the session and key material. The device row, its family, its
`install_id`, its policy, its policy revisions and its acknowledgements are never deleted,
replaced or rewritten.

---

## 1. Issue or re-display a code (parent session)

```
POST /rest/v1/rpc/rpc_create_device_recovery_code_v1
authorization: Bearer <parent session>
content-type: application/json

{
  "p_family": "<family uuid>",
  "p_device": "<device uuid>",
  "p_minutes": 15,          -- optional, default 15, clamped contract: 5..60
  "p_replace": false       -- optional, default false
}
```

Refused unless: the session's `auth.role()` is `authenticated`, the account is not
anonymous, and the caller is `owner` or `parent` of `p_family`. `service_role` has no
execute grant at all; neither does `anon`.

Success (`jsonb`):

```json
{
  "code": "ABCD2345",              "recovery_id": "<uuid>",
  "expires_at": "2026-12-21T21:15:00Z", "seconds_remaining": 900,
  "family_id": "<uuid>",            "device_id": "<uuid>",
  "model": "SM-F741U",              "nickname": "Freya phone",
  "reused": false
}
```

`reused: true` means a still-valid code existed and the same code was returned (with the
remaining TTL and an incremented `reused_count`); no new row was created and
`REUSE_DEVICE_RECOVERY_CODE` was audited. `p_replace: true` revokes the previous code
(`REVOKE_DEVICE_RECOVERY_CODE`, reason `superseded`), links it through `superseded_by`,
mints a new one and audits `CREATE_DEVICE_RECOVERY_CODE`.

Errors: `PT401 UNAUTHENTICATED` (no session), `PT403 FORBIDDEN` (anonymous session),
`PT404 NOT_FOUND` (not a member, or the device is not in that family),
`PT400 VALIDATION_FAILED` (minutes out of range), `PT409 CONFLICT_STATE` (device is
`revoked`/`wiped`).

## 2. Revoke without issuing (parent session)

```
POST /rest/v1/rpc/rpc_revoke_device_recovery_code_v1
{ "p_family": "<uuid>", "p_device": "<uuid>", "p_reason": "parent asked to revoke" }
```

Returns `{ "device_id": "...", "family_id": "...", "revoked": 1, "recovery_ids": ["..."] }`.
Every live code for that device is revoked with the reason, one audit entry each. The same
session rules as §1 apply.

## 3. Consume (device session)

```
POST /rest/v1/rpc/rpc_consume_device_recovery_v2
authorization: Bearer <device session: a freshly signed-in anonymous account is fine>
{
  "p_code": "ABCD2345",
  "p_nickname": "Freya phone",
  "p_public_key_pem": "-----BEGIN PUBLIC KEY-----\n...",
  "p_key_fingerprint": "<sha256 of the key, >= 16 chars>",
  "p_install_id": "<this installation's stable id, >= 8 chars>"
}
```

Unlike v1, **this never raises for an unusable code**; it returns an envelope so the
refusal can be committed to the audit chain:

```json
{ "ok": false, "code": "CROSS_FAMILY_INSTALL_ID", "reason": "cross_family_install_id" }
```

`code` is the stable token to switch on (uppercased `reason`); `reason` is a sentence-free
machine token for now. The complete set:

| `code` | meaning | audited |
|---|---|---|
| `UNAUTHENTICATED` | no authenticated session | no (no family to attribute it to) |
| `VALIDATION_FAILED` | missing/short code, nickname, key, fingerprint or install id | yes |
| `UNKNOWN_CODE` | the code was never issued here | no (no row exists for that hash) |
| `REVOKED` / `SUPERSEDED` | a parent revoked it, or a newer code replaced it | yes |
| `CONSUMED` | already spent | yes |
| `EXPIRED` | past `expires_at` | yes |
| `DEVICE_MISSING` | the bound device row no longer exists or moved family | yes |
| `INSTALL_ID_MISSING` | the device row has no `install_id` to match | yes |
| `INSTALL_ID_MISMATCH` | the presented `install_id` is not the bound device's | yes |
| `CROSS_FAMILY_INSTALL_ID` | it belongs to a device in another family | yes |
| `AMBIGUOUS_INSTALL_ID` | it names more than one device | yes |
| `KEY_CONFLICT` | the fingerprint is already another device's in this family | yes |
| `CALLER_ALREADY_BOUND` | the session already owns a different device row | yes |

Success:

```json
{ "ok": true, "recovered": true,
  "device_id": "<uuid>", "family_id": "<uuid>", "family_name": "Jeffers Household",
  "enrollment_state": "active", "policy_state": "active", "policy_revision": 2,
  "recovery_id": "<uuid>" }
```

What the successful call changes on the device row `UPDATE`: `user_id`, `nickname`,
`nickname_set_by`, `public_key_pem`, `key_fingerprint`, `enrollment_state = 'active'`,
`revoked_at`, `revoked_by`. Everything else, including `id`, `family_id`, `install_id`,
`child_profile_id`, `policy_state` and `last_policy_revision`, is left as it was. No row is
inserted or deleted, and no policy, revision or acknowledgement is written.

`rpc_consume_device_recovery_v1(p_code, p_nickname, p_public_key_pem, p_key_fingerprint,
p_install_id)` is unchanged and still raises (`PT404`/`PT410`/`PT409`); it exists for
phones that have not updated. New clients should use v2.

## 4. Audit entries

All in the family chain (`audit_log`), verified by `verify_audit_chain(family)`:

| action | actor | `target_id` | `detail` |
|---|---|---|---|
| `CREATE_DEVICE_RECOVERY_CODE` | parent (`user`) | device | `recovery_id`, `expires_at`, `minutes`, `replaced` |
| `REUSE_DEVICE_RECOVERY_CODE` | parent (`user`) | device | `recovery_id`, `expires_at`, `seconds_remaining` |
| `REVOKE_DEVICE_RECOVERY_CODE` | parent (`user`) | device | `recovery_id`, `reason` (`superseded`/`expired`/parent text) |
| `RECOVER_DEVICE` | device session (`device`) | device | `recovery_id`, `install_id` |
| `RECOVER_DEVICE_REJECTED` | device session (`device`) | device | `recovery_id`, `reason`, `install_id` |

## 5. What recovery is not

- Not first-time pairing: the code is bound to one `device_id`/`family_id` and cannot
  enrol a new device or another family's device.
- Not re-pairing: the phone's local stores (diary, usage, policy, acks, pause, bonus,
  receipts) survive; `EnrollmentService.recover` never runs the pairing wipe.
- Not transfer/reset: a reset is the separate `reset_device` command, prepared and
  co-signed through `rpc_prepare_destructive_action_v1`, and it clears the *phone's*
  local state. It keeps the server row too.
