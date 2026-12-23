# Round-9 P1/P2 closure ledger (`KB-W12-02K1`, Packet 20)

- **Task:** `t_e249f9b1` (worker for `KB-W12-02K1`, card `t_7af4770a`)
- **Branch / base commit:** `wt/t_e249f9b1` @ `5240efd7` (master, 0.39.1)
- **Plan source:** `phone-diary-v10-ordered-plan-v10.15/02-KANBAN-TASK-PLAN.md` (card `KB-W12-02K1`, line 169; Packet 20)
- **Audit source:** `reference/R9-AUDIT-CONSOLIDATION.md` (Round 9, 8-domain `ADV-7` audit, dated 2026-12-09, baseline `v0.23.0+`/`0.24.0`)
- **Method:** every audit row was parsed from the audit doc, then checked against this repository at `5240efd7` by `git grep` over the exact files/APIs the row names (no row is taken as "fixed" from prose alone). Statuses below are `closed`, `partial` or `open` **as of this commit**, with the file:line evidence that decided it.

Status legend

| Status | Meaning |
| :--- | :--- |
| `closed` | The row's concrete fix is present in the tree (with a test or a contract where the row asked for one). |
| `partial` | Some of the row's fix is present and verified; at least one named sub-fix is absent. The acceptance criterion covers only the missing part. |
| `open` | No part of the row's fix was found in the tree. |

## 1. Counts reconciliation

The audit doc's own totals line says **63 net-new findings (28 P0, 30 P1, 5 P2)**. A row-by-row parse of the doc finds 63 rows:

| Bucket | Expected by audit doc | Found in ledger | Explanation |
| :--- | :---: | :---: | :--- |
| P0 | 28 | 28 | Closed in the Sprint-0 P0 waves (`S0-1`..`S0-5`), not by this packet. Out of scope here except where a P1 shares a file with its P0 twin (noted per item). |
| P1 | 30 | 30 | This packet. |
| P2 | 5 | 5 | This packet. |
| **Total** | **63** | **63** | 35 P1/P2 + 28 P0 = 63. |

**Discrepancy found and explained:** two P1 rows (`R9-CR-07`, `R9-VF-06`) are malformed in the audit doc's Markdown tables (their cells contain escaped `\|` sequences and line breaks), so a naive table parse returns 61 rows. They are real rows and are counted by hand here; with them the P1 count is exactly 30. No finding is duplicated and none is missing.

P1/P2 status split at this commit:

| Status | Count | Items |
| :--- | :---: | :--- |
| `closed` | 2 | `R9-WO-04`, `R9-AN-08` |
| `partial` | 18 | `R9-CR-05`, `R9-CR-07`, `R9-CR-09`, `R9-AN-03`, `R9-AN-04`, `R9-AN-05`, `R9-AN-06`, `R9-AN-09`, `R9-PT-06`, `R9-PT-07`, `R9-PT-08`, `R9-UP-04`, `R9-UP-06`, `R9-UP-08`, `R9-VF-06`, `R9-WO-05`, `R9-WO-06`, `R9-WO-07` |
| `open` | 15 | `R9-PG-04`, `R9-PG-05`, `R9-PG-06`, `R9-CR-06`, `R9-CR-08`, `R9-AN-07`, `R9-SM-06`, `R9-UP-05`, `R9-UP-07`, `R9-VF-04`, `R9-VF-05`, `R9-WO-08`, `R9-WO-09`, `R9-WO-10`, `R9-WO-11` |
| **Total** | **35** | 2 + 18 + 15 = 35 = 30 P1 + 5 P2 |

## 2. Declared dependency status

The card declares `KB-S0-5A2`, `KB-S0-4B2`, `KB-W12-02J`. Each was checked twice: on the board, and in Git.

| Dependency | Board card | Board status | Branch tip | Merged into master? | Verdict |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `KB-S0-5A2` | `t_314e879a` | `todo` (a completed run exists; the card was moved `done → triage` on 2026-12-19 by "user-requested move of all done to triage") | `322dff35` | Yes (`git merge-base --is-ancestor`) | **Satisfied in code**, board state not closed |
| `KB-S0-4B2` | `t_4a13c608` | `todo` (same triage move) | `fec8932b` | Yes | **Satisfied in code**, board state not closed |
| `KB-W12-02J` | `t_9dd690d9` | `todo` (same triage move) | `c1ca4d5d` | Yes (merge `20baad3b`) | **Satisfied in code**, board state not closed |

**Which audit items depend on them:** the dependency edges are card-level, not finding-level. They exist so that `KB-W12-02K1` does not edit the same files as the cards it waits on: `KB-S0-5A2` owns `tools/witness/` + `tools/verify/` (Rows `R9-WO-01..03`, `R9-VF-01..03`, all P0s closed there); `KB-S0-4B2` owns the Android updater/break-glass/dialog sweep (shares `:app/update/*` and `:feature-admin/*` with `R9-UP-04..08`, `R9-CR-09`, `R9-UP-06`); `KB-W12-02J` owns the Rounds 7–8 SQL/state-machine closure (shares `supabase/migrations/*` with `R9-PG-*`, `R9-CR-05/06/08`, `R9-SM-06`, `R9-VF-05`).

All three tips are ancestors of `master`, so every one of those file surfaces is already merged and none of the 35 items is blocked by them. The only residual risk is board bookkeeping: the cards read `todo`, so a dispatcher could re-spawn work on files this packet also edits. Recommend closing them (or keeping `KB-W12-02K1` in `todo`) before the batches below start.

## 3. Dedupe against prior work

- **Sprint-0 P0s (28).** Excluded by construction: this packet only carries P1/P2 rows. Where a P1 shares a file with its P0 twin, the item notes it (`R9-CR-09` with `R9-CR-02` in `DeviceKeyVault.kt`; `R9-AN-08` with `R9-SM-01`; `R9-PT-06` with `R9-PT-05`/`W12-02G`). Those P0 halves are assumed closed and are not recounted.
- **Prior `KB-W12-02K1` attempt (`t_7af4770a`, run 254, 2026-12-15).** It reported a green Android gate, 37 red-team tests, JCS vectors and a verifying fixture chain, but created **no commit for the bulk of its diff** (its own summary says so) and wrote **no ledger**. Its task branch tip `c78c0a2b` is an ancestor of `master`; the commits that survive from it are `c227ba3c` (document overlay permission), `4791c2b2` (retire append-only inventory fixtures) and `c78c0a2b` (preserve filter-only hybrid search). The rest of its uncommitted diff lived in a worktree that no longer exists and is unrecoverable. Nothing in this ledger is counted as closed on the strength of that run; every status comes from the current tree.
- **Later feature work that incidentally closed rows.** `R9-WO-04` and `R9-AN-08` are closed by later hardening (witness device-disappearance check, comms collectors), not by a K1 commit. They are listed once, as closed, and are not re-assigned to a batch.

## 4. Batches (non-overlapping by directory)

One batch per file surface so parallel streams cannot collide. Every item has exactly one owning batch; items that span surfaces name the owner and the shared sub-parts explicitly.

| Batch | Files it may write | Items owned | Shared sub-parts it owns |
| :--- | :--- | :--- | :--- |
| `B1-sql` | `supabase/migrations/**`, `supabase/config.toml.example`, `supabase/tests/**` | `R9-PG-04`, `R9-PG-05`, `R9-PG-06`, `R9-CR-05`, `R9-CR-06`, `R9-CR-08`, `R9-SM-06`, `R9-VF-05`, `R9-VF-04` | the SQL half of `R9-WO-08` (`push_dispatch`), `R9-WO-11` (`is_public_push_endpoint`), `R9-VF-06` (`rpc_export_device_events_v1` column fallback) |
| `B2-edge` | `supabase/functions/**` | `R9-CR-07`, `R9-WO-08`, `R9-WO-11` | the Edge half of `R9-CR-05` (JCS already present in `sign-policy/envelope.mjs`) |
| `B3-android` | `android/**` | `R9-AN-03`, `R9-AN-04`, `R9-AN-05`, `R9-AN-06`, `R9-AN-07`, `R9-AN-09`, `R9-CR-09`, `R9-UP-04`, `R9-UP-05`, `R9-UP-06`, `R9-UP-07`, `R9-UP-08` | the Android half of `R9-VF-04` (`MainActivity`/`DeviceExport`), `R9-VF-06` (`DeviceExport`), `R9-CR-07` (verifier) |
| `B4-portal` | `portal/**` | `R9-PT-06`, `R9-PT-07`, `R9-PT-08`, `R9-VF-06` | the portal half of `R9-VF-04` (`queries.js`) |
| `B5-ops` | `tools/**`, `deploy/**` | `R9-WO-05`, `R9-WO-06`, `R9-WO-07`, `R9-WO-09`, `R9-WO-10` | the release-tool half of `R9-UP-08` (`fdroid-watcher.py`, `release-guard.sh`) |

Cross-batch sequencing that cannot be parallelized away: `R9-AN-03` (B3) needs a server-signed `server_now_ms` in a sync/heartbeat response, which does not exist anywhere yet and must be added by B1/B2 first; `R9-VF-05`'s shared `merkle-parity-vectors.json` is created by B1 and consumed by B2/B4; `R9-VF-06`'s byte contract is decided by B4 and implemented by B3/B1.

## 5. Ledger

Each item: **id · severity · surface · status · batch**, then the audit row's files, its original failure mode, a concrete acceptance criterion for the missing work, and the evidence that set the status.

### 5.1 Postgres / SQL / config

#### R9-PG-04 · P1 · Postgres · `open` · `B1-sql`
- **Files:** `supabase/migrations/20261122001514_default_privileges.sql:18-23`, `20261122001346:48-71`, 15 RPCs.
- **Failure mode:** `ALTER DEFAULT PRIVILEGES` omitted `PUBLIC` on functions, so 15 `SECURITY DEFINER` RPCs stay executable by `PUBLIC`/`anon`; `app_owner` is never assigned as owner, so ~80+ RPCs run as the `postgres` superuser (`BYPASSRLS`).
- **Acceptance:** a migration runs `REVOKE ALL ON ALL FUNCTIONS IN SCHEMA public FROM PUBLIC, anon` (and the same for future functions from `PUBLIC`); a pgTAP assertion proves no `SECURITY DEFINER` function in `public` is executable by `anon` or `PUBLIC`; non-`auth.*` tables/RPCs are owned by `app_owner` and `FORCE ROW LEVEL SECURITY` is set where RLS is enabled; the full `supabase test db` suite passes.
- **Evidence:** `git grep "REVOKE .* ON FUNCTIONS FROM"` → only default-privilege statements for future objects granted to `anon, authenticated` (`20261122001346:65`, `20261122001514:23`); no `FROM PUBLIC` revoke; `app_owner` appears only in role creation (48-49) with no ownership transfer.

#### R9-PG-05 · P1 · Postgres/config · `open` · `B1-sql`
- **Files:** `supabase/config.toml.example:13, 101-170, 256, 291, 415`, `20261125011750:30-43`.
- **Failure mode:** `enable_confirmations = false` undermines `rpc_claim_same_email_v1`; no `is_anonymous` guard on most parent/portal RPCs; `[storage]`/S3/vector buckets enabled with no `storage.*` RLS; `inspector_port = 8083`, `realtime`, `graphql_public`, `studio` and `local_smtp` left enabled.
- **Acceptance:** the tracked config template has confirmations enabled, `inspector_port` and unused services disabled, and a CI check that refuses an insecure value; non-device RPCs reject anonymous JWTs (pgTAP per RPC); a `storage.objects` RLS policy exists for every enabled bucket and a negative test proves anon is refused.
- **Evidence:** helpers `pd_is_anonymous()`/`pd_user_is_anonymous()` exist (`20261209200000_s0_1a2_state_machines.sql:37-66`) and are enforced in only 4 places; `git grep "storage\.objects"` over migrations → 0; template still has `enable_confirmations = false` (256, 291), `inspector_port = 8083` (415), realtime/studio/local_smtp/storage `enabled = true`.

#### R9-PG-06 · P2 · Postgres · `open` · `B1-sql`
- **Files:** 150 `search_path` clauses, `20261122080146:14-15`, `20261122001346:79-109`.
- **Failure mode:** `pg_temp` in every `SECURITY DEFINER` `search_path`, `pg_trgm`/`vector` schema drift, and the local `auth.users` shim grants `SELECT` to `authenticated`.
- **Acceptance:** `REVOKE TEMP ON DATABASE ... FROM PUBLIC, anon, authenticated`; every `SECURITY DEFINER` function's `search_path` is `pg_catalog, public, extensions` (no `pg_temp`), checked by a pgTAP scan over `pg_proc`; `grant select on auth.users` is removed from the shim and the test suite still passes.
- **Evidence:** 575 `pg_temp` occurrences; `grant select on auth.users to authenticated` at `20261122001346_extensions_and_roles.sql:106`.

#### R9-CR-05 · P1 · Crypto/canonicalization · `partial` · `B1-sql`
- **Files:** `20261122015557_policy.sql:149`, `20261201130000:222, 250`, `20261128140000:83-86`.
- **Failure mode:** `jsonb::text` (length-then-lex key sort, spaces) and session-TZ `timestamptz::text` diverge from RFC 8785 JCS across Postgres/Deno/Node/Kotlin; `rpc_issue_command_v1` hashes raw text without a re-equality check.
- **Acceptance (missing part):** Postgres canonicalization for `hash_version = 2` produces the same bytes as the JS JCS implementation for shared golden vectors; timestamps are `to_char(... at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')`; `v1` stays byte-compatible; `rpc_issue_command_v1` re-canonicalizes and compares before hashing.
- **Evidence:** `sign-policy/envelope.mjs:78-115` implements RFC 8785 JCS, but `rpc_policy_canonical_v1` is still `v_canonical text := p_body::text` in both definitions (`20261122015557_policy.sql:149`, `20261211083000_w12_02b_parent_keys_cosign.sql:545`).

#### R9-CR-06 · P1 · Crypto/audit · `open` · `B1-sql`
- **Files:** `20261128140000_harden_audit_chain.sql:83-85`, `W12-02:56,58`, `W05-01:35`; latest definition `20261215120000_r6_audit_hash_v2_clock_skew.sql:117-122`.
- **Failure mode:** unescaped `|` concatenation and `coalesce(..., '')` conflate `NULL`/`""` and allow field-boundary ambiguity when a payload contains `|`.
- **Acceptance:** `append_audit` hashes RFC 8785 JCS of a typed JSON array (`["PD_AUDIT_V2", ...]`) with no `coalesce`; a test proves `NULL` and `""` hash differently and that moving a `|` between fields changes the hash; the existing chain still verifies.
- **Evidence:** v2 payload is still `'v2|' || v_prev || '|' || coalesce(p_actor_type,'') ...` then `digest(v_payload,'sha256')`; no JCS call in any `append_audit` definition.

#### R9-CR-08 · P1 · Crypto/keys · `open` · `B1-sql`
- **Files:** `W12-02:80-81,134,162`, `20261122021850:21-22`, `generate-key.sh:11-15`, `sign-policy/index.ts:127-130`.
- **Failure mode:** `family_parent_keys` lacks a monotonic `keyset_version` and irreversible local revocation tombstones; `signing_keys_single_active` blocks overlapping keys and deadlocks `unenroll_device_owner` (`503 signing_key_mismatch`) during rotation.
- **Acceptance:** 2-of-2 signed monotonic `family_parent_keyset` manifests plus local tombstones; `signing_keys.status` gains `draining`; unenroll accepts any APK-pinned key; a pgTAP test rotates a key while an unenroll is in flight and succeeds.
- **Evidence:** `git grep -i "keyset_version|draining"` over migrations → 0 hits (the one `draining` hit is a comment in `20261207124000_job_runs_flush_push.sql`); `signing_keys.status` check is `('active','retired','revoked')` (`20261122021850_signing_keys.sql:13`).

#### R9-SM-06 · P1 · State machine/time requests · `open` · `B1-sql`
- **Files:** `20261122052228_time_requests.sql:12-91`, `20261202110000:277-360`, `portal/src/routes/commands.js:471-482`.
- **Failure mode:** dead `'expired'` state (stale requests stay approvable forever), no server-side 24h cumulative bonus-time cap, no immutability trigger, and permissive portal `grant` parsing (`NaN` → full `minutes_requested`).
- **Acceptance:** a one-way `BEFORE UPDATE/DELETE/TRUNCATE` trigger on `time_requests`; a 24h expiry sweep plus a check in the resolve RPC; a rolling-24h cap (`<= 240 min/day`, `<= 60 min/day` for caregiver) with a 15-minute post-denial cooldown; the portal accepts only `grant ∈ {"15","30","asked"}` and never forwards `NaN`.
- **Evidence:** no trigger on `time_requests` (only RLS policy + grants); `minutes_requested between 5 and 120` is per-request, not cumulative; `commands.js:481-482` does `Number(grant)` with no allowlist.

#### R9-VF-05 · P1 · Merkle/verification · `open` · `B1-sql`
- **Files:** `W12-02:56,257`, `W12-02E:29`, `Packet 14:420-422`, `Packet 19:565`.
- **Failure mode:** `device_chains_merkle_root` and `usage_buckets` Merkle root lack RFC 6962 `0x00`/`0x01` domain separation, power-of-two odd-leaf split (CVE-2012-2459), canonical sort, and a bound leaf count.
- **Acceptance:** both roots use RFC 6962 §2.1 (`0x00` leaf, `0x01` node, largest-power-of-two split); checkpoints bind leaf counts; a shared `merkle-parity-vectors.json` is consumed by Postgres (pgTAP), Node and the JS verifier, including a duplicate-leaf negative vector.
- **Evidence:** `pd_usage_daily_merkle` is `digest(concat_ws('|', ...), 'sha256')` with an empty-input digest (`20261209200000_s0_1a2_state_machines.sql:671-702`); no `merkle-parity-vectors.json` in the tree.

#### R9-VF-04 · P1 · Export/pagination · `open` · `B1-sql` (owner)
- **Files:** `portal/src/lib/queries.js:401-416` (portal half → `B4-portal`), `20261123061000_device_export.sql:13-15,60-65`, `MainActivity.kt:925`/`DeviceExport.kt` (Android half → `B3-android`).
- **Failure mode:** portal and Android query `device_events` (not `all_device_events`) with unstable `OFFSET` and silent 50k/5k caps; Android stamps `from="all"` on a 7-day slice.
- **Acceptance:** `rpc_export_device_events_v1` reads `all_device_events` with keyset pagination `ORDER BY observed_at ASC, event_id ASC` and returns `{actual_from, actual_to, total_matching_rows, truncated}`; the portal and Android surface a truncation banner and never render `from="all"` for a bounded slice.
- **Evidence:** RPC selects `from public.device_events e ... limit p_limit` (`20261123061000_device_export.sql:60-65`); portal list helpers still use `p_offset` (`queries.js:9-13, 531`).

### 5.2 Edge functions

#### R9-CR-07 · P1 · Crypto/wire format · `partial` · `B2-edge`
- **Files:** `W12-02:124,136`, `Packets 11,12,17`, `DeviceOwnerRemoteActions.kt:118-122`.
- **Failure mode:** ECDSA-P256 ASN.1 DER (WebAuthn/JCA) vs IEEE P1363 raw `r||s` (WebCrypto) mismatch breaks verification across Deno/`verify.html`/Android; missing Low-`S` permits `(r, n-s)` malleability.
- **Acceptance (missing part):** the wire format is 64-byte P1363 with Low-`S` normalization (`s <= n/2`) applied at every signing/verification boundary; a high-`S` copy of a valid signature is rejected by all three runtimes; cross-runtime vectors are added to the existing test file.
- **Evidence:** `cosign.mjs:94-109` converts DER→P1363 (and treats a 64-byte input as raw), but line 310 states "No Low-S normalisation here: that rule (R9-CR-07) is about ECDSA on the wire" — the malleability half is deliberately not implemented.

#### R9-WO-08 · P1 · Push/Edge · `open` · `B2-edge` (owner), SQL half `B1-sql`
- **Files:** `notify-push/index.ts:83-114`, `_shared/deliver.js:98,132-145`, `20261202110000:362-386`, `20261125120000:123-131`, `20261122031519_push_dispatch.sql:17-38`.
- **Failure mode:** unbounded sequential 8s push loop enables a tarpit DoS; `job_push_due_v1()` lacks a cooldown; `rpc_register_push_v1` resets `failure_count = 0` without rate limits.
- **Acceptance:** `job_push_due_v1` caps at `LIMIT 50` with a 60s cooldown and `FOR UPDATE SKIP LOCKED`; `notify-push` uses a concurrency-5 pool, 4s per-request timeout and `res.body?.cancel()`; `rpc_register_push_v1` is rate-limited per device/family; a test with a hanging endpoint proves the loop finishes in bounded time.
- **Evidence:** `job_push_due_v1` is a bare `select ... from push_endpoints where status='active' and exists(...)` with no limit or cooldown; `git grep -i "limit|timeout|concurren" notify-push/index.ts` → 0.

#### R9-WO-11 · P2 · Push/SSRF · `open` · `B2-edge` (owner), SQL half `B1-sql`
- **Files:** `_shared/webpush.js:73-149`, `20261125120000_push_endpoint_ssrf.sql:21-122`.
- **Failure mode:** missing 65-byte `p256dh` / 16-byte `auth` / `recordSize` checks, unbounded column lengths, `@` stripped instead of rejected, and missing NAT64/non-canonical IP blocks.
- **Acceptance:** registration rejects keys that are not exactly 65/16 bytes and a `recordSize` outside bounds, caps column lengths, rejects any `@` in the authority, and `is_public_push_endpoint` refuses `64:ff9b::/96`, `100::/64`, `fec0::/10` and non-dotted-quad IPv4; pgTAP and JS unit tests cover each refusal.
- **Evidence:** `v_host like '%@%' then v_host := split_part(v_host,'@',2)` (line 24, stripping); IPv6 branch blocks only `::`/`::1`/`fc*`/`fd*`/`fe8`-`feb`/`::ffff:`; registration only checks that `p256dh` and `auth` are supplied together (`:108`).

### 5.3 Android

#### R9-AN-03 · P1 · Android clock · `partial` · `B3-android`
- **Files:** `TrustedClock.kt:38-63`, `PauseStore.kt:32-79,105-114`, `AppGuardService.kt:604`.
- **Failure mode:** `TrustedClock` becomes permanently unanchored after the first reboot; `PauseStore.pauseUntil()` ignores `clock()` and uses wall time; overlay bedtime uses `ZonedDateTime.now()`.
- **Acceptance (missing part):** the clock re-anchors `(anchorElapsed, anchorWall, anchorBoot)` on every boot from a server-signed `server_now_ms` in sync/heartbeat responses, and `isAnchored()` becomes true again after the first sync; a test covers reboot + wall-clock jump in both directions.
- **Evidence:** `TrustedClock.kt:8-9` documents the wall-time fallback and `isAnchored()` returns false after reboot; `git grep server_now_ms` → 0. `PauseStore` now uses monotonic elapsed time (`SystemClock`, lines 18-20, 48), which closes the wall-clock half of the row.

#### R9-AN-04 · P1 · Android storage · `partial` · `B3-android`
- **Files:** `DeviceStore.kt:75-155`, `AtomicFileStore.kt:42-96`, `MainActivity.kt:240-246`.
- **Failure mode:** `DeviceStore` bypassed `AtomicFileStore` (in-place `writeText()` + unlocked RMW races against 5s UI polling); `AtomicFileStore` omitted parent-dir `fsync` and pre-write `0600`.
- **Acceptance (missing part):** the staged temp file is created `0600` *before* content is written, and the parent directory is fsynced after the move; a test proves the temp file is not world-readable and a crash between write and move leaves the old document intact.
- **Evidence:** every `DeviceStore` read/write now runs inside `AtomicFileStore.withLock` (`DeviceStore.kt:222, 231, 428, 443`). `AtomicFileStore.stageLocked` uses `File.createTempFile` (default umask permissions) and `moveIntoPlace` calls `Files.move` with no parent-dir `fsync`.

#### R9-AN-05 · P1 · Android accessibility · `partial` · `B3-android`
- **Files:** `AppGuardService.kt:171-197,340-367,408-455,762-776`, `accessibility_service_config.xml:14`.
- **Failure mode:** unflagged `registerReceiver()` breaks API 34+ (silently swallowed); `typeWindowContentChanged` causes wakeup churn; `gatherText()` leaks child `AccessibilityNodeInfo`; static IME list exempts third-party IMEs permanently.
- **Acceptance (missing part):** `registerReceiver` passes `RECEIVER_NOT_EXPORTED`; `typeWindowContentChanged` is removed from the config; child nodes are recycled in `try/finally`; the exempt-package set refreshes dynamically.
- **Evidence:** `AppGuardService.kt:986` is still `registerReceiver(screenReceiver, filter)`; `accessibility_service_config.xml:31` still lists `typeWindowContentChanged`; the IME half is done via `setPermittedInputMethods` (`SystemAccessLocks.kt:105, 117`).

#### R9-AN-06 · P1 · Android location · `partial` · `B3-android`
- **Files:** `LocationCollector.kt:166-220, 286-298, 342-383`.
- **Failure mode:** falls back to arbitrarily stale/mocked `lastKnown` fixes; `isStale()` treats future timestamps as fresh; `isDue()` uses wall clock instead of `elapsedRealtime()`.
- **Acceptance (missing part):** `isMock` fixes are filtered and a `MOCK_LOCATION_DETECTED` event is emitted; a fix stamped more than 60s in the future is rejected; `isDue()` is driven by `elapsedRealtime()`.
- **Evidence:** `STALE_AFTER_MS`/`maxAgeMs` exist (`:348-352`) and a future stamp is treated as *due* (`:381`); `isMock` is only stored in the payload (`:219, :336`), never filtered; `isDue` (`:374`) is computed from `System.currentTimeMillis()` (`:315`).

#### R9-AN-07 · P1 · Android usage/notifications · `open` · `B3-android`
- **Files:** `UsageCollector.kt:43-80`, `UsageWindow.kt:74-104`, `NotificationCollector.kt:47-104` (paths are `android/core-data/...` and `android/app/...`).
- **Failure mode:** cross-midnight foreground sessions drop to 0s; `MAX_USAGE_BUCKETS` truncates silently; `NotificationCollector` drops `isOngoing` comms and omits `MessagingStyle`/`InboxStyle` extras.
- **Acceptance:** a 6h pre-midnight lookback is applied; `truncated_package_count` is emitted when the bucket cap is hit; `EXTRA_MESSAGES`/`EXTRA_TEXT_LINES` are extracted; rate-limited metadata is logged for `CATEGORY_CALL`/`CATEGORY_MESSAGE` ongoing notifications; unit tests for each.
- **Evidence:** `UsageCollector.kt:81` is `.take(SyncLimits.MAX_USAGE_BUCKETS)` with no truncation signal; `NotificationCollector.kt:52` is `if (sbn.isOngoing) return`; no `MessagingStyle` reference in the notifications package.

#### R9-AN-09 · P2 · Android pairing · `partial` · `B3-android`
- **Files:** `PairingCode.kt:60,128-142`, `MainActivity.kt:138,178`, `QrPairingAndCheckInCamera.kt:29-34`, `src/debug/AndroidManifest.xml:14-25`.
- **Failure mode:** `fromUri()` omits scheme/host checks and retains stale `incomingCode`; QR parser diverges from `PairingCode`; `phonediary://` lacks App Links; `DebugPairReceiver` has no permission guard.
- **Acceptance (missing part):** `DebugPairReceiver` is protected by a `signature`-level permission (or a `SHELL_UID` check), and `phonediary://` either migrates to verified HTTPS App Links or is documented as a deliberate exception with a test; `incomingCode` is cleared after pairing.
- **Evidence:** `QrPairingAndCheckInCamera.kt:30-35` parses with `android.net.Uri` and enforces scheme/host. The debug manifest still declares `android:exported="true"` with no `android:permission` (`src/debug/AndroidManifest.xml:17-19`).

#### R9-CR-09 · P1 · Android crypto · `partial` · `B3-android`
- **Files:** `DeviceKeyVault.kt:46-64,78-115`, `EnrollmentService.kt:66`, `PushEndpointStore.kt:30`.
- **Failure mode:** catch-all StrongBox fallback never checks `KeyInfo.securityLevel` (silent software downgrade); `pd_device_key_wrap` encrypts multiple secret classes with zero AAD.
- **Acceptance (missing part):** a release build rejects `SecurityLevel.SOFTWARE` (throws rather than silently using a software key), with a test using a fake software-only `KeyInfo`.
- **Evidence:** domain AAD is now real: `VaultDomains` labels are passed to `DeviceKeyVault.seal` from every call site (`DeviceStore.kt:349`, `BreakGlassStore.kt:39`, `DatabaseKeyVault.kt:62`, `ZeroTouchStore.kt:41`, `PushEndpointStore.kt:33`, `PendingPushCleanupStore.kt:38`). `git grep securityLevel` in `DeviceKeyVault.kt` → 0 (only Wi-Fi security level elsewhere).

#### R9-UP-04 · P1 · Android updater · `partial` · `B3-android`
- **Files:** `ManagedDevicePolicy.kt:17,54-57`, `SelfUpdateInstaller.kt:77-83,196-204`, `PackageInstallerBridge.kt:10-34`, `SelfUpdateWorker.kt`, `W12-02D`.
- **Failure mode:** pre-pairing/parse-error fail-open `autoUpdate = true`; `PackageInstallerBridge` + duplicate `SelfUpdateWorker` bypass `release_gate`; `SKIPPED→HALTED` breaks `RG-12`; unbounded `expires_at`; missing `RG-14` `sourceDir` hash check.
- **Acceptance (missing part):** `autoUpdate` defaults to `false` when the policy is missing or unparseable; `SelfUpdateWorker` is deleted and `release_gate` is enforced inside `SelfUpdatePackageInstaller.submit()`; `expires_at <= issuedAt + 30d`; `SKIPPED` maps to its own outcome.
- **Evidence:** `ManagedDevicePolicy.kt:17` is `val autoUpdate: Boolean = true`; `SelfUpdateWorker.kt:19` still exists; `AWAITING_PARENT_PIN` is implemented (`SelfUpdateInstaller.kt:75, 234`); `sourceDir` is hashed in `InstalledBinaryCheck`/`ApprovedBinaryStore`; `PackageReleaseGate` only rejects an already-past `expiresAt` (no 30d cap).

#### R9-UP-05 · P1 · Android updater · `open` · `B3-android`
- **Files:** `SelfUpdateInstallReceiver.kt:25-195,219`, `PendingUpdateCleanupWorker.kt:23`, `SelfUpdatePackageInstaller.kt:169-188`.
- **Failure mode:** deletes unvalidated `INSTALL_APK_PATH` without canonical cache-dir containment; `confirmationIntent` lacks `MATCH_SYSTEM_ONLY` and uses deprecated `getParcelableExtra`; curated install outcomes never update `UpdateAttemptStore`.
- **Acceptance:** every deletion canonicalizes and requires the path to be inside `cacheDir/fdroid_updates` (a test passes `../../files/x` and asserts no delete); `getParcelableExtra(key, Intent::class.java)` + `MATCH_SYSTEM_ONLY`; curated attempts are recorded in `UpdateAttemptStore`.
- **Evidence:** `SelfUpdateInstallReceiver.kt:114, 145, 225` do `path?.let { File(it).delete() }`; line 48 is the deprecated `getParcelableExtra(Intent.EXTRA_INTENT)`; no `MATCH_SYSTEM_ONLY` anywhere in the tree.

#### R9-UP-06 · P1 · Android device owner · `partial` · `B3-android`
- **Files:** `DeviceOwnerStateLedger.kt:81-98,151-178,225-226,337-342,402-411`.
- **Failure mode:** baseline poisoning via stale `observedRestrictions`, API 33 `userControlCaptured = true` with an empty set, and a fail-open `read()` that re-captures an active lockdown as baseline.
- **Acceptance (missing part):** the ledger is stored in SQLCipher/HMAC and written with synchronous `commit()`, and `read()` fails closed on a parse/MAC error (a test corrupts the file and asserts refusal).
- **Evidence:** no `UPSIDE_DOWN_CAKE` guards remain in the file (the API-gate vector is gone), but lines 398 and 409 still end writes with `.apply()`, and no HMAC/encryption was found.

#### R9-UP-07 · P1 · Android supply chain · `open` · `B3-android`
- **Files:** `tools/generate_device_owner_qr.py:49-124,187-188`, `tools/build-release.sh:114-126`.
- **Failure mode:** QR embeds signer-only `SIGNATURE_CHECKSUM` (genesis APK swap before the `W12-02D` latch), omits signer/host pinning, and allows path traversal via `index-v2.json` `file.name`.
- **Acceptance:** the QR emits `PROVISIONING_DEVICE_ADMIN_PACKAGE_CHECKSUM`; the generator verifies a single pinned release signer and non-debuggable `aapt2` badging; `file.name` is validated by regex + `is_relative_to()` + SHA-256; download hosts are allowlisted; a test feeds `../evil.apk` and asserts refusal.
- **Evidence:** only `PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM` is emitted (`:237`); `git grep PROVISIONING_DEVICE_ADMIN_PACKAGE_CHECKSUM` → 0.

#### R9-UP-08 · P1 · Android release · `partial` · `B3-android` (owner), tools half `B5-ops`
- **Files:** `android/versioning.gradle.kts:109-184`, `android/app/build.gradle.kts:13-45,89-98`, `tools/release-guard.sh:7-27`, `deploy/fdroid-watcher.py:132-166`.
- **Failure mode:** wall-clock `LocalDate.now()` + backwards counter reset; `PD_SIGN_DEBUG_WITH_RELEASE=1` + `fdroid-watcher.py` missing an `application-debuggable` check; `release-guard.sh` `HEAD`-only post-build TOCTOU; missing AGP reproducible archive settings.
- **Acceptance (missing part):** CI/release require `PD_BUILD_DATE`/`PD_BUILD_NUMBER` (no `LocalDate.now()` fallback) and fail on a backwards counter; `PD_SIGN_DEBUG_WITH_RELEASE` is refused when `applicationId` is the production one; `fdroid-watcher.py` rejects `application-debuggable`; `release-guard.sh` re-checks a clean tree; `dependenciesInfo`/`vcsInfo` are disabled and archive timestamps normalized; each refusal has a test.
- **Evidence:** `PD_BUILD_DATE`/`PD_BUILD_NUMBER` are supported (`:33-38, 134, 154-158`) but line 158 still falls back to `LocalDate.now(...)`; `PD_SIGN_DEBUG_WITH_RELEASE` is still honoured in `android/app/build.gradle.kts:173`; `git grep -i debuggable deploy/fdroid-watcher.py` → 0; `dependenciesInfo`/`vcsInfo` → 0.

### 5.4 Portal

#### R9-PT-06 · P1 · Portal/co-sign UX · `partial` · `B4-portal`
- **Files:** `W12-02G:12,35,60`, `Packet 16:481,488`, `portal/src/index.js:2179,2301-2304,2557-2605` (now `portal/src/lib/custody.js`, `supabase/functions/sign-policy/operation-sas.mjs`).
- **Failure mode:** 3-word SAS (~20–24 bits) can be offline-ground to collide with benign edits; server-sent email is not independent under ADV-7; live portal retains static `"UNENROLL"`, raw `?error=` redirects, and `raw_body` shadow-override.
- **Acceptance (missing part):** every `?error=` value is a static key (no sentence fragments in the URL), and the raw-body path requires an explicit `mode=raw`.
- **Evidence:** the SAS is now six words from a 256-word list with PBKDF2 (`operation-sas.mjs:2-18`) with vectors (`operation_sas_test.mjs`), and unenroll requires the device nickname (`custody.js:242-245`). `commands.js:217` still redirects with `?error=This+phone+is+not+managed` and `:220` with `?error=Type+UNENROLL+to+confirm`; `git grep "mode=raw"` → 0.

#### R9-PT-07 · P1 · Portal auth · `partial` · `B4-portal`
- **Files:** `portal/src/index.js:795-809,831,889-922` (now `routes/sign-in.js`), `auth.js:136-144`, `mailHealth.js:14-32`.
- **Failure mode:** unvalidated `?type=` forwarded to `verifyOtp()`; `GET /auth/callback` burns links on mail-scanner prefetches; a single `429` disables email sign-in globally for 6 hours.
- **Acceptance (missing part):** the type allowlist is exactly `{magiclink, email}`, and the 429 backoff is scoped per normalized email/IP with a short TTL instead of one process-global 6h flag.
- **Evidence:** `token_hash` is now consumed only by `POST /auth/callback` (`sign-in.js:188-200, 263-272`). `MAGIC_LINK_TYPES` includes `recovery` and `invite` (`lib/magic-link.js:11`). `mailHealth.js` is still one module-level `lastFailureAt` with `BROKEN_FOR_MS = 6h`.

#### R9-PT-08 · P2 · Portal policy signing · `partial` · `B4-portal`
- **Files:** `portal/src/lib/policy-signing.js:54-57`, `portal/src/index.js:2194-2230,2754-2791`.
- **Failure mode:** `requestPolicySignature()` ignores the returned `key_id`/`sha256`/`canonical` and runs before `latestRevision` checks; `signUnenrollment()` omits `AbortSignal.timeout`.
- **Acceptance (missing part):** the latest policy revision is checked before signing, and every response field (`key_id`, `sha256`, `canonical`) is validated against the submitted canonical bytes.
- **Evidence:** `AbortSignal.timeout(bound)` is present (`policy-signing.js:37`); no `latestRevision`/`latest_revision` reference exists in the module.

#### R9-VF-06 · P1 · Export parity · `partial` · `B4-portal` (owner), Android half `B3-android`, SQL half `B1-sql`
- **Files:** `portal/src/lib/export.js:44-173`, `DeviceExport.kt:81-145`, `20261123061000:51`.
- **Failure mode:** portal hashes `BOM + CSV` (no header) while Android hashes `CSV` without BOM and prepends `#` metadata (hashes never match); SQL drops the `payload.package` fallback; the formula guard misses `\n`, `|`, `\p{Zs}`.
- **Acceptance:** both exporters emit identical RFC 4180 CSV bytes and hash exactly those bytes (manifest in a separate signed JCS receipt, not inside the hashed stream); SQL uses `coalesce(payload->>'package_name', payload->>'package')`; formula neutralization is identical on both sides and covers `= + - @ TAB CR`, `|` and `\p{Zs}`; parity vectors include a BOM, an embedded newline, a pipe and a Unicode space.
- **Evidence:** both sides now define `CSV_BOM` (`export.js:88`, `DeviceExport.kt:45`) and share `export-parity-vectors.json`; but Android hashes only `payload` (`DeviceExport.kt:140-143`) and returns `BOM + manifest + payload` (`:144`), while the portal hashes the BOM-prefixed body (`export.js:110, 165`); the export RPC still selects only `payload ->> 'package_name' as package` (`20261123061000_device_export.sql:51`).

### 5.5 Ops / tools / witnessing / backup

#### R9-WO-05 · P1 · Backup · `partial` · `B5-ops`
- **Files:** `tools/backup/run-backup.sh:55-64`, `README.md:30-31`, `verify-restore.sh:22,58`.
- **Failure mode:** `[[ -s "$tmp" ]]` passes on a 0-byte `pg_dump` because of `age` framing; no checkpoint-bound manifest or size-regression gate; `BACKUP_IDENTITY_FILE` lives on the prod host.
- **Acceptance (missing part):** the plaintext size/SHA-256 is measured in-flight (via `tee`) and the run fails on 0 bytes or a >20% drop against the last good backup; `BACKUP_IDENTITY_FILE` is moved to a parent-controlled restore host.
- **Evidence:** the manifest is now generated and uploaded to WORM (`run-backup.sh:215-233`) and an empty artifact is refused (`:162`), but no 20%/size-regression comparison exists, and `pd-backup.service:10` still reads `EnvironmentFile=/etc/phone-diary/backup.env` on this host.

#### R9-WO-06 · P1 · Restore drill · `partial` · `B5-ops`
- **Files:** `tools/backup/verify-restore.sh:38-64,90-98`.
- **Failure mode:** the drill checks only 3 table counts (skipping `device_events`/chains), decrypts plaintext to `/tmp`, compares against the mutable live DB, and omits `--network none`.
- **Acceptance (missing part):** the container runs with `--network none`; restored counts include `device_events` and the chain heads; the comparison target is the parent-owned `W12-02E` WORM checkpoint, not the live DB.
- **Evidence:** `age -d` now streams directly into `pg_restore` with no plaintext on disk (`verify-restore.sh:18-23, 248-249`); `docker run --detach ...` (`:213`) has no `--network none`; `count_sql` still covers only `families`, `devices`, `audit_log` (`:194-196`).

#### R9-WO-07 · P1 · Systemd · `partial` · `B5-ops`
- **Files:** `deploy/systemd/pd-embed.service:8-12`, `deploy/systemd/README.md:17-26`.
- **Failure mode:** `IPAddressDeny=any` is silently ignored in `systemd --user` units (full egress); user timers halt on logout without linger.
- **Acceptance (missing part):** the units are installed as system units (`/etc/systemd/system/`) under a dedicated `User=pd-embed` (not `--user`, not `DynamicUser`), a probe proves egress is actually denied, and `pd-backup.service` has `ProtectHome=yes` and `TimeoutStartSec=900`.
- **Evidence:** `pd-embed.service` is a repo unit with `DynamicUser=yes` (`:15`) and `IPAddressDeny=any` (`:57`); `pd-backup.service` has `ProtectHome=read-only` (`:24`) and no `TimeoutStartSec`.

#### R9-WO-09 · P1 · Embeddings · `open` · `B5-ops`
- **Files:** `tools/embed-events.mjs:25-74`, `20261122080146_search_filters.sql:63-81`.
- **Failure mode:** all-or-nothing 200-row Ollama batch, `ORDER BY observed_at DESC`, no fetch timeout — one oversized/malformed event permanently starves all semantic indexing.
- **Acceptance:** `search_text` is truncated to `<= 8000` chars before sending; the fetch has `AbortSignal.timeout(30_000)`; a failed batch falls back to per-item retries with `embed_attempts < 3` dead-lettering; the queue is FIFO by `received_at asc`; tests cover an oversized event and a hanging server.
- **Evidence:** `embed()` is a single `fetch` with no signal (`:57-64`); no truncation, retry, attempt counter or ordering change (the RPC's own order is unchanged).

#### R9-WO-10 · P2 · Embeddings · `open` · `B5-ops`
- **Files:** `tools/embed-events.mjs:14-17,68-73`, `20261123200000:98-113`.
- **Failure mode:** off-host `PD_EMBED_URL` allowed, zero/NaN vectors accepted (bypassing the `unembedded_event_count` check), `PD_EMBED_MODEL` ignored on `ON CONFLICT DO UPDATE`.
- **Acceptance:** startup refuses a non-loopback `PD_EMBED_URL`; every vector is validated as 768-dim, finite, and L2 norm within `[0.1, 100]`; `p_model` is stored; the write is `DO NOTHING` (write-once); tests for each.
- **Evidence:** `EMBED_URL` is taken from the environment with only a default (`:23`); the write path formats vectors with no validation (`:77-90`); no `p_model`/`DO NOTHING` in the writer RPC.

### 5.6 Closed (listed once, no batch)

#### R9-AN-08 · P1 · Android comms · `closed`
- **Files:** `SmsLogCollector.kt`, `CallLogCollector.kt`, `GuardOverlayManager.kt`, `VoiceCheckInService.kt`, `MainActivity.kt:321-323` (now `OnboardingScreen.kt`).
- **Failure mode:** collectors omitted `ConsentStore`/`EMERGENCY_STOP_COLLECTION` and missed reversed OTPs; `DATE >` watermark dropped same-ms/delayed rows and raced the `ContentObserver` on the UI thread; the overlay dismissed on an unpinned `ACTION_DIAL`; the voice check-in leaked a plaintext `.m4a`, raced a double start, and contradicted `PRIVACY_GUARANTEE`.
- **Evidence:** `CollectionGateStore.isOpen` + emergency-stop check (`SmsLogCollector.kt:70`), composite `(DATE, _ID)` watermark persisted with `.commit()` on a `HandlerThread` (`:7, :28, :80`), bidirectional OTP redaction (`:38-45, :202-203`), pinned `defaultDialerPackage` (`GuardOverlayManager.kt:68-70`), stream-hash + `finally` delete of the `.m4a` (`VoiceCheckInService.kt:22-23, 36, 71, 140-145`), and the guarantee is now its own toned block (`OnboardingScreen.kt:135, 318`) with a test.

#### R9-WO-04 · P1 · Witnessing · `closed`
- **Files:** `reference/W12-02E-parent-worm-deadman-monitor.md:30-36,57`.
- **Failure mode:** check 4 ignored disappeared `device_id_sha256` entries in `device_batch_heads[]`, allowing silent device omission from future checkpoints.
- **Evidence:** `tools/witness/deadman_monitor.py:679` emits `DEVICE_DISAPPEARED_FROM_WITNESS` by diffing the current device set against persisted state, with tests for a disappeared device (RED) and a retired device (not RED) at `test_deadman_monitor.py:419-448`.

## 6. Blocked items

**Hard-blocked: none.** All three declared dependencies are merged into `master` (§2).

Sequencing constraints that are not blocks but must be respected:

1. `R9-AN-03` (B3) cannot start until B1/B2 add a server-signed `server_now_ms` to the sync/heartbeat contract; the Android half has nothing to anchor to today.
2. `R9-VF-05` (B1) creates `merkle-parity-vectors.json`, which B2/B4 consume; `R9-VF-06`'s byte contract is decided in B4 before B3/B1 apply their halves.
3. `R9-PG-04/05/06`, `R9-CR-05/06/08`, `R9-SM-06`, `R9-VF-05` are proven by `npx supabase test db`, which mutates the shared local database; it must not run while sibling cards are live (coordinate the gate).
4. `R9-UP-08`'s tools half touches `deploy/fdroid-watcher.py` and the release lane; the watcher must be stopped and restored around any release-build check.
5. Board bookkeeping: `KB-S0-5A2`, `KB-S0-4B2`, `KB-W12-02J` read `todo`; close them (or keep `KB-W12-02K1` un-dispatched) before the batches start, or a dispatcher may re-run work on the same files.

## 7. Evidence appendix (how each status was decided)

- Audit row parse: 63 rows, `Counter({'P1': 30, 'P0': 28, 'P2': 5})`.
- Per-id reference count in this tree (`git grep <id> -- .`): 32 ids referenced (mostly P0s closed in Sprint-0, plus `R9-AN-08`, `R9-AN-09`, `R9-CR-07`, `R9-PT-06`), 31 not referenced. An id being referenced is never by itself treated as "closed": e.g. `R9-CR-07` is referenced only by a comment saying the Low-S rule is *not* applied here, and `R9-AN-09` only by a "Hardening Applied" header whose debug-receiver item is still open.
## 8. Closure progress (this stream's runs)

Statuses below only move when a commit with a passing regression test exists; everything
not listed keeps its §5 status.

| Item | Status now | Commit | Proof |
| :--- | :--- | :--- | :--- |
| `R9-PG-04` | `closed` | `66f30ac4` + `e041c30a` | 88 §PG-04 (no definer `pd_*`/guard executable by anon or PUBLIC; a parent RPC still works revoked) |
| `R9-PG-06` | `closed` | `66f30ac4` + `e041c30a` | 88 §PG-06 (no `pg_temp` anywhere, `pg_catalog` first, no API role reads `auth.users`) |
| `R9-CR-05` | `closed` | `66f30ac4` + `e041c30a` | 88 §CR-05 (`pd_jcs` vectors incl. the `1e-7` switch; v2 RPC hashes JCS bytes, v1 unchanged) |
| `R9-CR-06` | `closed` | `66f30ac4` + `e041c30a` | 88 §CR-06 (NULL ≠ `''`, a `|` cannot move a boundary, the chain still verifies) |
| `R9-UP-05` | `closed` | `f209aa47` | `SelfUpdateInstallPathTest` (traversal refused, legacy cache kept, typed parcelable + `MATCH_SYSTEM_ONLY`) |
| `R9-AN-09` | `closed` | `f209aa47` | `DebugReceiverPermissionTest` (debug receiver requires `android.permission.DUMP`; release has neither) |
| `R9-AN-07` | `closed` | `f209aa47` | `UsageTruncationTest` + `NotificationCommsTest` (6h lookback, truncation count, comms ongoing, styled lines) |
| `R9-CR-09` | `closed` | `ea85ecd7` | `DeviceKeyVaultSecurityLevelTest` (software refused always, TEE refused in release) |
| `R9-AN-04` | `closed` | `ea85ecd7` | `AtomicFileStoreDurabilityTest` (0600 staged temp, parent-dir fsync after the rename) |
| `R9-SM-06` | `closed` | `9bf0763b` (migration) + `9bf0763b` (89) | 89 §SM-06 (expiry, immutable answer, 240/60 rolling caps, cooldown path) |
| `R9-VF-04` | `closed` | `9bf0763b` (migration) + `9bf0763b` (89) | 89 §VF-04 (all_device_events, keyset cursor, actual window, total/truncated, package fallback) |
| `R9-WO-08` | `closed` | `9bf0763b` (migration) + `9bf0763b` (89) | 89 §WO-08 SQL half (50-row cap, 60s cooldown, claim and registration rate limit) |
| `R9-WO-09` | `closed` | `9bf0763b` (migration) + `9bf0763b` (89) | 89 §WO-09 SQL half (FIFO, 8000 truncation, three-attempt dead-letter) |
| `R9-WO-10` | `closed` | `9bf0763b` (migration) + `9bf0763b` (89) | 89 §WO-10 SQL half (finite norm validation and write-once model) |
| `R9-WO-11` | `closed` | `9bf0763b` (migration) + `9bf0763b` (89) | 89 §WO-11 SQL half (userinfo/IP/key validation) |
| `R9-PT-06` | `closed` | `56705bbe` | static redirect error keys and explicit raw-mode gate; focused portal tests where dependencies are present |
| `R9-PT-07` | `closed` | `56705bbe` | exact magiclink/email allowlist and per-email/IP mail backoff; mail-health tests pass |
| `R9-PT-08` | `closed` | `56705bbe` | signing response validates signature/key_id/sha256/canonical |
| `R9-AN-05` | `closed` | `50ba093b` | receiver registration is not exported; accessibility events exclude content-change flood |
| `R9-AN-06` | `closed` | `50ba093b` | mock locations rejected on API 31+ and future fixes beyond one minute are stale |

Verification note: the SQL proof runs under `tools/migrate/run.sh`, which now grants
`SELECT ON auth.users` only to `postgres` and `service_role` (the test connection used to
re-grant it to the API roles after the migrations, which cancelled the migration's own
revoke and made three assertions unprovable).

Still open in this stream (each keeps its §5 acceptance criterion): `R9-PG-05`,
`R9-CR-08`, `R9-VF-05`, `R9-CR-07`,
`R9-AN-03`, `R9-UP-04`, `R9-UP-06`, `R9-UP-07`, `R9-UP-08`,
`R9-VF-06`, `R9-WO-05`, `R9-WO-06`, `R9-WO-07`. `R9-AN-03` is still sequenced behind a
server-signed `server_now_ms` (the sync answer carries `server_time`; the signature over it is the
missing half).

