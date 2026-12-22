# Backend API: conventions, RPC catalog, policy, ingest, reports

> Part of the Phone Diary specification. Index: [README](../README.md) · §13.5, §13.6, §13.7, §13.8, §13.9

### 13.5 API conventions

- Base path is `/rest/v1`. RPC names carry a version suffix (`rpc_ingest_events_v1`); a breaking change ships a new name, never a mutated one.
- All timestamps are RFC 3339 UTC with `Z`; local dates are separate `date` fields with an explicit `timezone`.
- Requests and responses are JSON except ingest batches, which accept `application/x-ndjson` for streaming.
- Mutations take `p_idempotency_key`; replaying a key with a different body raises `PT409`.
- Pagination is keyset: `?order=observed_at.desc&observed_at=lt.<timestamp>&limit=50`. PostgREST reports the range in `Content-Range`; `offset` is not used on large tables.
- Filtering is bounded by what a view exposes; an unknown column is rejected by PostgREST rather than silently ignored.
- Concurrency is explicit: mutating RPCs take `p_expected_revision`; a mismatch raises `PT412 STALE_REVISION`.
- Rate limits are enforced in SQL (`rate_limits` plus `consume()`), because PostgREST has no per-route limiter. The function raises SQLSTATE `PT429`, which PostgREST maps to HTTP 429.
- Errors use the PostgREST shape `{code, message, details, hint}`; `code` is the stable contract and `message` is never surfaced raw to a user.
- The portal and host services set `X-Request-Id`; PostgREST does not, so RPCs accept `p_request_id` where correlation matters.
- Batch responses are per-item: `{"accepted": [...], "rejected": [{"index": 7, "code": "SCHEMA_INVALID"}]}`. A partial success is never reported as a total failure.

Error codes are a closed set: `UNAUTHENTICATED`, `FORBIDDEN`, `NOT_FOUND`, `VALIDATION_FAILED`, `POLICY_CONFLICT`, `STALE_REVISION`, `IDEMPOTENCY_MISMATCH`, `RATE_LIMITED`, `QUOTA_EXCEEDED`, `CONSENT_REQUIRED`, `DEVICE_REVOKED`, `SCHEMA_UNSUPPORTED`, `CONFLICT_STATE`, `INTERNAL`.

### 13.6 Endpoint contracts

The tables below describe the logical API surface. Mechanism mapping:

| Surface | Mechanism | Endpoint |
|---|---|---|
| Read models (lists, detail, reports) | PostgREST views | `GET /rest/v1/<view>` |
| Every mutation (enroll, ingest, policy, commands, export, delete) | RPC | `POST /rest/v1/rpc/<name>` |
| Signed policy bytes | Edge Function | `POST /functions/v1/sign-policy` |
| Push wake-ups | Edge Function | `POST /functions/v1/notify-push` (UnifiedPush, service-role only) |
| Device attestation | Portal host, then SQL at enrollment | `POST /attest/challenge` + `POST /attest` verify the chain (§19.3); `rpc_enroll_device_v1` accepts the signed verdict |
| Media and exports | Storage signed URL | short-lived URL |

The canonical Edge Function route registry is `supabase/functions/routes.json`. Each
function owns a complete route prefix under `/functions/v1`; `tools/verify-edge-function-routes.mjs`
rejects duplicate or string-prefix overlaps (including `/notify` versus `/notify-push`).
There are no compatibility aliases: callers must use the registered prefixes.

Clients hold **no** INSERT/UPDATE/DELETE grant on tenant tables. Reads go through views, writes go through RPC, and the grant surface is the function list.

#### Attestation endpoints (portal host)

Two unauthenticated, rate-limited endpoints on the portal. A phone has no account before it
enrolls, so neither can require one; what replaces authentication is the challenge, which
the server mints and the device's attestation key is created with.

| Endpoint | Body | Answer |
|---|---|---|
| `POST /attest/challenge` | `{}` | `{challenge, challenge_token, expires_at}` — 32 random bytes, token valid 10 minutes and single use |
| `POST /attest` | `{challenge_token, chain[], app_version}` | `{token, security_level, verified_boot_state, device_locked, expires_at}` on success; `422 {error, reasons[]}` on a refused chain |

`POST /attest` also answers `409 {error: "challenge_replayed"}` when the challenge token has
already been spent, `413 {error: "payload_too_large", max_bytes}` when the body exceeds 16 KiB
(the cap is enforced while streaming, so a request without `Content-Length` is caught too),
`503 {error: "attestation_store_unavailable"}` when the single-use ledger cannot be reached,
and `503 {error: "attestation_not_configured"}` when the secret or the signer pin is missing.

`token` is `pda1.<base64url payload>.<base64url HMAC-SHA256>` signed with
`PORTAL_ATTESTATION_SECRET`; the same secret is set on the database as
the `attestation_secret` row in `public.host_secrets` (read only inside definer helpers), which is what lets `rpc_enroll_device_v1` check it with
`extensions.hmac`. The payload carries `lvl`, `boot`, `app`, `ver`, `ch`, `exp`, plus `kfp`
(SHA-256 of the attested key's SubjectPublicKeyInfo) and `jti` (single use). With no secret
configured the endpoints answer `503 attestation_not_configured` rather than minting a token
nothing could verify; with no `PORTAL_ATTESTATION_SIGNER_SHA256` pinned they answer the same,
because an attestation that does not name our signing certificate attests some other app.

Configuration for the verifier:

| Variable | Meaning |
|---|---|
| `PORTAL_ATTESTATION_SECRET` | HMAC key for `pdc1`/`pda1`; same value as `host_secrets.attestation_secret` |
| `PORTAL_ATTESTATION_SIGNER_SHA256` | Comma-separated SHA-256 digests of the release signing certificate(s): hex, `AA:BB:..` or base64url. Unset means "cannot verify" |
| `PORTAL_ATTESTATION_EXTRA_ROOTS` | Extra PEM anchors for a private fleet; Google's two roots are always trusted and cannot be removed |
| `PORTAL_ATTESTATION_CRL_URL` | Override for Google's revocation list (default `https://android.googleapis.com/attestation/status`) |
| `PORTAL_ATTESTATION_STORE_URL` | PostgREST base for the single-use ledger (default `SUPABASE_URL`) |

#### RPC catalog

Every function is `security definer`, pins `search_path`, is revoked from `public`/`anon`, and is granted only to the intended role — with one deliberate exception, the challenge burn, which an unenrolled phone has to reach with the anon key.

| Function | Caller | Purpose |
|---|---|---|
| `rpc_create_family_v1(name)` | parent | create family + owner membership + audit |
| `rpc_invite_member_v1(family_id, email, role)` | owner/parent | create invite token hash, send email |
| `rpc_accept_invite_v1(token)` | invitee | verify email match, join family |
| `rpc_remove_member_v1(family_id, user_id)` | owner / self | end membership |
| `rpc_rename_device_v1(device_id, nickname)` | owner/parent | rename device |
| `rpc_create_enrollment_v1(family_id, ttl_seconds)` | owner/parent | one-time code + QR payload |
| `rpc_revoke_device_v1(device_id)` | owner/parent | revoke, invalidate commands |
| `rpc_save_policy_draft_v1(device_id, body)` | owner/parent | store draft, return revision |
| `rpc_validate_policy_v1(device_id, body)` | owner/parent | structural and semantic issues |
| `rpc_policy_canonical_v1(device_id, body)` | owner/parent | canonical JSON + SHA-256 for signing |
| `rpc_publish_policy_v1(device_id, expected_revision, body, signature, key_id)` | owner/parent | atomic publish of a v1 envelope (signature over the body text) |
| `rpc_publish_policy_v2(device_id, expected_revision, body, signature, key_id, envelope_version, signed_payload)` | owner/parent | atomic publish of a v2 envelope; refuses a payload whose bound fields disagree with the row (§13.7) |
| `rpc_publish_policy_v3(device_id, expected_revision, body, signature, key_id, envelope_version, signed_payload, parent_cosignature)` | owner/parent | v1 or v2 plus the other parent's co-signature, which is stored on the revision and returned by `rpc_fetch_policy_v1` (§13.7.1) |
| `rpc_register_parent_key_v1(family_id, public_key_pem, scheme, rp_id, credential_id_b64url, label)` | owner/parent | register a custody key; the fingerprint is computed from the PEM, never accepted from the caller |
| `rpc_list_parent_keys_v1(family_id)` | family member | the household's keys, the holder count, and `split_custody_latched` (the enforced predicate) |
| `rpc_set_parent_key_status_v1(family_id, parent_key_id, status)` | owner/parent | retire or revoke one key; one-way, and refused for the last two holders of a latched household |
| `rpc_parent_key_v1(family_id, parent_key_id)` | owner/parent | the *active* key a co-signature names — the only key material `sign-policy` will verify against |
| `rpc_prepare_unenroll_v1(device_id, command_id, kind, ttl_seconds, expires_at?)` | owner/parent | the unenrollment canonical, its sha256 and `challenge_b64url`; a caller-named `expires_at` is clamped to the requested lifetime so a hardware key can sign the same bytes twice |
| `rpc_prepare_destructive_action_v1(family_id, action, target_device?, ttl_seconds?)` | owner/parent | prepare a `delete_family` or `reset_device` action and return the canonical a parent signs |
| `rpc_action_challenge_v1(challenge_id)` | owner/parent | the prepared action, its canonical and whether it is expired, consumed or already co-signed |
| `rpc_record_action_cosignature_v1(challenge_id, parent_key_id, scheme, signature_b64, authenticator_data?, client_data_json?)` | owner/parent | record a verified co-signature against one prepared action |
| `rpc_signing_context_v1(device_id)` | owner/parent | what sign-policy may know before it signs: family, active key, current revision, `envelope_v2` capability, custody latch |
| `rpc_issue_command_v1(device_id, kind, payload, ttl_seconds)` | owner/parent | pause, bonus, data request |
| `rpc_cancel_command_v1(command_id)` | issuer | cancel while queued |
| `rpc_request_export_v1(scope, format)` | owner/parent | queue export job |
| `rpc_request_deletion_v1(scope, target_id)` | owner | queue deletion job |
| `rpc_ack_alert_v1(alert_id)` | owner/parent | acknowledge a silence alert (idempotent, audited) |
| `rpc_attestation_challenge_burn_v1(jti, expires_at)` | anonymous device (`anon`) | spend an attestation challenge once; `true` on first use, `false` on a replay |
| `rpc_enroll_device_v1(code, nickname, public_key_pem, key_fingerprint, install_id, attestation_token)` | anonymous device | bind `auth.uid()` to a device row; records the attested security level and attested key when a portal verdict is supplied, and spends that verdict's `jti` (`PT409` on a replay) |
| `rpc_heartbeat_v1(state)` | device | last-seen, capabilities, policy state |
| `rpc_update_device_info_v1(info)` | device | bounded device metadata — identity, Device Owner evidence, the form-factor snapshot; a timezone the tzdata does not know is dropped, and `attestation_posture` is written from the recorded verdict, never from the request |
| `rpc_report_enforcement_decisions_v1(rows)` | device | ≤50 decisions per batch under a per-device hourly budget; `source` must be `device`, because `server` is the word the server's own rows carry |
| `rpc_register_breakglass_seed_v1(seed)` | device | one seed per enrollment (a `BEFORE UPDATE` guard, `ENABLE ALWAYS`; the row cannot be deleted or truncated either); re-registering under the same device key is a rotation and needs both custody keys |
| `rpc_revoke_breakglass_seed_v1(device, reason)` | owner/parent | retire a seed without deleting it: marks `revoked_at`/`revoked_reason` once, audits `BREAKGLASS_SEED_REVOKED`, and a revoked seed can no longer derive codes (`PT409`) |
| `rpc_derive_breakglass_code_v1(device, scope)` | owner (any scope), parent (except `unenroll`) | TOTP for one scope; `unenroll` needs a still-enrolled phone (`PT409`) and, once the household holds two custody keys, the second one (`PT403`); a revoked seed is refused (`PT409`) |
| `rpc_sync_v1(envelope, idempotency_key)` | device | batched events, usage, acks, and media manifest in one call; returns policy and commands (§16) |
| `rpc_ingest_events_v1(batch)` | device | validate + idempotent insert ≤500, refused with `PT429` past 2,000 events in a rolling hour |
| `rpc_ingest_usage_v1(batch)` | device | upsert ≤200 buckets |
| `rpc_call_log_v1(device_id, limit, offset)` | owner/parent | audited paginated call metadata; limit 1..500, offset ≥0; raw numbers are never returned, only a redacted peer or peer hash; appends `READ_SENSITIVE_DATA` in the `calls` category |
| `rpc_sms_threads_v1(device_id, limit, offset)` | owner/parent | audited thread aggregation/pagination; uncaptured bodies are metadata-only; appends `READ_SENSITIVE_DATA` in the `sms` category |
| `rpc_sms_messages_v1(device_id, peer, limit, offset)` | owner/parent | audited chronological messages for one peer; limit/offset bounds as above; metadata-only body indicator; appends `READ_SENSITIVE_DATA` in the `sms` category |
| `rpc_file_inventory_v1(device_id, path, limit, offset)` | owner/parent | audited paginated file-inventory metadata for one device; `path` restricts by relative-path prefix, limit is clamped to 1..200 (default 50), offset ≥0; appends `READ_SENSITIVE_DATA` in the `files` category with the call params |
| `rpc_create_device_recovery_code_v1(family_id, device_id, minutes, replace)` | owner/parent session (never `service_role`, never an anonymous device session) | issue or re-display one code bound to an existing device; a repeat returns the same unconsumed code with `seconds_remaining`, `replace` revokes and supersedes it first; audits `CREATE_DEVICE_RECOVERY_CODE` / `REUSE_DEVICE_RECOVERY_CODE` / `REVOKE_DEVICE_RECOVERY_CODE` |
| `rpc_revoke_device_recovery_code_v1(family_id, device_id, reason)` | owner/parent session | revoke every live code for one device without issuing another; one audit entry per code |
| `rpc_consume_device_recovery_v2(code, nickname, public_key_pem, key_fingerprint, install_id)` | device | consume a device-bound code and re-bind the caller to that exact device; returns `{ok:false, code, reason}` instead of raising so refusals are audited (`RECOVER_DEVICE_REJECTED`); preserves the row, policy, policy history and acknowledgements. Full contract: `docs/specs/device-recovery-rpc-contract.md` |
| `rpc_verify_device_identity_v1(install_id, device_id, family_id?)` | device | answer whether the caller's remembered device still exists, before any re-pair: `{known, state, device_id, family_id, family_name, bound_to_caller, policy_state, policy_revision}` with `state` one of `active`, `revoked`, `wiped`, `family_mismatch`, `unknown`. Read-only — adopts, re-binds and writes nothing, returns no key, token or policy, and names a row only when both identifiers match it. Needs an authenticated session, not an active device binding (§15.2c of `docs/07-android-and-sync.md`) |
| `rpc_fetch_policy_v1()` | device | signed envelope at current revision |
| `rpc_ack_policy_v1(revision, result, reason_code)` | device | record apply/reject |
| `rpc_fetch_commands_v1()` | device | pending, non-expired commands |
| `rpc_ack_command_v1(command_id, state, rejection_code)` | device | command state transition |
| `job_run_v1(retention \| heartbeats \| storage \| liveness \| flush_push)` | `pg_cron` | the cron entry point: runs one scheduled job and records the run (and its failure) in `job_runs` |
| `job_retention_v1()`, `job_offload_expired_v1()`, `job_offload_excess_v1()` | `pg_cron` | retention: age windows, then the per-device row budget |
| `job_check_device_heartbeats_v1()` | `pg_cron` | open/resolve `DEVICE_SILENT` alerts for phones quiet past the threshold |
| `job_storage_circuit_breaker_v1()` | `pg_cron` | watch `pg_database_size` at 75/85/95% and shed archived history under pressure |
| `job_check_job_liveness_v1()` | `pg_cron` | alert when a scheduled job is three cadences past its last success |

`rpc_validate_policy_v1` validates the additive `device_owner.auto_update.release_gate` block (mode `parent_pinned`, lowercase SHA-256 digests, positive platform `versionCode`, UTC `expires_at`, optional `git_tag`/`rekor_log_index`, and no unknown fields) through `policy_device_owner_issues`; a bare boolean `auto_update` remains valid. The same contract now states the `device_owner.split_custody` block the phone reads (`latched` and `parent_keys` of `parent_key_id`/`scheme`/`public_key_pem`/`rp_id`).

Function rules:

1. First statement resolves the caller: `auth.uid()` must map to an active membership or an active device; otherwise raise `PT403`.
2. Mutations take `p_idempotency_key text` and check `idempotency_keys` inside the same transaction.
3. Success returns `jsonb` with explicit fields; failure raises a SQLSTATE from the closed set in §13.5.
4. A function never trusts a `family_id` or `device_id` argument without re-deriving the caller's scope.
5. Device functions additionally require `auth.jwt()->>'is_anonymous' = 'true'` and an active `devices` row for `auth.uid()`.

#### Auth and session

| Method | Path | Notes |
|---|---|---|
| `POST` | `/v1/auth/session` | exchanges OIDC code, sets session cookie, returns principal |
| `POST` | `/v1/auth/refresh` | rotates refresh token; reuse detection revokes the family of tokens |
| `POST` | `/v1/auth/logout` | revokes current session |
| `GET` | `/v1/auth/sessions` | lists active sessions with device/last-seen |
| `DELETE` | `/v1/auth/sessions/{id}` | revokes one session |
| `POST` | `/v1/auth/step-up` | fresh MFA, returns short-lived step-up claim |

```json
// GET /v1/me
{
  "user": {"id": "...", "display_name": "Freya", "timezone": "America/Los_Angeles"},
  "families": [
    {"id": "...", "name": "Jeffers", "role": "owner", "device_count": 2}
  ],
  "step_up_valid_until": "2026-11-21T23:05:00Z"
}
```

#### Families and members

| Method | Path | Body / notes |
|---|---|---|
| `POST` | `/v1/families` | `{name}`; creator becomes owner |
| `GET` | `/v1/families/{id}` | summary with device and member counts |
| `PATCH` | `/v1/families/{id}` | `{name}`; owner only |
| `GET` | `/v1/families/{id}/members` | members with roles and status |
| `POST` | `/v1/families/{id}/invites` | `{email, role}`; sends email, returns invite id and expiry |
| `POST` | `/v1/invites/{token}/accept` | accepts; requires matching verified email |
| `DELETE` | `/v1/families/{id}/members/{userId}` | owner, or self-removal |
| `POST` | `/v1/families/{id}/transfer-ownership` | `{target_user_id}`; step-up required |

#### Devices and enrollment

| Method | Path | Body / notes |
|---|---|---|
| `POST` | `/v1/enrollment-sessions` | `{expires_in_seconds}`; returns code, QR payload, expiry |
| `POST` | `/v1/enrollment-sessions/{id}/complete` | device public key, model, os, app version |
| `GET` | `/v1/devices` | family-scoped list with health |
| `GET` | `/v1/devices/{id}` | detail incl. capabilities and policy state |
| `PATCH` | `/v1/devices/{id}` | `{nickname}` |
| `POST` | `/v1/devices/{id}/revoke` | step-up for revoke-all scope |
| `GET` | `/v1/devices/{id}/capabilities` | last reported permission/consent state |

```json
// POST /v1/enrollment-sessions  -> 201
{
  "id": "es_...",
  "code": "K7QP-2M4X",
  "qr_payload": "phonediary://enroll?session=es_...&code=K7QP-2M4X",
  "expires_at": "2026-11-21T23:15:00Z",
  "created_by": "user_..."
}
```

#### Policy

| Method | Path | Body / notes |
|---|---|---|
| `GET` | `/v1/devices/{id}/policy` | current draft and published revision metadata |
| `PUT` | `/v1/devices/{id}/policy/draft` | full rule tree; validates without publishing |
| `POST` | `/v1/devices/{id}/policy/validate` | returns errors, warnings, and conflicts |
| `POST` | `/v1/devices/{id}/policy/preview` | returns computed schedule/budget effects for a date range |
| `POST` | `/v1/devices/{id}/policy/publish` | requires `If-Match: revision`; signs and fans out |
| `GET` | `/v1/devices/{id}/policy/revisions` | revision history with ack state |
| `GET` | `/v1/devices/{id}/policy` (device auth) | returns the signed envelope for the device |
| `POST` | `/v1/devices/{id}/policy/ack` | `{revision, result, reason_code}` |

Validation errors are structured so the editor can point at a field:

```json
{
  "error": {
    "code": "VALIDATION_FAILED",
    "request_id": "req_...",
    "retryable": false,
    "details": {
      "issues": [
        {"path": "rules.schedules[1].end_local", "code": "OVERLAP", "message": "Overlaps schedule[0] on Mon-Fri", "severity": "error"},
        {"path": "rules.apps[3].daily_budget_seconds", "code": "SUSPICIOUSLY_LOW", "message": "Under 5 minutes", "severity": "warning"}
      ],
      "conflicts": [{"rule_ids": ["sch_1", "sch_2"], "resolution": "priority:sch_1"}]
    }
  }
}
```

#### Commands

| Method | Path | Body / notes |
|---|---|---|
| `POST` | `/v1/devices/{id}/commands` | `{kind, payload, ttl_seconds}`; returns command id and expiry |
| `GET` | `/v1/devices/{id}/commands?state=queued` | device auth; pending, non-expired commands |
| `POST` | `/v1/commands/{id}/ack` | `{state, rejection_code}` |
| `POST` | `/v1/commands/{id}/cancel` | issuer, only while queued/delivered |

#### Ingest

| Method | Path | Body / notes |
|---|---|---|
| `POST` | `/v1/devices/{id}/events:batch` | NDJSON or JSON array; ≤500 events or 1 MB |
| `POST` | `/v1/devices/{id}/usage:batch` | ≤200 buckets |
| `POST` | `/v1/devices/{id}/heartbeat` | minimal health payload, cheap and frequent |

#### Reports, exports, deletion, audit

| Method | Path | Notes |
|---|---|---|
| `GET` | `/v1/families/{id}/reports/daily?from=&to=&device_id=` | ≤92-day range |
| `GET` | `/v1/devices/{id}/usage?from=&to=&granularity=day\|hour` | completeness included |
| `GET` | `/v1/families/{id}/audit?from=&to=&action=` | family-visible actions |
| `POST` | `/v1/families/{id}/exports` | `{scope, format}`; async |
| `GET` | `/v1/exports/{id}` | state, size, checksum, expiry |
| `GET` | `/v1/exports/{id}/download` | short-lived signed URL, step-up for Class C/D |
| `POST` | `/v1/families/{id}/deletion` | `{scope, target_id}`; step-up |
| `GET` | `/v1/deletion/{id}` | job state and non-content counts |

### 13.7 Policy publishing workflow

```text
draft (editable)
  -> validate (structural + semantic)
  -> preview (computed effects, conflicts)
  -> publish (If-Match revision)
      -> canonicalize + hash
      -> sign with active server key
      -> insert revision N (immutable)
      -> update policy.current_revision
      -> enqueue fanout job
      -> audit PUBLISH_POLICY
  -> fanout (push wake-up + poll fallback)
  -> device fetch / apply / ack
  -> ack recorded; policy_state updated
```

#### Validation invariants

- revision must be `current_revision + 1`;
- effective window must be non-empty and start in the future or now, not the past beyond a tolerance;
- budgets are `0 <= seconds <= 86400`;
- schedules use valid local times and known IANA timezones;
- cross-midnight windows are explicit intervals, not implicit;
- no duplicate package rule; category and package rules may coexist with documented precedence;
- domain patterns are validated and reject malformed wildcards;
- exception lists must always include emergency calling;
- payload must reference only known rule schema versions;
- total rule count and serialized size are bounded.

#### Canonicalization and signing

Two envelope versions are accepted. The version is chosen by `sign-policy`
from the device's own capability, never by the caller (R9-CR-01, R10-05).

**`envelope_version = 1`** — the deployed contract. The signed bytes are the
canonical body text (`jsonb::text`, returned by `rpc_policy_canonical_v1`), and
`body_sha256` hashes exactly those bytes. The device verifies the signature over
the body it received, checks `body_sha256`, the revision it already holds, and
the key id against the keys pinned in the APK.

**`envelope_version = 2`** — emitted only when the phone reports
`envelope_v2 = granted` or the family's split custody is latched. The signed
bytes are a non-overlapping ASCII domain tag followed by NUL, then the RFC 8785
(JCS) canonical form of:

```
PD_POLICY_V1\0{"body_sha256":"…","device_id":"…","envelope_version":2,
               "family_id":"…","issued_at":"…","policy_version":n,
               "signing_key_id":"…"}
```

`issued_at` is strict RFC 3339 UTC with milliseconds. The body itself is not
inside the envelope; `body_sha256` binds the exact bytes the phone receives and
applies. Publication (`rpc_publish_policy_v2`) refuses a payload whose device,
family, revision, body hash or key disagree with the row being written, whose
tag is not `PD_POLICY_V1`, which is older than ten minutes, or which names a
phone that never advertised the capability. The signed bytes are stored
(base64 — a text column cannot hold the tag's NUL) and `rpc_fetch_policy_v1`
returns them beside the body, so the phone verifies what was signed rather than
reconstructing it.

The domains are `PD_POLICY_V1\0`, `PD_UNENROLL_V1\0`, `PD_CMD_V1|<kind>\0` and
the `PD_COSIGN_V1|<op>|<sha256>` challenge. No tag is a prefix of another, so a
signature made for one kind of message cannot be presented as another.

Unenrollments carry the same choice: `authorization.envelope_version = 2` adds
`domain`, `signed_payload` and a hash over those bytes to the object
`rpc_issue_command_v1` already re-checks against live device state.

`envelope_version = 1` is retired (Wave S0-2B). `sign-policy` emits v2 and
nothing else: a request that names v1 is refused with `envelope_v1_retired`
(409), and a phone that never advertised `envelope_v2` is refused with
`envelope_v2_not_advertised` (409) rather than handed bytes it would reject and
then keep its previous limits. The `ENFORCE_ENVELOPE_V2_ONLY` switch is gone
with the v1 path it guarded — bringing a retired signing path back is now a
redeploy of the previous function version, which is an operation with a
timestamp, not a deployment variable a typo can flip. Two database pieces make
the retirement auditable rather than asserted:

- `public.fleet_envelope_v2_readiness()` answers whether every device with
  `enrollment_state = 'active'` reports `device_capabilities.envelope_v2 =
  'granted'`, and lists the ones that do not with the state each reported. It is
  service-role only: the answer spans every household.
- `public.rpc_record_envelope_v2_cutover_v1(p_actor)` refuses (`PT409
  CONFLICT_STATE`) while that answer is not 100%, and otherwise writes one
  append-only row to `public.fleet_cutover_events` with the fleet counts and the
  moment. Re-running it after the fleet regresses is refused too, so a new phone
  without the capability cannot hide behind the first record.

The operator handle is `tools/fleet/envelope-v2-cutover.sh [--record <actor>]`.
The Android side matches: `PolicyAcceptance.apply` refuses a v1 delivery by
default (`envelope_v1_retired`), and only the sneakernet bundle path opts into
`EnvelopePolicy.ALLOW_RETIRED_V1`, because a bundle written before the cutover
is still verifiable against the same pinned key, body hash and revision order.

#### 13.7.1 The second signature (`W12-02B`)

A household that has registered two parents' keys cannot publish a policy, take Device
Owner off a phone, delete the household or reset a phone on one parent's authority. The
three published actions go through `sign-policy`, whose request body carries one additive
field:

```json
{
  "operation": "publish_policy | unenroll_device_owner | cosign_action",
  "device_id": "…",
  "body": { "…": "for publish_policy" },
  "command_id": "… for unenroll_device_owner",
  "expires_at": "2026-12-11T18:30:00.123456+00:00",
  "parent_cosignature": {
    "parent_key_id": "<hex sha256 of the registered SubjectPublicKeyInfo PEM>",
    "scheme": "webauthn_es256 | ed25519",
    "signature_b64": "…",
    "authenticator_data_b64url": "required when scheme = webauthn_es256",
    "client_data_json_b64url": "required when scheme = webauthn_es256"
  }
}
```

The rules, in order:

1. `canonical` is always re-derived by the function (from `rpc_policy_canonical_v1`,
   `rpc_prepare_unenroll_v1` or `rpc_action_challenge_v1`) — never taken from the caller.
2. The key is read from `family_parent_keys` by `rpc_parent_key_v1`; a retired key, another
   household's key or a key material mismatch is refused. The request names a key, it does
   not supply one. Only an *active* key verifies.
3. `webauthn_es256` requires `clientDataJSON.type = "webauthn.get"`, a challenge equal to
   `base64url(sha256(canonical))`, an origin in `PARENT_COSIGN_ORIGINS` (plus
   `PORTAL_PUBLIC_URL`'s origin), `rpIdHash = sha256(rp_id)`, both the UP and UV flags, and a
   P-256 signature over `authenticatorData || sha256(clientDataJSON)`. The DER signature a
   browser produces is converted to the `r || s` form WebCrypto verifies.
4. `ed25519` requires a 64-byte signature over `UTF-8(canonical)` — what
   `tools/signing/cosign-offline.mjs sign` prints.
5. Only then does the function sign with `POLICY_SIGNING_KEY_PKCS8`, and it returns
   `parent_cosignature` beside its own signature. `rpc_publish_policy_v3` stores it on the
   revision, `commands.payload` carries it for an unenrollment, and
   `family_action_challenges` holds it for a deletion or a reset.

A latched household with no `parent_cosignature` is refused with
`403 parent_cosignature_required`. An unlatched household is unchanged: the field is
absent, the v1/v2 publish paths are used, and nothing about a single-parent family moves.

#### Rollback

There is no "unpublish." Rolling back means publishing a new revision that restores previous rules, with an audit note and optional expiry. Retired revisions stay queryable for audit but are never served.

#### Schema evolution

Policy and event schemas carry an integer version. The server accepts a documented N-2 window of client schema versions, and the client rejects unknown major versions with a visible diagnostic. Removing or renaming a field requires a new major version and a migration plan; adding optional fields is a minor change.

### 13.8 Ingest pipeline

Ingest is `rpc_ingest_events_v1(batch jsonb)` and `rpc_ingest_usage_v1(batch jsonb)`. Each takes a JSON array, validates and inserts inside one transaction, and returns per-item results.

`rpc_sync_v1` (§16) is the batched entry point: it calls the same per-collection logic in a fixed order and returns one combined result. The single-collection functions remain for retry, diagnostics, and tests.

#### Limits

| Limit | Value | Enforcement |
|---|---|---|
| Events per batch | 500 | reject `413` |
| Bytes per batch | 1 MB | reject `413` |
| Buckets per batch | 200 | reject `413` |
| Accepted schema versions | current and previous two | reject `SCHEMA_UNSUPPORTED` |
| Events per device per day | configured quota, default 100k | `429 QUOTA_EXCEEDED` with `Retry-After` |
| Heartbeats per device per hour | 12 | coalesced or `429` |
| Event age | ≤ 30 days | reject `EVENT_TOO_OLD` |

#### Processing order

1. authenticate device and resolve `family_id` server-side;
2. verify batch envelope: count, size, schema version, monotonic batch sequence;
3. begin transaction, `set local app.family_id`;
4. insert events with `on conflict (device_id, event_id) do nothing`;
5. classify conflicts: duplicate (silent success) versus payload mismatch (reject with code);
6. validate each event's consent category against the current consent projection; drop or reject disallowed categories and record the reason;
7. update device `last_seen_at` and health fields;
8. write rejection rows for failed items;
9. commit;
10. emit `ingest.completed` metrics and, if daily thresholds crossed, enqueue aggregation.

Partial failure is normal. The response lists accepted and rejected indices; the client keeps rejected items in a dead-letter table with a bounded retry count and surfaces a health diagnostic after repeated permanent failures.

#### Clock and ordering

Server time is authoritative for `received_at`. Client `observed_at` is preserved and sanity-checked: a future timestamp beyond five minutes, or an out-of-order sequence beyond the accepted window, produces a warning record rather than silent reordering. Reports sort by `observed_at` and use `received_at` for freshness, so a device with a wrong clock produces visibly odd but explainable data rather than corrupting aggregates.

#### Aggregation trigger

Aggregation runs on a schedule and on demand. Insert-time triggers are avoided because a large backfill would amplify them. The worker recomputes idempotently for `(device_id, local_date)` using the current `aggregation_version`, so late events change the result rather than appending duplicates.

### 13.9 Aggregation and reporting

#### Definitions

- `foreground_seconds` counts only intervals with a confident start and end. Gaps are not extrapolated.
- `completeness` is `complete` when coverage ≥ 95% of the reported device-awake window, `partial` when 50–95%, and `estimated` below 50% or when the only source is device-reported totals.
- Timezone is the policy timezone stored on the device record, falling back to family timezone; a timezone change is recorded as an event and creates a new bucket boundary rather than rewriting history.
- Late events within the retention window may recompute closed days; recomputation is logged with the previous and new totals.

#### Report queries

| Report | Source | Notes |
|---|---|---|
| Daily total usage | `daily_summaries` | one row per device per local date |
| Top apps | `usage_buckets` | ordered by seconds, limited to 10 |
| Category split | `usage_buckets` + category map | unknown category shown as `uncategorized` |
| Schedule adherence | `device_events` `POLICY_APPLIED`/block events | counts, not moral judgments |
| Device uptime | heartbeats | gaps shown as gaps |
| Policy history | `policy_revisions` + acks | revision, publisher, apply result |
| Permission changes | `device_events` | granted/revoked with timestamps |

Every report row includes `source`, `window_start`, `window_end`, `timezone`, `completeness`, and `last_sync_at`. The API never returns a bare number without those fields.

#### Query performance

Materialized views are acceptable for daily summaries but must be refreshable per device to avoid a family-wide stall. Indexes are designed from real query plans: `(device_id, local_date)` on buckets and summaries, `(family_id, observed_at desc)` on events, and partial indexes on `state` columns used by workers. Any query returning more than a bounded page must paginate.
