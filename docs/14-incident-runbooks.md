# Incident runbooks and SLO dashboards

> Part of the Phone Diary specification. Index: [README](../README.md) · §13.17, §13.14

This is the page an operator opens at 03:00. It assumes the deployment described in
[docs/03-backend-operations.md](03-backend-operations.md): Hono portal on loopback, Supabase,
cloudflared, one child phone per family and a nightly encrypted dump.

Two things precede the runbooks, because a page without them is guesswork: what the
watcher measures, and how to read it.

---

## 1. The SLOs, as implemented

`tools/ops/alerts.mjs` runs from `phone-diary-alerts.timer` every 60 s. It reads the portal's
`/metrics` (loopback), the backup sentinel, `job_runs`, `ops_alerts` and `devices.info` with
the service-role key, then evaluates the table below. It never writes to the database.

| Alert code | SLO | Warn | Critical | Runbook |
|---|---|---|---|---|
| `PD-ALERT-PORTAL-SLOW` | portal response p95 (SSR) | ≥ 200 ms ×2 checks | ≥ 500 ms | RB-02 |
| `PD-ALERT-PUSH-SLOW` | UnifiedPush wake delivery p95 | ≥ 5 s | ≥ 15 s | RB-01 |
| `PD-ALERT-BACKUP-STALE` | age of the last finished backup | ≥ 26 h ×2 checks | ≥ 48 h | RB-04 |
| `PD-ALERT-BACKUP-FAILED` | last backup run exited 0 | — | exit ≠ 0 ×2 checks | RB-04 |
| `PD-ALERT-DB-PRESSURE` | database share of the 500 MB budget | ≥ 75% ×2 | ≥ 85% | RB-01 |
| `PD-ALERT-INGEST-429` | share of ingest calls answered `PT429` | ≥ 1% ×2 | ≥ 5% | RB-01 |
| `PD-ALERT-SYNC-ERRORS` | share of sync attempts that failed | ≥ 2% ×2 | ≥ 10% | RB-01 |
| `PD-ALERT-JOB-STALE` | scheduled jobs three cadences late | ≥ 1 ×2 | ≥ 2 | RB-01 |
| `PD-ALERT-SUPABASE-DOWN` | Supabase answers its health probe | — | probe fails ×2 | RB-01 |
| `PD-ALERT-DPC-TAMPER` | a paired phone reported Device Owner and no longer does | — | immediate, P0 | RB-04 |

Rules that decide whether a page arrives at all:

- **Hysteresis.** A warning needs two consecutive breaching checks; a critical opens on the
  first. An open alert resolves after **five** consecutive clean checks, so a series that
  dips under the line for one scrape does not produce "resolved, open, resolved".
- **Re-notification.** An open alert is sent again at most every 6 h, not every minute.
- **Quiet hours** are 21:00–07:00 `America/Los_Angeles` (wall clock, DST included) for every
  alert **except** `PD-ALERT-DPC-TAMPER`, which pages immediately: a child who can uninstall
  the app is not a morning problem. A page held by quiet hours is delivered when the window
  ends, marked as deferred.
- **No data is not a green number.** A metric that could not be read neither opens nor
  resolves anything, and `/metrics` exports `phone_diary_ingest_measured 0` rather than 0%.
- **Two series are not measured by this host yet.** `PD-ALERT-PUSH-SLOW` (UnifiedPush has no
  server-side delivery receipt) and the two client-observed ratios (ingest 429s and sync
  failures are counted on the phone) report `no_data` until an operator supplies counters in
  `PD_CLIENT_SLO`:

  ```json
  { "ingest": { "requests": 1200, "limited": 4 }, "sync": { "requests": 480, "errors": 2 } }
  ```

  They are defined and wired, and they will not page on a number nobody measured. Test the
  wiring with `node tools/ops/alerts.mjs --dry-run --simulate ingest_429_ratio=0.08`.

## 2. Read the dashboard

The portal serves OpenMetrics on **127.0.0.1 only**, with the same guard as
`/health/detail`: a loopback peer, no forwarding header (`CF-Connecting-IP`,
`X-Forwarded-For`, `X-Real-IP`, `Forwarded`), or the bearer token. It is never in the
cloudflared ingress — check with `curl -sI https://portal.example/health/detail`: that must
answer 404 from behind the tunnel.

```sh
curl -s http://127.0.0.1:8090/metrics | grep -E 'storage_band|backup_|jobs_late|ops_age'
node tools/ops/alerts.mjs --dry-run          # what the next tick would conclude
tools/ops/status.sh                          # the database's own view, read-only
journalctl -u phone-diary-portal -o cat -n 200 | jq -r 'select(.event=="request")'
```

| Metric | Means |
|---|---|
| `phone_diary_portal_request_duration_seconds_bucket{route="…",le="…"}` | SSR latency per route class; the p95 the SLO is about is computed from these buckets |
| `phone_diary_storage_band{band="ok\|warn\|high\|critical"}` | the circuit breaker's band, exactly one series at 1 |
| `phone_diary_storage_shedding` | 1 while the breaker is deleting archived rows or vectors |
| `phone_diary_database_used_ratio` | database size ÷ budget (default 500 MB) |
| `phone_diary_backup_age_seconds`, `phone_diary_backup_last_success` | the nightly dump's freshness and result |
| `phone_diary_jobs_late` | scheduled jobs three cadences late |
| `phone_diary_ops_age_seconds` | how long ago the watchdog last completed; **growing means the watchdog is dead**, and no alert about that exists by design (nobody to send it) |
| `phone_diary_portal_requests_total{route,status}` | request counts by route class and status class — five statuses, so cardinality is bounded by the route table, never by a URL |

**Log lines.** One NDJSON document per request on stdout, captured by journald and capped at
200 MB / 14 days by `deploy/journald/50-phone-diary-caps.conf`. The fields are an allow-list;
unknown fields are dropped, and free text is redacted for JWTs, bearer tokens, e-mail
addresses, coordinates and long opaque blobs. `request_id` is a UUIDv7 in the response's
`X-Request-Id` and in `audit_log` (`append_audit()` reads it from the backend call), so a
parent's "who looked at this" and the portal line that served it are joinable.

```sh
journalctl -u phone-diary-portal -o cat | jq -r 'select(.request_id=="0190…")'
```

## RB-01 — The backend is down, paused, or full

**Symptoms:** `PD-ALERT-SUPABASE-DOWN`, `PD-ALERT-JOB-STALE`, `PD-ALERT-DB-PRESSURE`,
`PD-ALERT-INGEST-429`, `PD-ALERT-SYNC-ERRORS`; the portal answers 503 on every page that
needs data while `/health` stays up.

1. **Is it the database or the portal?**
   ```sh
   curl -s -o /dev/null -w '%{http_code}\n' https://<project>.supabase.co/auth/v1/health
   curl -s http://127.0.0.1:8090/health/detail      # loopback only; reports supabase target
   systemctl --user status phone-diary-portal
   ```
2. **Free-tier pause.** A project with no activity for 7 days is paused, and the free tier
   has no SLA. Unpause in the Supabase dashboard, then confirm `auth/v1/health` returns 200
   and that `job_runs` is ticking again:
   ```sh
   tools/ops/status.sh        # last_success_at for retention, heartbeats, storage, liveness
   ```
   If jobs do not resume, `pg_cron` did not come back with the project: re-run the migration
   that schedules them (`20261207120000_job_runs_and_ops_alerts.sql` is idempotent) or
   `select cron.schedule(...)` by hand.
3. **Storage pressure.** At 75% nothing has been deleted yet; at 85% the breaker is already
   deleting archived rows past 90 days, and at 95% past 30 days and their vectors.
   ```sh
   tools/ops/status.sh | head -8
   supabase db size            # or: select pg_size_pretty(pg_database_size(current_database()));
   ```
   Do **not** delete `device_events` by hand to buy room: the retention sweep and the breaker
   are the two supported paths and both preserve the audit log, policies and keys. If pressure
   is genuine, the decision to make is a bigger plan, not a smaller diary.
4. **Rate limiting.** `PT429` means the phone kept its queue and will retry — the ingest path
   is fail-safe by design. A sustained 429 rate above 1% with normal phone counts is a runaway
   producer: find the phone in `device_events` counts and check its capture policy.
5. **Close the incident:** the alert resolves by itself after five clean checks. Confirm with
   `node tools/ops/alerts.mjs --dry-run` rather than by silence.

**Do not** restart the portal "to be safe" while Supabase is down: it will come back with the
same 503 and lose the in-memory metric window that says when the outage began.

## RB-02 — The portal is slow, or the tunnel is down

**Symptoms:** `PD-ALERT-PORTAL-SLOW`, or every page times out while `/health/detail` on
loopback is fine; Cloudflare error 502/1033.

1. **Local first.** If loopback is fast and the tunnel is not, the problem is the tunnel:
   ```sh
   curl -s -o /dev/null -w '%{time_total}\n' http://127.0.0.1:8090/health
   systemctl status cloudflared
   journalctl -u cloudflared -n 100 --no-pager | grep -iE 'error|refused|timeout'
   cloudflared tunnel info <tunnel-name>
   ```
2. **Slow but up.** `phone_diary_portal_request_duration_seconds_bucket` per route names the
   class: `device-diary` and `device-export` are the two that read a lot of rows. Check
   Supabase RTT (`phone_diary_supabase_rtt_seconds`) before blaming the portal — a 3 s RTT to
   the backend is the usual answer.
3. **DNS/routing.** A tunnel restart keeps routing; a DNS change does not. Verify the public
   name resolves and reaches the same origin, then that the loopback listener is still
   loopback-only:
   ```sh
   dig +short portal.<domain>
   curl -sI https://portal.<domain>/health/detail   # must be 404
   ```
4. **Do not** expose `8090` directly, and do not add a Cloudflare Access policy change while
   debugging routing: two changes at once makes the next measurement useless.

## RB-03 — A signing key or the break-glass KEK may be compromised

**Applies to:** the Ed25519 policy-signing key, `app.breakglass_kek`, `app.deletion_receipt_key`,
`app.attestation_secret`. **Severity: critical, always.** A leaked policy key lets an attacker
sign a policy a phone accepts; a leaked break-glass KEK lets them mint offline release codes.

1. **Contain.** Stop publishing: `systemctl --user stop phone-diary-policy-publisher` (or do
   not run `tools/publish-policy.sh`). If the host is suspect, cut the tunnel before rotating:
   a rotation performed on a compromised host rotates into the attacker's hands.
2. **Rotate the policy key.** Generate a new Ed25519 pair off-host, register the public half
   (`signing_keys`, status `active`), keep the old one `retired` so existing policies still
   verify, publish **one** new policy revision at the current revision + 1. Phones accept it
   because the key is trusted by the pinned public key, not by its age.
3. **Rotate the KEKs.** These live in the database as `alter database postgres set …`, i.e.
   host-only settings:
   ```sh
   docker exec -i supabase_db_phone-diary psql -U supabase_admin -d postgres \
     -c "alter database postgres set app.breakglass_kek = '<new 32+ char value>'"
   ```
   Then have every phone re-register its seed (`rpc_register_breakglass_seed_v1`) before the
   next break-glass attempt: the old wrapped seeds are unreadable under the new KEK by design.
   A deletion receipt signed under the old key still verifies against the key it names; new
   receipts use the new one.
4. **Audit.** `audit_log` is append-only; read it, do not edit it:
   ```sql
   select created_at, action, actor_kind from audit_log
   where action in ('PUBLISH_POLICY','DERIVE_BREAKGLASS_CODE','FAMILY_DELETE')
   order by created_at desc limit 100;
   ```
5. **Disclose.** If a child's phone could have received an attacker-signed policy, the family
   must be told; the audit chain is what makes the answer precise.

## RB-04 — A phone lost its diary, its Device Owner, or its backup

**Symptoms:** `PD-ALERT-DPC-TAMPER` (a phone that had Device Owner no longer does),
`PD-ALERT-BACKUP-STALE`, `PD-ALERT-BACKUP-FAILED`, or a parent reporting an empty device page.

**The backup is not the diary.** The server holds at most the retention window plus the
archive; the phone's SQLCipher database is the system of record for what it recorded. A restore
puts the server right; it does not put a wiped phone's history back.

1. **Check what the backup actually is before relying on it.**
   ```sh
   cat /var/lib/phone-diary/backup-status.json | jq
   ls -l /var/backups/phone-diary | tail -5
   sha256sum /var/backups/phone-diary/<artifact>      # must equal the sentinel's sha256
   ```
   A stale sentinel with a fresh file (or the reverse) means the unit and the sentinel disagree;
   trust the file's mtime and digest, then fix the unit.
2. **Restore into a scratch database, never over production first.**
   ```sh
   tools/backup/verify-restore.sh <artifact.dump.age>   # streamed digest check | age -d | pg_restore to a scratch db
   # On a host without docker or the offline identity, the digest half alone:
   PD_RESTORE_DRY_STREAM=1 tools/backup/verify-restore.sh <artifact.dump.age>
   ```
   Compare row counts against the sentinel's `bytes` and a known device's event count before
   promoting anything.
3. **Device Owner loss (P0).** The app cannot re-take Device Owner without provisioning. Decide
   with the parent: re-provision from a factory reset with the zero-touch QR (a 641-byte
   Android Enterprise document; the portal's pairing page renders it), or run in the ordinary
   install tier, where the guard is the Accessibility service and the child can disable it.
   Record the decision — it is a change to what the product can promise for that household.
4. **Corrupted local database.** A phone whose Keystore key is gone cannot open `diary.db`; it
   reports "cannot open the store" rather than starting empty beside the old bytes. The
   recovery is a re-install and re-enrollment, which loses un-synced entries; tell the parent
   what was unsynced (`device_collection_gaps`) before doing it.
5. **Close:** a backup alert resolves after five clean checks; a tamper alert stays open until
   the condition is gone from the next check (the phone reports Device Owner again).

## RB-05 — A bad release is on F-Droid

**Symptoms:** a new version misbehaves on real handsets; `fdroid.freyajeffers.rocks` serves it;
phones auto-update within minutes.

1. **Halt, don't delete.** Unpublishing an APK does not un-update a phone that already took it,
   and an index that loses a version makes clients keep whatever they have. Stop
   `fdroid-watcher.service` first so nothing new is ingested while you work.
2. **Publish a fixed version with a higher `versionCode`.** Android will not install a lower
   code over an installed one (`INSTALL_FAILED_VERSION_DOWNGRADE`) except with `-d` on a
   debuggable build. `tools/check-version-order.sh` refuses a code at or below the highest
   published APK — that refusal is the guard, not an obstacle.
3. **Verify the artifact before it spreads:** the release APK is release-signed and not
   debuggable; `tools/build-release.sh` checks both, and `tools/reproducible_build.py` proves
   the unsigned bytes match a rebuild from the tag.
4. **If the release channels disagree** (GitHub release vs F-Droid vs mirror), the signed index
   is the source of truth: `deploy/fdroid-mirror.py check` walks the mirrors and exits 0 only
   when at least one serves a verifiable copy.
5. **After the fix:** re-enable the watcher, confirm the new `entry.jar` is last-written by
   watching the mirror log, and tell the family-facing channel what changed — the CHANGELOG
   entry is written for that reader.

---

## RB-06 - A parent lost every way in (locked or lost sign-in identity)

**Symptoms:** a parent cannot sign in and none of the portal's three doors work:
the Google account is locked (so no Google sign-in and no Gmail for a magic link), the
account has no passkeys (or the only device holding them is gone), and their password -
if any - is unknown. The portal itself is healthy; this is one account, not an outage.

**What this runbook may and may not do.** It restores a parent's *way in*. It never
mints a session, a magic link, an access token, or a recovery session for the person
asking, and it never prints one: an operator holding the service-role key can change an
account, but the account holder is the one who signs in afterwards. If the person
asking is already inside a live session on some browser, stop here and use the portal's
ordinary pages from that session instead.

**Decide first: is there any other parent?** A family has at least one owner. If
another adult in the household still has a working sign-in, the safe, audited path is
theirs (steps 1-2). The operator path (step 3) is for a household with no remaining
working account.

1. **Another parent in the household (preferred, fully audited).**
   - That parent signs in to the portal and opens the family's **household** page.
   - They issue an invite (`rpc_create_invite_v1`). An invite is a single-use token
     valid for **7 days**, delivered as a link - have them send it to the locked-out
     person by a channel that does not depend on the locked account (another mailbox,
     SMS, in person).
   - The locked-out person accepts the invite at `/join/<token>` while signed in with
     *any* working identity (a different email, or a fresh Google account). Invite
     acceptance requires the authenticated email to match the invite email exactly, so
     issue the invite to the address they can actually read.
   - Then the old membership is dealt with from the household page: an owner sets the
     new account's role with `rpc_set_member_role_v1` (roles: `owner`, `parent`,
     `viewer`; owners cannot have an expiry) and removes the unreachable one with
     `rpc_remove_member_v1`. Both write `MEMBER_ROLE_CHANGED` / `MEMBER_REMOVED` to the
     audit chain. The last-owner trigger refuses removing or demoting the final owner,
     so promote first, then remove.

2. **Change the account's address instead (needs one live session).** The portal's
   `/account` page drives GoTrue's email-change flow: the parent enters a new address and
   confirms it from the mailbox. With Supabase's default secure email change, both the
   old and the new address must confirm - when the old mailbox is unreadable that fails,
   and relaxing the project's secure-email-change setting is a deliberate downgrade to
   record, not a quiet switch. This keeps the same user id, memberships, passkeys and
   sessions.

3. **Operator path: no working session anywhere, service-role access in hand.**
   This is an owner-only, out-of-band action on the same surface `tools/dev-seed.sh`
   uses against a local stack; against production it must be done carefully:
   - Take the user id from the family's household page or `family_memberships` - never
     guess it from an email address.
   - Change only what is broken: set a new email address and/or reset the password via
     GoTrue's admin user endpoint (`PUT /auth/v1/admin/users/<id>`), with the service-role
     key from `~/.config/phone-diary/` (0600). Never paste the key or the response
     anywhere.
   - Hand the new address and a temporary password to the account holder **out of band**,
     with instructions to sign in, then immediately change it on `/account` and enrol a
     passkey. The temporary credential is a handoff, not a session: do not log in as the
     parent yourself, and do not open their family pages.
   - If the family split custody or bound policy-signing keys to that user, check
     `/f/:familyId/custody/keys` before and after: a new identity can change who can
     co-sign.
   - Record it: write what changed, why, and who authorized it in the incident notes.
     GoTrue admin changes do not appear in the app's audit chain, so the note is the
     only record.

4. **If neither the old mailbox nor any session exists and there is no second parent:**
   the household cannot be recovered without the operator path in step 3, and if there
   is no operator (nobody holds the deployment's service-role key) it cannot be
   recovered at all - the diary is readable only through a device that still holds its
   key. Say that plainly rather than attempting a workaround.

5. **Close:** the parent reports a successful sign-in and a fresh passkey; check
   `/account/sessions` together and sign out any session that should not exist.

---

## RB-07 — Parent-authenticated recovery of an existing phone

Use this for a reinstall, a lost device session, or a debug/release switch where the
parent wants the existing phone's identity and history back. Do **not** use the
pairing-code flow, mint a parent session from an agent, or choose **Start over** unless a
destructive reset was explicitly intended.

**What "recovery" means here.** The device row already exists on the server. Recovery
re-binds the phone's session and signing key to that row. It creates no phone, clears no
app data, and writes no policy, policy revision or acknowledgement.

### RB-07.1 The normal flow, end to end

1. **The parent signs in to the portal** and opens the exact phone: `/f/<family>/devices/<device_id>`.
   The recovery panel is **Recover this existing phone**, above the Danger Zone. It asks
   *"Which phone is being recovered?"* and lists the family's phones as radio buttons: each
   row names the nickname, the model and enrollment state, and `device <device_id> · family <family_id>`.
   There is deliberately no field that accepts a typed recovery code, because a code not
   bound to a chosen device is a pairing code with a different label. A viewer sees a
   sentence in place of the controls.
2. **The parent selects the phone and presses "Issue a recovery code".** The server
   (`rpc_create_device_recovery_code_v1`) checks that the session is a signed-in,
   non-anonymous `owner` or `parent` of that family, and that the device is a row of that
   family. A 15-minute, single-use code is shown beside the target facts (family, device id,
   model, nickname), with its expiry as a sentence, a `<time>` and (with JavaScript on) a
   countdown. It is shown once: the code travels in an HttpOnly cookie scoped to that one
   device page (two minutes), never in the URL, so a reload hides it while the code itself
   stays valid for its full 15 minutes. Audit: `CREATE_DEVICE_RECOVERY_CODE`.
3. **Pressing the button again is idempotent.** While an unconsumed, unrevoked code is
   live, the same code is shown again with the time it has left, headed **"This is the code
   you already had"**. Nothing new is created. Audit: `REUSE_DEVICE_RECOVERY_CODE`.
4. **If the code was exposed or the target must change:** **"Revoke it and issue a new code"**
   revokes the old code (`REVOKE_DEVICE_RECOVERY_CODE`, reason `superseded`, linked through
   `superseded_by`) and mints a new one. **"Revoke this code"** retires it and mints nothing.
5. **Read the target nickname/model, the device id and the expiry to the person holding the
   phone.** They should confirm the phone in their hand is the one named.
6. **On the phone:** open Phone Diary setup, type the code (eight symbols, never
   containing I, O, 0 or 1; separators and spaces are ignored), and choose the **Recover**
   tab (a legacy hex code selects recovery by itself). The screen says what a recovery
   code does before the button is pressed. Press **"Recover this phone now"**. (A code
   typed under **Pair** is tried as pairing first, because the two kinds share one shape,
   and only a `NOT_FOUND` answer sends it down the recovery path; a mistyped code can
   never spend a recovery attempt against a device row.)
7. **The phone presents only its own unchanged install identifier** (`install_id`, a
   random per-installation UUID stored in the app's private preferences) and its hardware
   key, using its own device session: the stored one when it can still be renewed,
   otherwise a freshly signed-in anonymous account. It never asks for or holds a parent
   session or a service-role key. The server (`rpc_consume_device_recovery_v2`) consumes
   the code only if the identifier matches the selected device row.
8. **On success** the server re-binds `user_id`, `nickname`, `nickname_set_by`,
   `public_key_pem`, `key_fingerprint`, `enrollment_state='active'`, `revoked_at` and
   `revoked_by` on the existing row. It does not touch `id`, `family_id`, `install_id`,
   `child_profile_id`, `policy_state` or `last_policy_revision`, inserts and deletes
   nothing, and writes no policy, revision or acknowledgement. Audit: `RECOVER_DEVICE`.
   On the phone, `DeviceStore.applyRecovery` re-writes only the session, key and name as a
   compare-and-swap against the stored record; the diary database, policy, usage, pause,
   bonus, acknowledgements and receipts are untouched.
9. **Verify:** the device page still shows the same device id, family and policy revision;
   the phone opens its existing diary. Recovery is complete.

If the phone no longer has its original install identifier (the app was uninstalled and
reinstalled, which clears it), this workflow intentionally stops. Use the separately
documented parent-approved transfer/reset process; do not adopt an ambiguous identifier or
delete the device row as a workaround.

### RB-07.2 What recovery is NOT

> **Recovery is continuity, not pairing, and not a reset.**
>
> - **Not first-time pairing.** No device row is created. The code is bound to one
>   `device_id`/`family_id` and cannot enrol a new phone or a phone of another family.
>   Pairing (`rpc_enroll_device_v1`) is a different RPC with a different code.
> - **Not destructive re-pairing.** The phone's local stores (diary, usage, policy,
>   acknowledgements, pause, bonus, receipts) survive, because `EnrollmentService.recover`
>   never runs the pairing wipe.
> - **It never clears app data and never deletes or replaces the device row.** The row is
>   updated in place; preservation is asserted by pgTAP `85_recovery_parent_auth.sql`,
>   which snapshots the row, its policy state/revision, every revision by digest and its
>   acknowledgements before recovery and compares them after.
> - **Transfer and reset are separate, explicitly confirmed actions.**
>   - **Start over** (Danger Zone) queues a `reset_device` command, after the phone's own
>     name is typed to confirm. In a split-custody household it also needs a second
>     parent's co-signature, prepared and signed on the custody page. The phone applies it
>     by wiping its local state and pairing and acknowledging the command; the server row
>     stays. This is the only action here that destroys a diary.
>   - **Remove this phone** (`rpc_revoke_device_v1`) sets the row to `revoked` and cancels
>     its queued commands. It keeps what is on the phone, but a `revoked` row cannot
>     receive a recovery code (see RB-07.3) and its page drops the recovery controls.
>   - **Moving the install to a different household** is a pairing-time custody change,
>     not a recovery: the old household authorises it or removes the phone first
>     (`rpc_enroll_device_v1`, `CONFLICT_STATE`).

### RB-07.3 Troubleshooting

**Where to look.** Everything below is in one place, the family's audit chain
(`public.audit_log`, verified by `verify_audit_chain(family)`), which the portal exposes on
**Proof & integrity** (`/f/<family>/audit`) with a downloadable bundle
(`/f/<family>/audit/verify-bundle`, checkable offline with
`node tools/verify-family-chain.mjs bundle.json`). The audit table is append-only; read it,
never edit it.

| Event | Written when |
|---|---|
| `CREATE_DEVICE_RECOVERY_CODE` | a parent issued (or, with `p_replace`, superseded and issued) a code |
| `REUSE_DEVICE_RECOVERY_CODE` | a parent re-displayed the same live code |
| `REVOKE_DEVICE_RECOVERY_CODE` | a parent revoked it, it was superseded, it expired and was retired, or a new code replaced it |
| `RECOVER_DEVICE` | a phone consumed a code successfully |
| `RECOVER_DEVICE_REJECTED` | a phone presented a code that could not be used; `detail.reason` names why |

Read the chain for one phone (any operator SQL shell on the project's database, e.g.
`docker exec -i supabase_db_phone-diary psql -U postgres` locally, or the dashboard's SQL
editor against hosted). The same queries run as one file with the three values set:
`docs/ops/recovery-ops.sql` (read-only; used for the output below):

```sh
docker exec -i supabase_db_phone-diary psql -U postgres \
  -v family=<family_id> -v device=<device_id> -v install_id=<install_id> \
  -f - < docs/ops/recovery-ops.sql
```

```sql
-- every recovery event for one phone, newest first
select created_at, action, actor_type,
       detail ->> 'recovery_id' as recovery_id,
       detail ->> 'reason'      as reason,
       detail ->> 'install_id'  as install_id
  from public.audit_log
 where target_id = '<device_id>'
   and action in ('CREATE_DEVICE_RECOVERY_CODE', 'REUSE_DEVICE_RECOVERY_CODE',
                  'REVOKE_DEVICE_RECOVERY_CODE', 'RECOVER_DEVICE',
                  'RECOVER_DEVICE_REJECTED')
 order by created_at desc;

-- the code rows themselves: live / consumed / revoked / expired
select id, created_at, expires_at, consumed_at, revoked_at, revoked_reason,
       superseded_by, reused_count
  from public.device_recovery_authorizations
 where device_id = '<device_id>'
 order by created_at desc;

-- then check the chain is intact: {"broken":0,...}
select public.verify_audit_chain('<family_id>');
```

| The phone says (or the audit `reason` is) | What it means | What to do |
|---|---|---|
| `EXPIRED` / "That recovery code has expired" | past `expires_at` (15 min by default) | issue a new code from the same page and read it out promptly |
| `REVOKED` / `SUPERSEDED` | a parent revoked it, or a newer code replaced it | show the newest code (the page shows it), or revoke-and-issue again |
| `CONSUMED` | already used once | issue a new code |
| `UNKNOWN_CODE` | never issued here, or the code was typed wrong | check the letters; issue a new code |
| `INSTALL_ID_MISMATCH` / `INSTALL_ID_MISSING` | the phone's install record is not the selected device's | confirm the parent picked the right phone; if the app was reinstalled, the install id is gone and recovery cannot continue (RB-07.1's last paragraph) |
| `CROSS_FAMILY_INSTALL_ID` | the presented install id belongs to a device in another family | nothing changed. Either the wrong phone/code pair is on the table, or this installation is enrolled elsewhere; check `select id, family_id, nickname, enrollment_state from public.devices where install_id = '<install_id>';` and use pairing-time transfer instead of recovery |
| `AMBIGUOUS_INSTALL_ID` | more than one device row carries that install id | inspect the rows (query above) before anything else; do not delete a row to break the tie |
| `KEY_CONFLICT` | the phone's key fingerprint already belongs to another phone in the family | check the household's phones; a Keystore reset that produced a duplicate key is a pairing/transfer question |
| `CALLER_ALREADY_BOUND` | the phone's session already owns a different device row | that install is enrolled as another device; remove it there first or use transfer |
| `DEVICE_MISSING` | the bound row no longer exists or moved family | check the device list; if the row was removed, re-pair |
| `UNAUTHENTICATED` / `VALIDATION_FAILED` (on the phone: "wasn't a recovery code", "couldn't be signed in") | no usable session, or a malformed request (empty code, a name outside 1-60 characters, a short key or install id) | retry from the phone; check the code is eight symbols of `ABCDEFGHJKLMNPQRSTUVWXYZ23456789` |
| issuing answers `CONFLICT_STATE` | the device is `revoked` or `wiped` | a revoked phone is re-paired deliberately, not recovered; pair it again or restore the row first |
| issuing answers `NOT_FOUND` | not a member of that family, or the device is not in it | check the parent's membership and the device id |
| issuing answers `FORBIDDEN` / redirect `?state=refused` | anonymous session, or role below parent, or a stale target id | sign in as a real parent and pick the phone from the list |
| redirect `?state=session` | the parent's session lapsed during the POST | sign in again and retry |
| redirect `?state=failed` | the RPC failed for a reason the portal does not classify | check the portal log line for that request, then the chain; retry once |
| the page's issue/replace buttons go dead | the countdown reached zero (scripts on) | the code is expired; issue again |
| `CONFLICT_STATE` from the consume path ("install record doesn't match") | the code is bound to another device row | issue the code from the page of the phone in hand (RB-07.1 step 1) |
| the recovery panel is the read-only sentence, not controls | the page is in read-only mode: signed in as a viewer, or the device is `revoked` | use a parent/owner session; a revoked phone is re-paired, not recovered |

**Superseding a code on parental request.** Ask the parent to do it, from the device page,
because it is their session that authorises it: **"Revoke it and issue a new code"**
supersedes (old code revoked with reason `superseded`, linked to its successor, new code
shown), and **"Revoke this code"** revokes without minting. An operator may run the same
two RPCs as the parent's own session; there is no service-role shortcut by design
(`rpc_create_device_recovery_code_v1` and `rpc_revoke_device_recovery_code_v1` are
granted to `authenticated` only, and refused to `anon`, `service_role` and a signed-in
anonymous device session):

```sql
-- supersede and reissue, as the parent (their session's token, not service_role)
select public.rpc_create_device_recovery_code_v1('<family_id>', '<device_id>', 15, true);
-- retire without issuing
select public.rpc_revoke_device_recovery_code_v1('<family_id>', '<device_id>', 'parent asked');
```

**Never** for a recovery problem: delete the device row, clear the app's data, run
**Start over**, or adopt another device's row. Every one of those destroys the continuity
the recovery exists to restore, and none of them is needed: the code is replaceable, the
row is not.

---

## Chaos drills (reproducible)

Run these against a staging host, never the live one, and expect a page:

```sh
# Simulated Supabase outage and a 60-hour-old backup: both must reach ntfy.
node tools/ops/alerts.mjs --simulate supabase_up=false --simulate backup_age_h=60
node tools/ops/alerts.mjs --simulate supabase_up=false --simulate backup_age_h=60  # 2nd check

# Device Owner loss, which must ignore quiet hours.
node tools/ops/alerts.mjs --simulate tamper_refs=abc123def456 --now 2026-12-09T05:00:00Z

# Nothing must be sent, and nothing must be written:
node tools/ops/alerts.mjs --dry-run
```

`portal/test/alert-drill.test.mjs` runs the first two as a test against a fake backend and a
real ntfy-shaped HTTP endpoint, so the drill and the suite cannot drift apart.
