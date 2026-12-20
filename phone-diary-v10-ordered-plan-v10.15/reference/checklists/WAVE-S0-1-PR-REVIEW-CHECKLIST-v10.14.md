# Wave S0-1 — Postgres Migrations & Schema PR Review Checklist (`v10.14` — 23 P0s)

- **Target Repo:** `freyajeffers/phone-diary` (`v0.27.0` — 97 migrations, 68 pgTAP tests; `supabase/migrations/`, `supabase/tests/`)
- **Plan Baseline:** `phone-diary-v10-ordered-plan-v10.14` (`KB-W12-02A`, `KB-W12-02K`, `KB-W12-02L`, `KB-W12-02M`, Packets 10, 19–22)
- **Breakdown:** **18 prior R3–R10 P0s** (`0 CLOSED · 2 PARTIAL · 16 STILL OPEN`) + **5 net-new Round-12 P0s** = **23 P0s**
- **Strict Prerequisite:** None — **unblocked now** (must merge and apply atop `20261209150000_form_factor_device_info.sql` before Waves **S0-2A**, **S0-3**, and **S0-4A**)
- **Unlocks:** Waves **S0-2A** (Edge Functions & Attestation), **S0-3** (22-Route Portal), and **S0-4A** (6-Module Android)

## 1. View Security & Offload Chain Parity (2 P0s)

- [ ] **`R9-PG-01` (`public.all_device_events` `security_invoker` & `security_barrier`)** *(STILL OPEN)*
  - **Files:** `supabase/migrations/20261123200000_halfvec_embeddings.sql` *(superseded by new S0-1 migration)*, `supabase/tests/01_grants_and_rls.sql`, `supabase/tests/02_rls_isolation.sql`
  - **pgTAP Assertions:** View has `reloptions` containing `security_invoker=true` and `security_barrier=true`; cross-family `authenticated` `SELECT` returns 0 rows even via leaky-operator probes.
- [ ] **`R10-02` (Carry `hash_version`, `sync_proof_id`, `local_seq` Across Offload & View)** *(STILL OPEN)*
  - **Files:** `supabase/migrations/20261122094500_offload_instead_of_delete.sql` *(superseded by new S0-1 migration)*, `supabase/migrations/20261123200000_halfvec_embeddings.sql`, `supabase/tests/46_audit_hardening.sql`
  - **pgTAP Assertions:** `job_offload_expired_v1()` copies `hash_version`, `sync_proof_id`, and `local_seq` into `archived_device_events`; exact-match verification includes all 3 columns; `all_device_events` projects all 3 columns so `v2` chains verify identically after 7-day offload.

## 2. 11-Table `ENABLE ALWAYS` Immutability & Deadlock-Free Transitions (6 P0s)

- [ ] **`R6-02` (Archive Trigger & `TRUNCATE` Closure on `archived_device_events`)** *(STILL OPEN)*
  - **Files:** `supabase/migrations/20261122094500_offload_instead_of_delete.sql` *(new S0-1 migration)*, `supabase/tests/46_audit_hardening.sql`
  - **pgTAP Assertions:** `UPDATE`, `DELETE`, and `TRUNCATE` on `archived_device_events` fail with immutability exception (explicit triggers attached after `LIKE ... INCLUDING ALL`).
- [ ] **`R7-03` (`policy_revisions` & `policy_acknowledgements` `DELETE`/`TRUNCATE` Lock)** *(STILL OPEN)*
  - **Files:** `supabase/migrations/20261122015557_policy.sql` *(new S0-1 migration)*, `supabase/tests/03_policy.sql`, `supabase/tests/46_audit_hardening.sql`
  - **pgTAP Assertions:** `UPDATE`, `DELETE`, and `TRUNCATE` on `policy_revisions` and `policy_acknowledgements` fail under both `authenticated` and `service_role`.
- [ ] **`R9-PG-02` (`ENABLE ALWAYS` Triggers + Catalog Digest + `pgaudit`)** *(STILL OPEN)*
  - **Files:** `supabase/migrations/20261122015555_audit_chain.sql`, `supabase/migrations/20261128140000_harden_audit_chain.sql` *(new S0-1 migration)*, `supabase/tests/46_audit_hardening.sql`
  - **pgTAP Assertions:** All immutability/chain triggers on protected tables have `pg_trigger.tgenabled = 'A'` (`ENABLE ALWAYS`), firing even when `session_replication_role = 'replica'`; `ddl_command_end`/`sql_drop` trigger logs DDL mutations to `schema_audit_log`; hourly `witness_checkpoints` includes `pg_trigger`/`pg_proc`/`pg_event_trigger`/`cron.job`/`schema_audit_log` digest.
- [ ] **`R10-01` (Standardize `witness_checkpoints`, Split Migration Triggers & Transition-Guarded Keys)** *(STILL OPEN)*
  - **Files:** `supabase/migrations/20261122021850_signing_keys.sql` *(new S0-1 migration)*, `supabase/tests/06_signing_keys.sql`, `supabase/tests/46_audit_hardening.sql`
  - **pgTAP Assertions:** Canonical table is `public.witness_checkpoints` (zero `audit_checkpoints` references); `signing_keys` and `family_parent_keys` use `ENABLE ALWAYS` `BEFORE DELETE OR TRUNCATE` + `ENABLE ALWAYS` `guard_signing_key_transition()` `BEFORE UPDATE` so valid key rotation/revocation succeeds while rewriting `public_key`/`created_at` fails; all 11 protected tables (`device_events`, `archived_device_events`, `audit_log`, `policy_revisions`, `policy_acknowledgements`, `usage_buckets`, `signing_keys`, `family_parent_keys`, `device_sync_proofs`, `witness_checkpoints`, `archived_commands`) are covered without targeting uncreated tables.
- [ ] **`R10-06` (Deadlock-Free `guard_tenant_delete()` for Verified 72h `DELETE_FAMILY`)** *(STILL OPEN)*
  - **Files:** `supabase/migrations/20261122001357_identity.sql`, `supabase/migrations/20261208091000_verifiable_family_deletion.sql` *(superseded by new S0-1 migration)*, `supabase/tests/46_audit_hardening.sql`
  - **pgTAP Assertions:** `BEFORE DELETE` `ENABLE ALWAYS` `guard_tenant_delete()` blocks ad-hoc deletes while permitting purge *strictly* when `deletion_jobs.status = 'executing'` with valid 2-of-2 `K_parent` signatures and Rekor-anchored `execute_after <= now()`.
- [ ] **`R9-PG-03` (`pg_cron` Exact-Match Offload & Archive `commands` Instead of Delete)** *(STILL OPEN)*
  - **Files:** `supabase/migrations/20261122094500_offload_instead_of_delete.sql`, `supabase/migrations/20261122032217_scheduling.sql` *(new S0-1 migration)*, `supabase/tests/10_scheduling.sql`
  - **pgTAP Assertions:** Expired `commands` move to immutable `archived_commands` (zero destructive delete); `job_offload_expired_v1()` verifies row-for-row exact match in `archived_device_events` before deleting from `device_events`.

## 3. Sync, Identity, Custody & Usage Integrity (7 P0s)

- [x] **`R8-03` (Reject Revoked-Device Sync Across `rpc_sync_v1`, `ingest_events_for_device`, & Sneakernet)** *[DONE in KB-S0-1A2 — `rpc_sync_v1` and `ingest_events_for_device` use the active-device `FOR SHARE` lock; sneakernet remains KB-S0-1B1]*
  - **Files:** `supabase/migrations/20261122021442_commands.sql`, `supabase/migrations/20261123120000_device_revocation.sql`, `supabase/migrations/20261207210000_sneakernet_import.sql` *(new S0-1 migration)*, `supabase/tests/43_device_revocation.sql`, `supabase/tests/51_revoked_command_guards.sql`
  - **pgTAP Assertions:** `rpc_sync_v1`, `ingest_events_for_device`, and `rpc_import_sneakernet_events_v1` lock the `devices` row `FOR SHARE`, reject `enrollment_state != 'active'` or pending `deletion_state`, and insert 0 rows.
- [x] **`R8-02` (Audit & Gate `rpc_claim_same_email_v1`)** *[DONE in KB-S0-1A2]*
  - **Files:** `supabase/migrations/20261125011750_claim_same_email.sql` *(new S0-1 migration)*, `supabase/tests/45_claim_same_email.sql`
  - **pgTAP Assertions:** Rejects unverified/anonymous callers; refuses silent transfer when `split_custody_latched = true` without 2-of-2 `K_parent`; writes mandatory `audit_log` entry on every invocation.
- [x] **`R9-SM-02` (2-of-2 + Email-Match + `!is_anonymous` on `family_invites` / Memberships)** *[DONE in KB-S0-1A2]*
  - **Files:** `supabase/migrations/20261122025014_onboarding.sql`, `supabase/migrations/20261122001357_identity.sql`, `supabase/migrations/20261209110000_household_roles.sql` *(new S0-1 migration)*, `supabase/tests/07_onboarding.sql`, `supabase/tests/32_family_entry.sql`
  - **pgTAP Assertions:** Anonymous JWT (`is_anonymous = true`) and mismatched email cannot accept `family_invites`; adding/removing/demoting parents when latched requires 2-of-2 `K_parent`.
- [x] **`R9-SM-03` (Lock `install_id` Against Cross-Family Takeover & `K_device` Swap)** *[DONE in KB-S0-1A2]*
  - **Files:** `supabase/migrations/20261123060000_repair_revokes_previous.sql`, `supabase/migrations/20261123090000_pairing_code_supersession.sql`, `supabase/migrations/20261122001405_devices.sql` *(new S0-1 migration)*, `supabase/tests/36_repair_revokes_previous.sql`, `supabase/tests/40_pairing_code_supersession.sql`
  - **pgTAP Assertions:** Unauthenticated or cross-family `p_install_id` cannot revoke/rebind an active enrolled device; `K_device` public-key swaps require attested re-enrollment or 2-of-2 authorization.
- [x] **`R7-01` (Immutability & Merkle Coverage on `usage_buckets`)** *[DONE in KB-S0-1A2]*
  - **Files:** `supabase/migrations/20261122020130_ingest.sql`, `supabase/migrations/20261123050000_usage_basis.sql` *(new S0-1 migration)*, `supabase/tests/34_usage_basis.sql`, `supabase/tests/46_audit_hardening.sql`
  - **pgTAP Assertions:** `usage_buckets` enforces `ENABLE ALWAYS` `BEFORE DELETE OR TRUNCATE` and contributes deterministic daily Merkle root to `witness_checkpoints`.
- [x] **`R7-02` (Move `app_capture_blocks` to Signed Policy & Sign `device_apps`)** *[DONE in KB-S0-1A2]*
  - **Files:** `supabase/migrations/20261122070417_app_inventory.sql`, `supabase/migrations/20261122093500_blocked_apps_are_retained.sql` *(new S0-1 migration)*, `supabase/tests/19_app_inventory.sql`, `supabase/tests/23_blocked_apps_retained.sql`
  - **pgTAP Assertions:** Direct unsigned parent `UPDATE`/`INSERT` on `app_capture_blocks` or `device_apps.label` is blocked; inventory updates bind to device-signed sync batch.
- [ ] **`R9-SM-04` (Defer `DELETE_FAMILY` Revoke to `T+72h` + Rekor Anchor + Atomic Cancel RPC)** *(STILL OPEN)*
  - **Files:** `supabase/migrations/20261122001357_identity.sql`, `supabase/migrations/20261208091000_verifiable_family_deletion.sql` *(new S0-1 migration)*, `supabase/tests/46_audit_hardening.sql`
  - **pgTAP Assertions:** Scheduling `DELETE_FAMILY` keeps devices active until `execute_after >= rekor_integrated_time + interval '72 hours'`; `rpc_cancel_family_deletion_v1` atomically cancels pending job and logs audit event.

## 4. Schema Allowlists, Mandatory Read Auditing & Secret Elimination (3 P0s)

- [ ] **`R10-04` (Adopt `policy.schema.v10.11.json` & Extend `event_type_allowed()` / `policy_category_allowed()`)** *(STILL OPEN)*
  - **Files:** `supabase/migrations/20261125070000_guard_state_events.sql`, `supabase/migrations/20261122173118_policy_capture_intervals.sql`, `supabase/migrations/20261204080000_device_owner_policy_contract.sql`, `supabase/migrations/20261203173000_one_way_consent.sql` *(new S0-1 migration)*, `supabase/tests/24_capture_intervals.sql`, `supabase/tests/48_consent_capability_gates.sql`
  - **pgTAP Assertions:** `event_type_allowed()` accepts `sms_metadata`, `sms_text`, `call_log`, `voice_check_in`, `camera_check_in`, `queue_overflow`, `emergency_stop_collection`, `queue_quarantined`, `admin_deactivate_requested`, `admin_deactivated`; `policy_category_allowed()` & `rpc_record_consent_v1` accept `'comms'` and `v10.11` categories and enforce bedtime `<= 14h`, focus `<= 10h`.
- [ ] **`R10-ADV8-03` (Revoke Direct Class D `SELECT` & Enforce Atomic `READ_SENSITIVE_DATA` RPCs)** *[PARTIAL — opt-in RPCs exist, but direct `SELECT` on `device_events`/`archived_device_events`/`all_device_events`/`comms_metadata`/`context_snapshots` remains open]*
  - **Files:** `supabase/migrations/20261122020130_ingest.sql`, `supabase/migrations/20261122075431_activity_search.sql`, `supabase/migrations/20261123061000_device_export.sql`, `supabase/migrations/20261123093000_family_home.sql`, `supabase/migrations/20261209092000_comms_metadata.sql` *(new S0-1 migration)*, `supabase/tests/01_grants_and_rls.sql`, `supabase/tests/20_activity_search.sql`, `supabase/tests/38_device_export.sql`
  - **pgTAP Assertions:** Direct `SELECT` on `device_events`, `archived_device_events`, `all_device_events`, and `comms_metadata` as `authenticated` fails with permission denied; `rpc_read_diary_v1`, `rpc_search_events_v2`, `rpc_export_events_v1`, and `rpc_home_status_v1` atomically append `READ_SENSITIVE_DATA` to `audit_log` before returning rows.
- [ ] **`R10-A6-06` (Eliminate Vault `SUPABASE_SERVICE_ROLE_KEY`, Narrow Worker Roles & Restrict `backup_reader`)** *(STILL OPEN)*
  - **Files:** `supabase/migrations/20261122032217_scheduling.sql`, `supabase/migrations/20261122001346_extensions_and_roles.sql`, `supabase/migrations/20261122001514_default_privileges.sql` *(new S0-1 migration)*, `supabase/tests/01_grants_and_rls.sql`, `supabase/tests/10_scheduling.sql`
  - **pgTAP Assertions:** `vault.decrypted_secrets` contains 0 `pd_service_role_key` rows; `pg_net` push cron job removed (driven by host systemd timer + `NOTIFY_PUSH_WEBHOOK_SECRET`); `pd_push_worker` & `pd_embed_worker` are `NOBYPASSRLS`; `backup_reader` lacks `pg_read_all_data` and cannot `SELECT` from `vault.*` or `net.*`.

## 5. Net-New Round-12 Postgres & Migration P0s (5 P0s)

- [ ] **`R12-PG-01` (Authenticate & Audit `rpc_import_sneakernet_events_v1`)** *(NEW R12 P0)*
  - **Files:** `supabase/migrations/20261207210000_sneakernet_import.sql:59-62,188,230-256` *(new S0-1 migration)*, `supabase/tests/57_sneakernet_import.sql`
  - **pgTAP Assertions:** Rejects `viewer` role (requires `owner`/`parent`), rejects non-`active` devices, requires a valid `K_device`-signed batch proof over imported events, writes an `audit_log` entry, and records timestamp in a separate `last_sneakernet_import_at` column instead of mutating `devices.last_seen_at` (preserving `DEVICE_SILENT` detection).
- [ ] **`R12-PG-02` (Remove Host Secrets from World-Readable `pg_db_role_setting` GUCs)** *(NEW R12 P0)*
  - **Files:** `supabase/migrations/20261207130000_breakglass_totp.sql:18,169-184`, `supabase/migrations/20261208091000_verifiable_family_deletion.sql:33,45-60`, `supabase/migrations/20261207090000_device_attestation_verdicts.sql:101,214` *(new S0-1 migration)*
  - **pgTAP Assertions:** Zero `app.breakglass_kek`, `app.deletion_receipt_key`, or `app.attestation_secret` entries exist in `pg_db_role_setting`; session-level `SET app.*` cannot override verification/signing keys; secrets live in isolated host/Edge KMS or a `REVOKE ALL` secret table accessible only to pinned `SECURITY DEFINER` helpers.
- [ ] **`R12-PG-03` (Stop Storage Circuit Breaker from Mutating `archived_device_events` & Quota New Tables)** *(NEW R12 P0)*
  - **Files:** `supabase/migrations/20261207123000_storage_circuit_breaker.sql:92-151`, `supabase/migrations/20261209092000_comms_metadata.sql:189-368`, `supabase/migrations/20261209130000_enforcement_decisions.sql:61-147` *(new S0-1 migration)*
  - **pgTAP Assertions:** `job_storage_circuit_breaker_v1()` never deletes or updates `archived_device_events` (sheds only isolated regenerable embeddings); per-device hourly ingest quotas cap `comms_metadata` and `enforcement_decisions` so one compromised device cannot exhaust cross-tenant storage.
- [ ] **`R12-PG-04` (Replace 5-Minute Single-Owner `verifiable_family_deletion` with 72h 2-of-2 + `ENABLE ALWAYS`)** *(NEW R12 P0)*
  - **Files:** `supabase/migrations/20261208091000_verifiable_family_deletion.sql:159-203,228-308,701-704`, `portal/src/routes/deletion.js:49-73` *(new S0-1 migration)*
  - **pgTAP Assertions:** Single owner cannot trigger immediate device revocation or ≤5-minute `audit_log` purge; `pd_audit_delete_guard()` is replaced by `ENABLE ALWAYS` `guard_tenant_delete()`; deletion enforces 72h Rekor-anchored `execute_after`, 2-of-2 `K_parent` co-sign when latched, and `rpc_cancel_family_deletion_v1`.
- [ ] **`R12-A8-04` (Harden `comms_metadata`: Crisis Helpline Exclusion, Per-Device Salt, Revocable Consent & Role Gate)** *(NEW R12 P0)*
  - **Files:** `supabase/migrations/20261209092000_comms_metadata.sql:99-103,122-128,259-271`, `supabase/migrations/20261203173000_one_way_consent.sql:36-52`, `supabase/migrations/20261209110000_household_roles.sql:200-239` *(new S0-1 migration)*
  - **pgTAP Assertions:** `comms_metadata` rejects/strips `911`/`988`/`741741` crisis helplines, requires per-device Keystore HMAC peer hashing (replacing guessable `'family-v1'`), revokes direct `viewer` `SELECT`, and adds child-revocable `'comms'` to `rpc_record_consent_v1`.

## 6. Mandatory Pre-Merge CI & Rollout Gates

- [ ] **pgTAP Full Suite:** `npx supabase db reset && npx supabase test db` passes 100% (all 68 existing tests + new S0-1 tests, zero skipped assertions).
- [ ] **Privilege & Trigger Audit:** Zero `PUBLIC` execute grants on new `SECURITY DEFINER` RPCs; `search_path = pg_catalog, public` pinned on every `SECURITY DEFINER` function; all 11 protected tables verified `tgenabled = 'A'`.
- [ ] **Zero-Downtime Upgrade Check:** Cleanly applies atop `v0.27.0` migration head (`20261209150000_form_factor_device_info.sql`) without breaking active `v0.23.0+`–`v0.27.0` `rpc_sync_v1` clients.
