# Security, privacy, and data integrity

> Part of the Phone Diary specification. Index: [README](../README.md) · §6, §12.8, §17, §18

## 6. Security, privacy, and safety requirements

1. Threat-model parent account takeover, malicious enrolled device, lost phone, replayed command, stale policy, backend insider, compromised push transport, and abusive parent access.
2. Use short-lived access tokens, refresh-token rotation, device-bound keys, signed policy envelopes, nonce/replay protection, and server-side authorization on every family/device boundary.
3. Encrypt local databases and sensitive exports; encrypt transport; use private object storage; avoid secrets in logs, notifications, analytics, crash reports, or URLs.
4. Default to no message body, no precise location, no sensor stream, and no media upload.
5. Request one informed, category-based consent during first launch or from Settings for: app usage, notification metadata, location, sensor snapshots, screenshot, audio, video, and cloud export. Do not force a fresh app-level prompt for every request while consent is valid.
6. During onboarding, after the user enables a category and reads its disclosure, launch the matching native Android request or special-access Settings page. Keep Android runtime permissions and system-mediated confirmations separate from app consent; request them only when the corresponding module is enabled and explain failures.
7. Display a permission dashboard showing exactly what is enabled, what is collected, retention, and where it is stored, with independent revocation controls and consent timestamps.
8. Retention defaults: short local raw-event window, longer aggregated summaries, explicit media expiry, configurable family deletion. Deletion must be verifiable and audited without retaining deleted content.
9. Parent access to sensitive data requires an explicit reason/action and appears in the audit log visible to the family owner.
10. Do not use third-party analytics or advertising SDKs in the initial product.
11. COPPA/CCPA child-privacy, local recording laws, Android platform rules, and family/employee monitoring rules require legal review before distribution. Product copy must not promise exhaustive monitoring.

### 12.8 Security and abuse-case expansion

#### Threat cases and controls

| Threat | Control | Verification |
|---|---|---|
| Stolen parent session | short-lived tokens, rotation, re-auth, device/session revoke | token replay/rotation tests |
| Malicious enrolled device | device-bound keys, family audience, quotas, revocation | forged device and cross-family tests |
| Replayed pause/bonus command | unique command id, nonce, monotonic revision, expiry | duplicate/reordered command tests |
| Stale policy | max-age, last-known-good, visible stale state | offline/clock/expiry tests |
| Backend tenant escape | server authorization + RLS + query tests | two-family isolation suite |
| Push interception | push contains wake-up only; signed fetch | inspect push payload and forged policy tests |
| Lost phone | revoke device, token invalidation, local lock option | revocation end-to-end |
| Abusive parent access | role scope, sensitive-access audit, optional child-visible notice | access-log tests |
| Export URL leak | short-lived signed URL, no sensitive query strings | URL expiry/referrer tests |
| Database theft | SQLCipher/Keystore, encrypted export keys | wrong-key and offline-disk tests |
| Event flooding | device quotas, batch limits, server rate limits | load/rate tests |
| Consent confusion | category disclosures, exact state dashboard, versioned consent | UI and state-machine tests |
| Media request abuse | expiry, consent check, visible request, Android confirmation | request cancellation/denial tests |
| Insider access | least privilege, break-glass approval, redacted logs | operator role tests |

The adversary-first view of the same product — six trust boundaries, six adversary
profiles, four tiers of STRIDE, the bypass taxonomy with its residual risk, and the
red-team suite that executes those attacks — is §25 in
[docs/15-threat-model.md](15-threat-model.md). Where the two disagree, §25 is the one with a
gate behind it.

#### Privacy classification

- **Class A — operational:** app version, policy revision, health heartbeat, permission state, battery percentage (one number, used to decide whether a silence alert would be a false alarm). Short/medium retention.
- **Class B — usage:** package name, durations, schedules, enforcement decisions. Medium retention, aggregated by default.
- **Class C — contextual:** location, sensors, network totals, notification metadata. Opt-in, short raw retention, field-level redaction.
- **Class D — content/media:** notification body, screenshots, audio, video, exports. Off by default, encrypted, shortest retention, explicit access audit.

The backend schema, API authorization, UI, retention worker, and export code must all use the same classification. A classification written only in documentation is not a control.

#### Consent lifecycle

Consent records are append-only history plus a current effective projection. A consent grant contains disclosure version, categories, purposes, retention, destination, and timestamp. Revocation immediately disables collection/upload for that category locally; queued records are either deleted or retained only when the user explicitly chooses local retention. Material changes—new purpose, new destination, broader fields, materially longer retention—require a new consent version. A normal remote action does not require a new app-level prompt when valid consent remains active, but the request still checks current category state and native platform state.

## 17. Immutable data plane

The goal is not "clients are discouraged from writing." It is: **no path exists by which a client, a stolen token, or a future careless function can alter history, identity, or audit records** — and any attempt fails loudly.

### 17.1 Who could tamper, and what stops each

| Actor | Capability | Control |
|---|---|---|
| Client with the `anon` key | none; `anon` has no table grants and no execute except enrollment | grant floor (§17.2) |
| Signed-in parent/device with a valid JWT | can call granted RPCs | RPC validation + scope re-derivation + column guards |
| Stolen JWT | same as above until expiry | short expiry, revocation, `current_device_id()` null after revoke |
| Compromised portal | holds a session, not a database credential | portal has no write grants; it calls RPCs |
| Compromised Edge Function | holds `service_role` | function bodies are minimal and reviewed; write surface is the function list |
| Careless future function | could `update devices set family_id = ...` | column guard rejects every non-whitelisted column |
| Migration author error | could add a table without its revoke | default privileges + CI enumeration test (§17.10) |
| Operator with SQL access | can do anything | break-glass only, audited; stated honestly in §17.11 |

### 17.2 Grant floor

```sql
-- 1. Nothing in public is writable by API roles
revoke all on all tables    in schema public from anon, authenticated;
revoke all on all sequences in schema public from anon, authenticated;
revoke all on all functions in schema public from anon, authenticated;

-- 2. Views are read-only, and read as the caller
revoke all on all tables in schema public from anon, authenticated;

-- 3. Future objects: revoke by default, then grant deliberately
alter default privileges for role app_owner in schema public
  revoke all on tables from anon, authenticated;
alter default privileges for role app_owner in schema public
  revoke all on sequences from anon, authenticated;
alter default privileges for role app_owner in schema public
  revoke all on functions from anon, authenticated;

-- 4. Rebuild the allowed surface explicitly
grant select on public.v_family_overview, public.v_device_health,
                public.v_usage_daily, public.v_policy_current,
                public.v_policy_history, public.v_audit_recent,
                public.v_consent_current, public.v_commands_pending
  to authenticated;

grant execute on function public.rpc_sync_v1(jsonb, text) to authenticated;
-- … one grant per RPC, never a blanket grant
grant execute on function public.rpc_enroll_device_v1(text, text, text, text, text) to anon;
```

`TRUNCATE`, `TRIGGER`, `REFERENCES`, and `MAINTAIN` (Postgres 17) are included in `all` and are therefore revoked too. A grant of `SELECT` alone cannot be escalated into a write through a view: a view is only auto-updatable when it is a simple projection **and** the caller holds the underlying `INSERT`/`UPDATE` privilege, which it no longer does.

#### Platform default privileges (verified on local and hosted)

Supabase's bootstrap installs **schema-scoped** default ACLs for role `postgres`. The `public` entry grants `anon` and `authenticated` the full `arwdDxtm` set:

```text
public|r|{postgres=arwdDxtm/postgres,anon=arwdDxtm/postgres,authenticated=arwdDxtm/postgres,service_role=arwdDxtm/postgres}
storage|r|{postgres=arwdDxtm/postgres,anon=arwdDxtm/postgres,authenticated=arwdDxtm/postgres,service_role=arwdDxtm/postgres}
```

So a table added to `public` without its own `REVOKE` is writable by API roles the moment it is created, and RLS policies alone will not save it. Controls:

1. **Every migration revokes** on the objects it creates — the per-object revoke is the primary control, not a formality.
2. **`20261122001514_default_privileges.sql`** revokes on the `public`-scoped default, so the next table starts closed. Verified behaviourally: a probe table created afterwards reports `NONE` for `anon`/`authenticated`.
3. **`config.toml` sets `auto_expose_new_tables = false`**, which makes the local stack match and documents the intent for the hosted project.

Two corrections found while testing, both worth keeping:

- The `storage` entry is Supabase's own, for the Storage API. It holds no application table and must not be touched.
- There is no *global* default ACL for `postgres`; a global `REVOKE` was written, tested as a no-op, and removed rather than left in the history pretending to do something.

Defaults for `supabase_admin` — objects created from the dashboard — cannot be altered from a migration, which is why the pgTAP gate in §17.10 enumerates grants instead of trusting the default.

### 17.3 RLS posture

RLS is enabled on every tenant table and **no permissive write policy exists anywhere**. Reads are served by `security_invoker` views; writes are served by `security definer` functions.

```sql
alter table public.devices enable row level security;

create policy devices_read on public.devices
  for select to authenticated
  using (public.is_family_member(family_id));

-- deliberately absent: any insert/update/delete/ALL policy
```

Consequences to state plainly:

- The table owner (`app_owner`) bypasses RLS by design. That is why definer functions work and why migrations must run as a role that is not `app_owner`.
- `anon` and `authenticated` never own a table, sequence, function, or view.
- Do **not** use `force row level security` here: it would also apply to the definer functions' owner and break every write.
- A read policy grants nothing that the grant floor has not already granted; both must be present for access.

### 17.4 Column guards: updates cannot change identity

Even a compromised or careless function can only change the columns it names. A per-table guard rejects every other column.

```sql
create or replace function public.guard_update()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_allowed text[] := string_to_array(coalesce(tg_argv[0], ''), ',');
  v_before jsonb := to_jsonb(OLD) - v_allowed;
  v_after  jsonb := to_jsonb(NEW) - v_allowed;
begin
  if v_before <> v_after then
    raise exception using
      errcode = 'PT403',
      message = 'IMMUTABLE_COLUMNS';
  end if;
  return NEW;
end;
$$;

create trigger devices_guard before update on public.devices
  for each row execute function public.guard_update(
    'nickname,policy_state,last_seen_at,last_policy_revision,app_version,os_version,model,enrollment_state,revoked_at,revoked_by'
  );

create trigger policies_guard before update on public.policies
  for each row execute function public.guard_update('current_revision,status,updated_at');

create trigger command_guard before update on public.commands
  for each row execute function public.guard_update('state,applied_at,rejection_code');

create trigger deletion_guard before update on public.deletion_jobs
  for each row execute function public.guard_update('state,counts,completed_at');

create trigger export_guard before update on public.exports
  for each row execute function public.guard_update('state,object_key,size_bytes,sha256,expires_at,completed_at,error_code');
```

Immutable by construction: `family_id`, `device_id`, `user_id`, `created_at`, `event_id`, `body`, `signature`, `body_sha256`, `kind`, `nonce`, `issued_by`, `payload`, and every hash column. A rename cannot move a device between families; a policy revision cannot be edited after signing.

### 17.5 Append-only tables

```sql
create or replace function public.deny_write()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  raise exception using
    errcode = 'PT403',
    message = 'APPEND_ONLY',
    detail  = tg_table_name || '.' || tg_op;
end;
$$;

-- never edited, never deleted
create trigger audit_append_only before update or delete on public.audit_log
  for each row execute function public.deny_write();

-- never edited; deletion is a separate, authorized operation (see below)
create trigger events_no_edit before update on public.device_events
  for each row execute function public.deny_write();

create trigger policy_rev_no_edit before update on public.policy_revisions
  for each row execute function public.deny_write();

create trigger consent_no_edit before update on public.permission_consents
  for each row execute function public.deny_write();

create trigger policy_ack_no_edit before update on public.policy_acknowledgements
  for each row execute function public.deny_write();
```

Correction path for a wrong event: insert a compensating event. Correction path for consent: insert a new row with `enabled = false`. Nothing is edited, so there is no silent rewrite.

#### Deletion is not editing

Append-only forbids rewriting a row. It does not forbid removing one, or the product could never honour a retention promise or a deletion request.

| Operation | Who may | Control |
|---|---|---|
| `INSERT` | `security definer` functions only | no client grant; validated per function |
| `UPDATE` | never on log tables | `deny_write()` trigger |
| `DELETE` | `app_owner` only, from retention and deletion jobs | clients hold no `DELETE` grant; each run records counts in `audit_log` |
| `TRUNCATE` | nobody in application roles | revoked in the grant floor |

So the log is immutable in content and bounded in time: a row is written once, read many times, and eventually deleted in whole by a job that reports how many it removed. Nothing is ever rewritten in place, which is what makes the hash chain verifiable.

Exceptions that must stay mutable, and why:

- `device_events.retention_expires_at` is not updated — retention deletes whole rows instead of rewriting them.
- `daily_summaries` and `usage_buckets` are derived state and may be recomputed; they carry `aggregation_version` so a recomputation is visibly a new version, not a quiet overwrite.
- `audit_log` is never deleted, including on family deletion; it records the deletion itself with counts only, no content.

### 17.6 Tamper evidence

Immutability triggers stop the application; hashes make a database-level rewrite detectable.

```sql
create table public.family_chain (
  family_id uuid primary key references public.families(id) on delete restrict,
  seq bigint not null default 0,
  head_hash text not null
);

create or replace function public.append_audit(
  p_family uuid, p_actor_type text, p_actor uuid, p_action text,
  p_target_type text, p_target uuid, p_detail jsonb default '{}'::jsonb
)
returns text
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare v_prev text; v_seq bigint; v_hash text; v_payload text;
begin
  select head_hash, seq into v_prev, v_seq
  from public.family_chain where family_id = p_family for update;

  if v_prev is null then
    v_prev := repeat('0', 64);
    v_seq := 0;
    insert into public.family_chain (family_id, seq, head_hash)
    values (p_family, 0, v_prev);
  end if;

  v_payload := v_prev || '|' || p_action || '|' || coalesce(p_actor::text, '')
            || '|' || coalesce(p_target::text, '') || '|' || p_detail::text
            || '|' || now()::text;
  v_hash := encode(extensions.digest(v_payload, 'sha256'), 'hex');

  insert into public.audit_log (
    id, family_id, actor_type, actor_id, action, target_type, target_id,
    detail, prev_hash, entry_hash
  ) values (
    gen_random_uuid(), p_family, p_actor_type, p_actor, p_action, p_target_type, p_target,
    p_detail, v_prev, v_hash
  );

  update public.family_chain set seq = v_seq + 1, head_hash = v_hash where family_id = p_family;
  return v_hash;
end;
$$;
```

Verification is a function, not a manual claim:

```sql
create or replace function public.verify_audit_chain(p_family uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare r record; v_prev text := repeat('0',64); v_expect text; v_bad int := 0; v_n int := 0;
begin
  for r in
    select * from public.audit_log where family_id = p_family order by created_at, id
  loop
    v_expect := encode(extensions.digest(
      v_prev || '|' || r.action || '|' || coalesce(r.actor_id::text,'')
      || '|' || coalesce(r.target_id::text,'') || '|' || r.detail::text
      || '|' || r.created_at::text, 'sha256'), 'hex');
    if r.prev_hash <> v_prev or r.entry_hash <> v_expect then
      v_bad := v_bad + 1;
    end if;
    v_prev := r.entry_hash;
    v_n := v_n + 1;
  end loop;
  return jsonb_build_object('entries', v_n, 'broken', v_bad);
end;
$$;
```

The same pattern applies per device stream: `device_events.prev_hash` and `entry_hash` chained over `event_id`, so a deleted or altered event breaks verification for that device.

```sql
create or replace function public.chain_events()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare v_prev text;
begin
  select entry_hash into v_prev
  from public.device_events
  where device_id = NEW.device_id
  order by recorded_at desc, event_id desc
  limit 1;

  v_prev := coalesce(v_prev, repeat('0', 64));
  NEW.prev_hash  := v_prev;
  NEW.entry_hash := encode(extensions.digest(
    v_prev || '|' || NEW.event_id::text || '|' || NEW.payload::text, 'sha256'), 'hex');
  return NEW;
end;
$$;

create trigger events_chain before insert on public.device_events
  for each row execute function public.chain_events();
```

The columns are `not null` without a default; a `BEFORE INSERT` trigger runs before constraint checking, so the chain function satisfies them. Per-device concurrency is safe because the client sends one envelope at a time (§16.6) and a batch is a single statement. `audit_log` is written only by `append_audit`; no granted path inserts into it directly.

Run `verify_audit_chain` in the nightly job and alert on `broken > 0`. A break means someone bypassed the application.

### 17.7 Function hardening

Every RPC obeys all of these; a review checklist item, not a convention.

1. `security definer`, owned by `app_owner`, `set search_path = public, pg_temp`.
2. No `execute format(...)` with any caller-supplied value. No dynamic SQL at all.
3. Arguments typed (`uuid`, `int`, `timestamptz`); never `text` parsed into SQL.
4. Scope re-derived from `auth.uid()`; `family_id`/`device_id` arguments are hints that are verified, never trusted.
5. `raise_app()` for failure; never `raise notice` for a control-flow decision.
6. No `SECURITY INVOKER` bypass by calling a view that writes; views are read-only.
7. No `COPY`, no `dblink`, no `lo_import`, no file access.
8. `revoke execute from public` on creation, then grant to one role.
9. Never returns another family's identifiers, even in an error message.
10. Reviewed together with its pgTAP test in the same pull request.

### 17.7a Background workers: the embedder (`pd_embed_worker`)

A timer on the host embeds diary text and writes the vector back. It is the one process that runs as a database role of its own, and the role is a sandbox rather than a narrow key:

- `pd_embed_worker` is `NOLOGIN NOINHERIT NOBYPASSRLS NOSUPERUSER` and is a member of nothing, so it cannot `SET ROLE` into a wider role. PostgREST assumes it from a JWT whose `role` claim names it (`authenticator` is a member).
- It owns no table and holds no table, view or sequence privilege. Its only grants are `CONNECT` on the database, `USAGE` on `public`, and `EXECUTE` on `job_unembedded_events_v1` / `job_set_event_embedding_v1`.
- Those two functions are `security definer`, so they answer for the whole queue as their owner. That is the documented surface: the worker can list unembedded text and write one vector, and it reads no table directly (a direct `SELECT` is `42501`).
- "Even on tables it owns": an owner is exempt from its own policies unless the table is forced, which is why the role may own nothing at all (`pg_shdepend` has no owned object) and lacks `CREATE` on `public`. `supabase/tests/84_embed_role_sandbox.sql` shows both halves on a fixture table it is given ownership of for one transaction: without `FORCE` the owner sees through its own policy, with `FORCE` it does not.
- The migration re-states the attributes and fails if `BYPASSRLS` is ever true again (`20261221100000_s0_5a1_embed_role_sandbox.sql`). On a database where the migration role is not a superuser (Supabase's `postgres` is not), Postgres refuses the `ALTER ROLE` and the migration checks the state instead of assuming it.

The host side holds the same rule about the credential: `/etc/phone-diary/embed.cred` is a `systemd-creds`-sealed file delivered as the `embed-token` credential in `$CREDENTIALS_DIRECTORY`, and `/etc/phone-diary/embed.env` carries only non-secret configuration. The token's `role` claim is checked by `tools/ops/embed-credential.mjs` before it is sent, and a token naming any role but `pd_embed_worker` is refused by name.

### 17.8 Storage immutability

- No `INSERT`/`UPDATE`/`DELETE` policy on `storage.objects` for `anon` or `authenticated`.
- Uploads happen only through a URL issued by an RPC, scoped to one object key, one content type, one size, and a 15-minute expiry.
- Object keys are content-addressed (`<family>/<sha256>`), so a different payload cannot overwrite an existing artifact — it produces a different key.
- A completed artifact records `sha256` and `size_bytes`; the server computes or verifies the hash, never trusts the client's claim alone.
- Deletion is a server job driven by a `deletion_jobs` row, not a client call.
- `assets` (portal CSS/JS) is the only public bucket and is write-restricted to the deploy pipeline.

### 17.9 Operator access

- No human uses `postgres` or `service_role` interactively against production.
- Break-glass: a named role, time-boxed credential, reason recorded in `audit_log`, and a second approver for anything touching content tables.
- Every break-glass session produces an audit entry before it starts, not after.
- Reads through the dashboard are treated as audited administration, not as product usage.

### 17.10 Verification suite

| Test | Assertion |
|---|---|
| enumerate grants | no `INSERT`/`UPDATE`/`DELETE`/`TRUNCATE`/`REFERENCES`/`TRIGGER` on any `public` table for `anon` or `authenticated` |
| direct write attempt per table | `42501 insufficient_privilege` for every tenant table |
| direct write through a view | fails; views are read-only for API roles |
| `anon` execute surface | only `rpc_enroll_device_v1` |
| immutable column update | `PT403 IMMUTABLE_COLUMNS` when a function changes `family_id` |
| append-only table update | `PT403 APPEND_ONLY` on `audit_log`, `device_events`, `policy_revisions` |
| delete attempt | `42501` for clients; deletion only via `deletion_jobs` |
| audit chain | `verify_audit_chain` returns `broken = 0` after a normal flow |
| tamper simulation | manual `update audit_log set action = 'x'` as owner is blocked by the trigger; if triggers are dropped, `verify_audit_chain` reports the break |
| HTTP probe | `PATCH /rest/v1/devices?id=eq.<id>` with a valid user JWT returns 401/403 |
| storage probe | `POST /storage/v1/object/media/...` with a user JWT returns 403 |
| migration guard | CI fails if a new table lacks its revoke |

### 17.11 What this does not prevent

Stated explicitly so nobody mistakes this for a stronger guarantee than it is:

- **The database owner can change anything.** A superuser can disable triggers, drop the chain, and rewrite rows. Detection then depends on off-site backups and on the chain verification recorded in an external system.
- **Supabase platform staff** have infrastructure-level access; this design does not defend against the platform operator.
- **Key compromise** — a leaked `service_role` key bypasses RLS by design. Rotation, scoping to functions, and never shipping it to a client are the controls, not immutability.
- **Backup tampering** is out of scope; backups are encrypted at rest and their checksums recorded at creation.
- **Legal compulsion** against the operator is a policy question, not a technical control.

The honest claim is: *the application cannot rewrite its own history, and a rewrite that bypasses the application is detectable.* That is a narrower and more defensible guarantee than "the data can never be changed."

### 17.12 Signature domains and the v1/v2 envelope

One server key signs three kinds of message: a published policy, a device
enrollment removal, and (through the same key material in the co-signing flow)
an operation approval. Signing the message alone does not say what the message
*is*. A policy body is attacker-influenced JSON, so a signature over a policy
whose canonical form happens to equal an unenrollment's could be replayed as
the other.

Every v2 signature therefore begins with a domain tag — ASCII, NUL-terminated,
and not a prefix of any other tag: `PD_POLICY_V1\0`, `PD_UNENROLL_V1\0`,
`PD_CMD_V1|<kind>\0`, `PD_COSIGN_V1|<op>|<sha256>`. The tag is part of the
signed bytes, so a signature made under one tag does not verify under another;
the cross-context replay cases in
`supabase/functions/sign-policy/envelope_test.mjs` pin that.

The envelope behind the tag is RFC 8785 canonical JSON, so Postgres, Deno, Node
and Kotlin produce one byte string from one object; key insertion order is not
part of any runtime's contract. It binds `device_id`, `family_id`,
`policy_version`, `body_sha256`, `signing_key_id` and `issued_at`, which closes
the gap where a revision number travelled in unsigned outer JSON.

Version choice is a rollout property, not a preference. Wave S0-2B retired v1:
`sign-policy` emits v2 only, and the phone refuses a v1 policy fetched over HTTPS
by name (`envelope_v1_retired`) — the one exception is a sneakernet bundle written
before the cutover, which is still verifiable against the same pinned key, body
hash and revision order, and is refused there too once the family has latched
split custody. So the old version is not a fallback anyone can drift
back to. That only became safe once every active phone advertised `envelope_v2`
— a phone that verifies only v1 would refuse v2 bytes and stop applying limits,
a silent outage for a child — so the cutover is gated by data rather than by
intent: `fleet_envelope_v2_readiness()` answers whether the fleet is ready and
`rpc_record_envelope_v2_cutover_v1()` refuses to record the cutover until it is,
writing an append-only `fleet_cutover_events` row with the counts and the moment.
A phone enrolled afterwards without the capability is a regression the same gate
refuses to re-confirm.

## 18. Device-side data integrity

Server immutability is worthless if the phone can be edited into reporting whatever it likes. This section covers the other half: the device is treated as an **untrusted claimant**, and every local control is designed so tampering either fails or becomes visible.

### 18.1 Threat model on the device

| Actor | Capability | Realistic control |
|---|---|---|
| Curious child, non-rooted | change system time, force-stop, disable permissions, revoke admin | server-side time, permission reconciliation, fail-closed enforcement |
| Child with developer options + ADB | `pm clear`, backup/restore, uninstall | `allowBackup=false`, no debuggable release, re-enrollment required |
| Rooted device | read/modify app-private files, hook the process | SQLCipher + MAC + hash chain detect it; Play Integrity flags it; server high-water marks reject rollback |
| Modified APK / repackaged build | bypass local checks | server verifies device signature and attestation; modified build cannot sign |
| Malware with root | inject events, suppress blocking | attestation signal, server anomaly detection, parent alert |
| Cloned device (backup restored to new hardware) | reuse a device identity | identity bound to a hardware Keystore key; clone lacks the key |

Stated plainly: a fully rooted device with process instrumentation can defeat local checks. The design goal is that it cannot do so **silently** and cannot make the server accept a forged history.

### 18.2 Principle: local state is a claim

- Enforcement input the server signs: **policy** (§13.7). The device verifies, never invents.
- Everything the device reports — usage totals, events, acks — is a **claim** subject to server validation and plausibility checks (§18.9).
- Local counters may be edited; therefore the **authoritative high-water marks live on the server** and are immutable.
- No local value is ever trusted because it is stored in app-private storage.

### 18.3 Local storage integrity

| Control | Effect |
|---|---|
| SQLCipher with a Keystore-wrapped 256-bit key | database is unreadable and unwritable without the key |
| SQLCipher page HMAC (default) | a flipped byte makes the DB fail to open rather than return altered rows |
| Per-row MAC over critical columns | detects row-level substitution even if pages are re-assembled |
| Local hash chain over the event queue | mirrors the server chain; a deleted or edited queued event breaks it |
| Integrity check at startup | verify chain head + row MACs before enforcement begins |

```text
app start
  -> open SQLCipher with Keystore key
  -> verify event-queue chain and row MACs
  -> verify stored policy signature and revision
  -> if any check fails: enter DEGRADED (§18.7), never "allow all"
```

Critical columns carrying a row MAC: usage intervals (`package`, `start`, `end`), policy cache (`revision`, `body_hash`), pending commands (`id`, `state`), local consent projection (`category`, `enabled`).

**What is built today.** The store exists and is encrypted: `databases/diary.db` holds the
upload queue, the signed policy and the child's receipt, and is opened with SQLCipher under
a 32-byte key wrapped by a non-exportable Keystore key (StrongBox, TEE fallback) in
`noBackupFilesDir/pd_db_key.bin`. A key that cannot be unwrapped, or a database that will
not open with it, is a hard stop — the app reports `StorageState.CORRUPTED_OR_WIPED` and
never creates a replacement key beside the old ciphertext. The page HMAC is SQLCipher's
default. **Not built yet:** the per-row MACs and the local event-queue hash chain in the
table above, and the startup chain verification they feed, so the "DB edited with
`sqlite3`" row of §18.11 currently fails closed at the page level rather than at the row
level. The JSON stores this replaces (`events.json`, `policy.json`, `captures.json`) are
imported once and overwritten before deletion; see `android/README.md`.

### 18.4 Hardware-backed anchors

> **Partly superseded by §19.3.** The product ships on F-Droid and sideloaded APKs, so Play Integrity is unavailable. **Key Attestation is the primary mechanism.** References to Play Integrity below apply only to optional Play-enabled builds.

- Device identity is an **Android Keystore EC key** generated at enrollment, non-exportable, hardware-backed where available (StrongBox preferred, TEE fallback, software only if neither exists — and then flagged).
- Enrollment sends a **key attestation** certificate chain; the server verifies the chain and records the security level in `device_attestations`.
- Every sync envelope is signed with that key; the server verifies before parsing the body. A repackaged APK cannot sign as the enrolled device.
- The key is invalidated by lock-screen changes where the platform allows it (`setUserAuthenticationRequired` is not used here, because a background sync cannot prompt — instead the key is bound to the app's UID and hardware, and its loss forces re-enrollment).

```sql
create table public.device_attestations (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid not null references devices(id) on delete cascade,
  kind text not null check (kind in ('key_attestation','play_integrity','boot_state')),
  security_level text check (security_level in ('strongbox','tee','software','unknown')),
  verdict jsonb not null default '{}'::jsonb,   -- redacted: no raw token, no PII
  app_version text,
  observed_at timestamptz not null default now()
);
create index on device_attestations (device_id, observed_at desc);
```

Attestation verdicts are recorded, not trusted blindly. A `software` security level is a signal that the device cannot meaningfully attest (and, since R12-CR-02, a refusal); the parent sees that on the device card.

**As built (R3-07).** New enrollment creates `K_device` as a non-exportable ECDSA P-256 key inside the Android Keystore, attempting StrongBox before falling back to the TEE. The server registers its SPKI, fingerprint and attestation binding. Sync envelopes carry a proof signature over the batch digest; the offline verifiers validate ECDSA P-256 and retain Ed25519 verification for existing devices during the dual-accept refresh window. BouncyCastle remains only in `:core-security` for policy and legacy-key verification.
**As built.** `POST /attest/challenge` on the portal mints 32 random bytes and returns them
with an HMAC token that expires in ten minutes; the phone creates an EC P-256 key inside
its Keystore with that challenge (StrongBox first, TEE fallback) and posts the resulting
chain to `POST /attest`. The portal checks every signature up to a pinned Google anchor,
decodes the `KeyDescription`, and answers with a short-lived `pda1` token naming the
security level, boot state, package and the attested key.

The verdict is fail-closed on everything it claims (R12-CR-01..03):

* the `AuthorizationList` tags are the ones the AOSP schema names (`[704]` rootOfTrust,
  `[705]` osVersion, `[706]` osPatchLevel, `[709]` attestationApplicationId, `[10]`
  ecCurve), and an extension that cannot be decoded is refused rather than accepted with
  an "unknown" level — a wrong tag map used to make every real Pixel chain throw;
* the chain must be five-deep at most (a real chain is leaf + per-device attestation key +
  two Google batch CAs + root), every non-leaf certificate must carry
  `BasicConstraints.cA` and `KeyUsage.keyCertSign`, and every serial is checked against
  Google's published revocation list at `https://android.googleapis.com/attestation/status`
  — with no list, or a stale one, the answer is a refusal, because "not revoked" is not
  something an unreachable list can say. Certificates under the factory (pre-2021) root are
  exempt from expiry, per Google's guidance for those keys;
* `teeEnforced.rootOfTrust` is required with `deviceLocked: true` and
  `verifiedBootState: VERIFIED`; a `rootOfTrust` in the `softwareEnforced` list is refused
  outright, and so is a `software` or unknown security level;
* `package_name` must equal `com.jeffers.phonediary` (a missing one is a refusal) and
  `attestationApplicationId.signatureDigests` must contain the pinned release signer.
  `PORTAL_ATTESTATION_SIGNER_SHA256` is that pin — the same certificate digest the
  zero-touch QR carries — and with it unset the endpoints answer `503` rather than
  accept an APK nobody pinned.

Two identifiers make the verdict single-use. The challenge token carries a random `j`, and
`POST /attest` spends it through `rpc_attestation_challenge_burn_v1` (anon-executable,
identifier clamped to 16..64 url-safe characters and to a fifteen-minute life) before it
looks at the chain, so a captured challenge cannot be replayed and a caller cannot grind
candidate chains against one minted value. The `pda1` token carries `jti` and `kfp` (the
attested key's SPKI digest); `rpc_enroll_device_v1` spends the `jti` through
`pd_attestation_claim()` as the last guard before it writes, so a second enrollment with
the same verdict is refused `PT409` and a refusal that writes nothing does not burn it.
`consumed_attestation_jtis` is that ledger: no API role may read it, and rows are pruned an
hour after the token they guard expires.

`key_fp` names the *attested* key, not the phone's software identity key: Android cannot
hold Ed25519 in the Keystore, so attestation uses a separate EC key by construction, and
the verdict says "this hardware attested a chain for this key" — it does not claim the
enrolled identity key is hardware-backed. An endorsement signature over the identity key is
R6-04 custody work.

`rpc_enroll_device_v1` verifies the token with `extensions.hmac` against the
`attestation_secret` row in `public.host_secrets` (a session `set app.*` cannot substitute
one), records `devices.attestation_level`, and writes a `device_attestations` row holding
the level, whether the claim was verified, and the attested key's fingerprint — never the
chain, the challenge or a hardware serial. Setting `app.attestation_required` to `on` makes
a verdict mandatory; it is off by default because a phone that cannot attest (an emulator, a
vendor without keymaster attestation, a Waydroid test device) must still be able to pair,
and §19.3 asks for that opt-in by name. The verification code is `portal/src/lib/attest.js`
(revocation list in `attest-crl.js`, single-use store in `attest-store.js`);
`tools/attest/verify.mjs` imports the same module, so an operator checking a chain by hand
runs exactly what the server runs, and `tools/attest/vectors/` holds two real Pixel chains
(an unlocked TEE device and a locked StrongBox one) with AOSP's own decode of each, so the
parser is tested against hardware rather than against its own builder.

### 18.5 Request signing and replay defense

Every `rpc_sync_v1` call carries:

```json
{
  "device_signature": "base64(ECDSA over canonical envelope)",
  "key_id": "device-key-fingerprint",
  "seq": 1042,
  "integrity_token": "optional Play Integrity token"
}
```

The function verifies, before any write:

1. `key_id` matches the enrolled device's fingerprint;
2. the signature covers the canonical envelope (§14.8 canonicalization rules, applied to the envelope);
3. `seq` is strictly greater than `devices.last_sync_seq` — a lower value is a replay or a rollback, rejected with `PT409`;
4. the envelope's `cycle_id` has not been seen (idempotency table);
5. if `integrity_token` is present, it is forwarded to the `verify-integrity` Edge Function and its verdict recorded — **never** used as the sole gate.

High-water marks the server keeps and never decreases: `last_sync_seq`, `last_policy_revision`, `last_ack_revision`, `max_event_observed_at`, `max_usage_date`. These are the anti-rollback anchor, because device storage can always be restored to an older copy.

### 18.6 Time integrity

Wall-clock changes are the cheapest attack on a screen-time budget.

- Budget consumption uses **monotonic elapsed time** within a boot (`SystemClock.elapsedRealtime()`), not wall clock.
- Each boot increments a boot counter persisted in Keystore-wrapped storage and reported on sync; a decrease fails plausibility.
- Daily boundaries use **server time** where available; offline, the device uses its best estimate and marks affected buckets `estimated`.
- A jump between wall clock and monotonic time beyond a threshold emits a `TIME_ANOMALY` event and flags the day's usage as untrusted.
- The server rejects `observed_at` more than five minutes in the future and more than thirty days in the past (§14.7).

### 18.7 Fail-closed behaviour

| Failure | Behaviour |
|---|---|
| Local DB fails MAC/chain verification | wipe derived state, re-sync policy, remain **degraded**: existing rules still apply, new time is not granted |
| No valid signed policy available | apply the last known-good policy; if none, restrict to allowlist (phone, emergency, settings, launcher) |
| Policy expired beyond max age | same as above; show "policy needs sync" |
| Device key missing/invalidated | stop sync, require re-enrollment, keep enforcing last policy |
| Attestation failed | continue enforcing, flag device, notify parent |
| Clock anomaly detected | mark day untrusted, keep enforcing on monotonic time |

There is no branch in which an integrity failure results in *less* restriction. That property is the point.

### 18.8 Backup, ADB, and clone defense

```xml
<application
    android:allowBackup="false"
    android:fullBackupContent="false"
    android:dataExtractionRules="@xml/data_extraction_rules"
    android:debuggable="false"
    android:usesCleartextTraffic="false">
```

- `dataExtractionRules` excludes the database, Keystore-wrapped blobs, and preferences from cloud and device-transfer backup.
- Release builds are not debuggable; `run-as` reads nothing of value.
- A restored backup on different hardware lacks the Keystore key → enrollment fails → re-enrollment required, and the old device row is revoked.
- `adb shell pm clear` wipes local state; the server sees the device stop syncing, marks it stale, and the device must re-enroll to resume.
- Uninstall/reinstall creates a new anonymous identity; the old device row is revoked when the parent re-enrolls.

### 18.9 Server-side plausibility checks

Cheap checks that catch fabricated data without accusing honest devices:

| Check | Flag |
|---|---|
| usage seconds exceed wall-clock window | impossible usage |
| events per day far above the device's baseline | burst anomaly |
| sync gap followed by back-dated events | backfill pattern |
| `seq` or revision lower than high-water mark | rollback attempt |
| usage for a package not in the installed set the device reported | inconsistency |
| daily total exceeds 24 h | impossible |
| repeated attestation failures | untrusted device |

Flags do not silently change enforcement. They raise an `alerts` row, appear on the device card, and are auditable.

### 18.10 What device-side control cannot achieve

- A rooted device with Frida/Xposed can patch the running process; local blocking becomes advisory on that device.
- A determined attacker can suppress events; the server then sees gaps, not truth.
- Play Integrity has quotas and can be bypassed on some emulators and older devices; it is a signal, not a guarantee.
- Keystore-backed keys resist extraction but not a compromised OS that signs on the attacker's behalf.
- Therefore: **enforcement that matters must be re-validated server-side**, and the parent must be able to see when a device is reporting implausibly or is unattested.

### 18.11 Verification matrix

| Check | Method |
|---|---|
| DB edited with `sqlite3` offline | SQLCipher fails to open; app enters degraded mode |
| One byte flipped in DB file | page HMAC failure, not silent data change |
| Row copied between devices | row MAC mismatch |
| Event deleted from queue | local chain verification fails |
| Envelope replayed | `PT409` on `seq` |
| Envelope signed with wrong key | rejected before parsing |
| Clock moved forward 3 h | budget unaffected; `TIME_ANOMALY` recorded |
| Device rebooted repeatedly | boot counter increments; rollback detected |
| Backup restored to second phone | enrollment fails; re-enrollment required |
| Modified APK installed over the app | signature mismatch prevents install; new package cannot sign envelopes |
| Attestation failure | device flagged, enforcement unchanged |
| DB deleted entirely | degraded mode with last policy, not unrestricted |

### 18.12 Offline break-glass, and the window defences around it

A screen-time rule that only works while the server is reachable fails exactly when a
parent needs it: the phone is in aeroplane mode, the child is stuck, and the portal is a
page that cannot be opened. **Break-glass** is the exception path, and it is built so the
phone alone decides whether a code is good.

- **One seed per phone, never in the clear.** The phone generates a 32-byte master seed on
  its own (`BreakGlass.newSeed`), keeps it wrapped by a non-exportable Keystore key
  (`DeviceKeyVault`, StrongBox or TEE), and hands the server a copy sealed with a key that
  exists only on the host: the `breakglass_kek` row in `public.host_secrets` (`device_breakglass_keys`). With no KEK
  configured, registration and derivation both refuse with `PT500` —
  unconfigured means unavailable, never unencrypted.
- **The seed is written once per enrollment, and the row remembers which key sealed it.**
  `device_breakglass_keys.key_fingerprint` is the device key in force when the seed was
  registered, and a `BEFORE UPDATE OR DELETE` trigger plus a `BEFORE TRUNCATE` trigger —
  both `ENABLE ALWAYS`, so a restore cannot rewrite one either — refuse any change unless
  `rpc_register_breakglass_seed_v1` set the transaction-local marker. Deleting the row and
  inserting a fresh one was the cheapest rewrite of all, so the row is never deleted: a
  seed is retired through `revoked_at`/`revoked_reason` (the audited
  `rpc_revoke_breakglass_seed_v1`), which keeps the ciphertext and fingerprint for the
  audit trail, is single-use and cannot be undone, and makes the derivation refuse. The
  only delete that passes is a household purge. Re-registering **under the same key** is a
  rotation and needs both parents' keys once the household has two; a **different key** is
  a re-enrolment, which is the only way a Keystore-wrapped seed can legitimately vanish,
  and may write once.
  Before this, a phone could silently replace the seed whenever it liked and every code a
  parent had written on paper stopped working — the exact opposite of what an out-of-band
  recovery code is for.
- **One subkey per action.** `HKDF-SHA256(master, salt = device_id, info = "pd:bg:v1:" +
  scope)` yields independent keys for `bonus_30m`, `dns_pause_15m`, `exit_focus` and
  owner-only `unenroll`. The eight digits are RFC 6238 TOTP over that subkey, thirty-second
  steps. Because the scope is in the HKDF info string, a code minted for a pause cannot
  spend as anything else: the keys differ, so the digits differ.
- **The phone verifies offline.** The current step and its two neighbours are accepted
  (§18.6's trusted clock supplies the time), comparison is `MessageDigest.isEqual`, a step
  already spent for that scope is refused as *replayed* rather than as a typo, and failures
  arm an `elapsedRealtime` lockout after 3, 5 and 8 attempts. Rebooting clears the lockout;
  the block screen it belongs to does not clear.
- **Only an owner can ask for `unenroll`,** and the phone never accepts that scope at all:
  removing management stays the portal's typed confirmation. The code is only minted for a
  phone that is still enrolled (`PT409 CONFLICT_STATE` otherwise — a code that opens nothing
  should not be given a ceremony of its own), and once the household holds two custody keys
  the scope that removes management entirely also needs the second one
  (`PT403 SECOND_PARENT_REQUIRED`). A single-parent household is not locked out of its own
  recovery path: the predicate is the family's, not a count of parents.
- **Every derivation is audited before the code is returned** (`BREAKGLASS_CODE` in the
  family chain), and the same rows bound the next request: twenty codes in five minutes is
  a rate limit, per person.

The matching window defences are `filterTouchesWhenObscured` on the decor view of the
block screen, both provisioning screens and the main activity, and
`Window.setHideOverlayWindows(true)` on those windows — declared as `HIDE_OVERLAY_WINDOWS`,
which `tools/verify-dpc-manifest.sh` (DPC-08) refuses a release without, because the call
is a silent no-op if the permission is missing. `FLAG_SECURE` is applied only where a
credential is on screen: the block screen (a code being typed), and provisioning.

What this does not do: it does not stop someone holding an unlocked phone *and* the parent's
code from using it, and it cannot make a stolen seed useless — the seed's boundary is the
app sandbox, the same one the device key already relies on. An operator who can run SQL as
the owner can read the KEK; §17.11 already says so.

### 18.13 Zero-touch provisioning: one scan, one phone, fifteen minutes

A Device Owner phone is set up from a factory reset — no account, no app, and a keyboard
on a welcome screen. Typing an eight-character pairing code there is the step that makes
managed provisioning unattractive, so the Enterprise QR now carries the pairing secret
itself (`android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE`), and the phone pairs itself
after it has been provisioned.

- **What is in the square.** Five flat keys — `portal_url`, `supabase_url`, `token`,
  `nickname`, `profile` — composed by `portal/src/lib/provision-qr.js` and parsed by
  `android/feature-admin/ZeroTouchBundle.kt` against one shared fixture,
  `contracts/zerotouch-bundle.json`. Flat because the parser has one job per key and
  nothing on the phone can say "the nested object is wrong".
- **The token is 256 bits, not a code.** `rpc_create_provisioning_token_v1` draws 32 bytes
  from `gen_random_bytes` and stores only their SHA-256, so a dump of
  `provisioning_tokens` is not a set of working tokens and a photograph of the screen is a
  credential only until it is spent. Guessing is not in the threat model; the fifteen-minute
  life and single use are what bound the square.
- **Single use is a row lock, not a check-then-write.** `rpc_redeem_provisioning_token_v1`
  selects the row `for update`, refuses if it is expired, revoked, or already redeemed, and
  marks it in the same transaction. Every refusal is `PT404`: an expired square and an
  invented string are indistinguishable, so a caller cannot learn that a token exists.
- **Redeeming buys a pairing code, not an enrollment.** The same eight-character,
  single-use `enrollment_sessions` row a typed code produces, so `rpc_enroll_device_v1`
  gains no privileged path. The device that redeems is the account that enrolls, which is
  what lets `rpc_attribute_provisioning_v1` name the device the token bought.
- **The phone stages before it acts.** `PolicyComplianceActivity` (API 31+) and
  `PhoneDiaryAdmin.onProfileProvisioningComplete` both hand the extras to one idempotent
  `ZeroTouchEnrollmentHandler`, which validates, wraps the bundle with `DeviceKeyVault`
  (StrongBox/TEE) in `ZeroTouchStore` — with `commit()`, because a queued write that dies
  with the wizard's process is a phone that reports "staged" and pairs into nothing — and
  queues `ZeroTouchPairWorker` with `ExistingWorkPolicy.KEEP`, so a wizard that delivers the
  bundle twice cannot redeem it twice. A phone that is already paired ignores the bundle
  entirely.
- **A refusal names the field, never the value.** The handler records
  `PROVISION_QR_REJECTED/<reason>/<field>`; the token is not a log line, an exception
  message, or a query parameter anywhere on either side.
- **Retries are bounded by the token's own life.** `ZeroTouchPairing.decide` retries only
  transport, rate-limit and unknown failures, at most six times; a spent, expired, revoked
  or malformed token abandons immediately and clears the staged copy.
- **The square is this build's square or it is refused.** The backend URL is compared with
  the address the APK itself was compiled with (`DiaryEnvironment`, fed from `BuildConfig`),
  folding case and a trailing slash; *well-formed HTTPS to somebody else's server* is a
  refusal, not a shortcut, because the enrolment that follows sends this app's backend key
  and the device's identity there. The portal URL is pinned the same way when the build
  compiled one in (`-PpdPortalUrl`) and keeps the older shape rule when it did not — a build
  with no portal address cannot honestly compare against one, and that field is not used for
  a network call. The check runs when the square is scanned, again when the staged bundle is
  read back, and once more in `ZeroTouchPairWorker` before the token is spent: an app update
  between staging and spending can leave a token aimed at a backend the installed build does
  not trust. A build compiled with no backend refuses every square.
  On a handset, reach the local stack with `adb reverse tcp:54321 tcp:54321` and build with
  that loopback URL, rather than expecting a LAN address to be honoured.
- **Withdrawal is immediate.** `rpc_revoke_provisioning_token_v1` stamps `revoked_at`; a
  phone that scans the withdrawn square finds nothing, and the portal's page says so.

What this does not do: it does not make the square secret from someone looking at the
screen, and it does not stop an operator with SQL access from issuing a token by hand —
the same operator can already read every event. What it removes is the requirement that a
parent type a credential on a phone that has just been wiped.

### 18.14 The Round-12 Android P0 patch set

Five holes found by the Round-12 audit, each of them a control that existed on paper and
did not run on the phone.

- **Force Stop and Clear Storage were only taken away on Android 14.** Every call site of
  `DevicePolicyManager.setUserControlDisabledPackages()` in `:feature-admin` carried an
  `UPSIDE_DOWN_CAKE` (API 34) guard for a method that has been public since API 30, so on
  Android 13 — this build's `minSdk` floor, 33 since KB-S0-5A1 — the call never ran. Clearing storage is a
  full local reset of the paired identity, the policy cache and the usage ledger. One
  wrapper, `UserControlSupport.available()`, now answers the question for all six sites, and
  a test scans the module so the constant cannot come back.
- **A split screen was outside the guard in three ways.** A pane was watched only when
  `usage` was collected as well as a rule existing, so a paused or bedtime-bound phone
  without usage collection ran a second app with no limit (`PaneScope.watch` separates "must
  be watched" from "may be recorded"). The service subscribed to `TYPE_WINDOW_STATE_CHANGED`
  only, and a pane added from the recent-apps button changes the window *list*; the config
  now declares `typeWindowsChanged` too, and content changes sweep the panes on a bounded
  beat. And the block screen suppressed enforcement for every package while it was up, so
  the other half of the split ran free — `BlockState` now names the app it stands in for.
- **A provisioning square could point a phone at any HTTPS host.** `acceptableUrl()` checked
  the shape of the URL, so a redrawn square reached `https://attacker.example` and the
  enrolment that followed sent this app's backend key and the device's identity there. See
  §18.13: the square is now compared with the address the APK was compiled with, at three
  points. The staged token is written with `commit()`.
- **A restore could write outside the sandbox.** A backup payload names preference files and
  `noBackupFilesDir` paths as text, and `apply()` used them directly — so `../../databases/
  diary.db`, a symlinked leaf, or a `device.json` that carried someone else's identity was a
  write the restore would perform. `BackupConfinement` refuses traversal, absolute paths,
  symlinks (checked on the parent as well as the leaf) and the export's own exclusions; a
  preference file is writable only if this install already has it, and refused entries are
  counted and shown to the person restoring.
- **A policy was verified with the key the delivery carried.** The pin was established at run
  time and compared by key *id*, so a server that kept the id and swapped the key material was
  believed — over HTTPS and the sneakernet bundle alike, because both share
  `PolicyAcceptance`. The pin is now compiled in (`BuildConfig.PINNED_SIGNING_KEYS`, parsed by
  `PinnedSigningKeys`); when a build carries one it is exclusive, a key id it does not carry is
  refused as `key_not_pinned`, and the delivery's own PEM is believed only for the first policy
  on a build with no pin. A release without a pin warns at build time in Gradle and in
  `tools/build-release.sh`, and `tools/pinned-signing-keys.sh` produces the value.

**Verification:** `./tools/check-android.sh` (ktlint, detekt, lint, unit tests across all six
modules, the DPC manifest gate) plus `./gradlew :app:testDebugUnitTest`. The new suites are
`UserControlSupportTest`, `SidePanesTest`, `ZeroTouchBundleTest` (the shared contract gained a
`pinned_rejected` section and a `compiled` environment per case), `GraduationDisclosureTest`,
`BackupServiceTest`, `PolicyAcceptanceTest`, and `tools/test-pinned-signing-keys.sh`.

### 18.15 Signed commands, a tagged envelope, and a queue that admits what it lost

Eight holes from the earlier rounds, found by the same method as §18.14: read what the phone
actually verifies, not what the design says it verifies.

- **A command was not signed.** `commands` rows were applied as written, so the ability to
  write a row was the ability to spend the child's day (*bonus_time* of 900 minutes) or wipe
  the phone (*reset_device*), and the policy's signature had nothing to do with it. Commands
  now carry an authorization signed with the family's policy key over `PD_CMD_V1|<kind>\0`
  followed by a canonical envelope that binds command id, device, kind, nonce, expiry, issue
  time, payload hash and key id. The kind lives in the tag, so a pause signature is not a
  bonus grant; the payload hash means the minutes approved are the minutes applied. Three
  gates run before any kind is dispatched: an already-applied command id is a replay, bonus
  time accrues to 240 minutes a day per app, and an unsigned command is refused once custody
  is latched. Before the latch — with no edge signing deployed yet — an unsigned command
  still applies, bounded by the cap and the replay ledger; `W12-02C` is the signing end.
- **The device's private key was inside the backup** (`R3-01`). The container is sealed with
  a key Supabase holds, so an Ed25519 key that travels in it is a key the server can obtain,
  which is the one thing that key exists to prevent. Schema 2 carries the public half only
  (fingerprint plus PEM); a schema-1 file still imports and its key field is ignored. A
  restore therefore restores settings and receipt but does not write a pairing — the phone
  pairs again and the fresh key is generated and attested on the device.
- **An export was not gated on custody** (`R9-SM-05`). Export is the operation that copies
  everything and then erases the phone, so under latched split custody it needs two
  signatures. `ExportGate.refusal` refuses a latched export until a co-signature is
  presented, and nothing can present one yet, which is deliberate: a latched family gets a
  refusal it can see (and a sentence pointing at the portal) rather than a half-run gate.
  `BackupService.neverRestoredKeys` keeps `split_custody_latched`, `pinned_parent_keys`,
  `boot_counter` and `last_sync_seq` out of a restore, refused as a value and as a file
  name, and counted into the refusals the person restoring is shown.
- **Only one policy format could be read** (`R10-05`, `R8-04`). A v1 signature covers the
  body alone: no device, no family, no revision, no document kind. The phone now accepts the
  tagged v2 envelope always and v1 only while custody is unlatched, and reports
  `envelope_v2` in the optional second capability report so a server that has never heard
  the name still receives every other capability. `PolicyEnvelopeV2.parsePolicy` re-derives
  the canonical form of the parsed fields and compares it to the bytes that arrived *before*
  the signature is checked — the phone verifies what was signed, not its own
  reconstruction — and an offboarding authorization that claims v2 without its signed bytes
  is refused rather than read as v1.
- **A full queue lost history silently** (`R6-01`). `existing.removeAt(0)` made room and said
  nothing, so a flood of chat notifications could evict the record of a limit being reached
  and the diary read as a quiet week. Two rules replace it: a reserved lane
  (`QueueOverflow.PROTECTED_TYPES` — limit reached, emergency stop, break-glass, the admin
  receipts, the summary itself) that is never evicted to make room, and one
  `QUEUE_OVERFLOW` event written *before* the delete carrying the count the delete actually
  returned, signed with this phone's key over `PD_QUEUE_OVERFLOW_V1`. Every event also
  carries `local_seq` from a single counter (`meta.event_local_seq`), reserved as well for
  the location sample that is sent without being queued; the row id could not serve it,
  because it is reused once the table is emptied and a gap would then look like a replay.
- **A managed phone could pair itself again** (`R9-AN-01`). The action cleared the device
  store while Device Owner survived, leaving a phone enforcing a policy it could no longer
  fetch and a family it could no longer reach. `DeviceOwnerPairing.rePairAllowed` gates it
  and `MainScreen` passes `null` instead of the callback on a managed phone, so no code path
  from the screen can clear `DeviceStore`, `PolicyStore`, `BonusStore` or `UsageLedger`; the
  screen draws the absence as a sentence naming the portal, where re-pairing is signed.
- **A Lock Task exit was one intent extra away** (`R9-AN-02`).
  `com.jeffers.phonediary.extra.FOCUS_ACTION=exit` left Lock Task during bedtime, so any app
  able to start the Activity could end the lock — and the coordinator sent the same extra on
  its own launcher intent, which is what made it look authoritative. The action is now
  `DeviceOwnerRuntimePolicy.focusAction` computed from the stored policy and recomputed on
  every resume, the coordinator's extra is deleted, and `GovernancePolicyTest` scans main
  sources so no focus-action extra can come back.
- **The pin is compile-time for policies, and the applier says so** (`R9-CR-02`, paired with
  §18.14's `R12-A2-02`). `PolicyApplier` passes the fetched envelope to `PolicyAcceptance`
  with its version and signed bytes and leaves key resolution to
  `BuildConfig.PINNED_SIGNING_KEYS`; a `signing_keys` row the APK does not carry is refused
  as `key_not_pinned` even when its id matches.

**What this does not do yet.** One seam is still declared and un-installed: the export
co-signature flow (`ExportGate` refuses a latched export; the co-signature that would
authorise one is not built). `CustodyLatch.install` is now installed by `SplitCustodyStore`
(§18.18), so a latched family's phone refuses v1, unsigned commands and unlatched policies.
Until a family latches, a v1 envelope is accepted on a phone whose family has not latched, an
unsigned command applies while unlatched, and no export is ever authorised — each the safe end
of its trade, and each recorded here so the next audit does not have to rediscover which end
it is on.

**Verification:** `./tools/check-android.sh` (ktlint, detekt, lint across all six modules, the
DPC manifest gate, `:app:testDebugUnitTest`) with the new `CommandEnvelopeTest`,
`QueueOverflowTest`, `PreviousEnrollmentWipeTest` and `DeviceOwnerUnenrollerTest`, plus
additions to `PolicyAcceptanceTest`, `BackupServiceTest`, `CapabilityReporterTest` and
`GovernancePolicyTest`.
### 17.13 Split custody: two parents' keys for the irreversible actions (W12-02B)

A single parent session is enough to publish a policy, remove Device Owner, delete a
household or reset a phone. That is correct for a household with one adult and wrong for a
household with two, where one adult must not be able to erase the other's evidence. Split
custody makes those four actions cost **two independent keys**.

**The registry.** `family_parent_keys` holds one row per key: `scheme`
(`webauthn_es256 | ed25519`), the SubjectPublicKeyInfo PEM, and — for a hardware credential
— its `rp_id` and `credential_id_b64url`. The row's `key_fingerprint` is the hex SHA-256 of
that PEM and is what the plan calls `parent_key_id`; it is computed by the registering RPC
from the PEM it is about to store, never accepted from the caller, so a client cannot
register one key and later claim a signature came from another. The key material is
immutable and the status transitions are one-way under `guard_signing_key_transition`
(`active → retired | revoked`), extended to drop attempts to rewrite `public_key_pem`,
`scheme`, `rp_id`, `credential_id_b64url`, `key_fingerprint`, `family_id` or `user_id`.

**The latch.** `families.split_custody_latched` is one-way (KB-S0-3A2). The predicate the
gates ask is `pd_custody_enforced(family)` — the latch column **or** two distinct parents
holding active keys — so a household is protected from the moment its second parent
registers, not from the moment somebody remembers to flip a flag.

**What the database can check, and what it cannot.** PostgreSQL has no Ed25519 and no
ECDSA-P256 verifier (said in this repository since 20261201130000), so the *mathematics* is
verified in `sign-policy` with WebCrypto and re-verified on the phone against its pinned
key (KB-W12-02C). The database does the part it can do exactly:

- `pd_custody_enforced` decides whether a co-signature is required at all;
- `pd_policy_cosignature_gate` recomputes `base64url(sha256(body text))` and compares it to
  the co-signature's `challenge_b64url`, so a signature made for a different revision cannot
  be replayed onto this one, and requires the named key to be an active key of *this*
  household;
- `deletion_approvals_require_cosign` and `commands_require_cosign` refuse the row without
  a co-signed, unexpired, unconsumed challenge for exactly this family, action and subject,
  and burn it on use — one prepared action, one signature, one execution;
- `rpc_set_parent_key_status_v1` refuses to retire the last two holders of a latched
  household, because a latch that cannot satisfy its own gate is a household that cannot
  act.

**Binding a signature to an action, not to a verb.** A co-signature over "the deletion,
please" can be moved to any deletion. So the action is prepared first and its canonical
names the prepared row (or, for an unenrollment, the authorization's `command_id`,
`device_id`, `expires_at`, `policy_revision` and `policy_key_id`); the parent signs those
exact bytes; and the consumer compares digests rather than trusting a shape. For an
unenrollment the portal names `expires_at` once (`rpc_prepare_unenroll_v1`'s clamped
`p_expires_at`), because a value stamped at preparation and again at signing is two
different messages and the challenge would never match. The canonical renders that
timestamp in UTC with a fixed format for the same reason: a canonical that depends on the
connection's `TimeZone` is not a canonical.

**One person is not one key.** The floor is two active keys **from two different people**
(`pd_family_latched`), because two keys in one pocket and 2-of-2 are not the same control.
Each parent is encouraged to hold two of their own (a hardware credential plus a printed
Ed25519 card) so the loss of one device does not strand the household — but those two count
as one holder. The same rule is applied where an authorization is *spent*:
`pd_take_two_of_two` does not trust `family_authorizations.state = 'approved'` (a column
nothing constrains), it counts two distinct approver rows whose fingerprints are two
distinct active custody keys of the household. A row set to `approved` by hand, one person
holding two keys, or two rows carrying one key all fail to satisfy it.

**Fail-closed on the browser side too.** Reading the custody listing is treated as
"latched" when it fails: a database blip must not be the reason a required signature is
skipped. A page with a stale CSRF token returns to the page its form lives on; a foreign
`Origin` gets 403. The co-sign page posts to the page that owns the action, never to a
caller-supplied URL, and the one same-site path it does accept is validated by
`cosignReturnPath`.

**Verification:** pgTAP `68_parent_cosigning.sql` (60 assertions: registration, the
per-scheme uniqueness, the retirement ceiling, the challenge binding, the publish gate,
both command triggers, the deletion approval, and the one-way latch),
`supabase/functions/sign-policy/cosign_test.mjs` (22: forged, replayed, wrong-challenge,
wrong-origin, wrong-rpId, missing-UV, DER-vs-raw, key mismatch, a v1 assertion replayed as
a signature), and `portal/test/parent-cosign.test.mjs` (15: the gates, the pages, the
entry-point selection, and a signature made by the offline card verifying against the key
the portal registered).

### 18.16 An update channel that proves who published it, and three safety commands

The self-updater trusted a document nobody had signed, and the two actions that hurt most — a
lock, a wipe — were either unauthenticated or immediate. Six findings, one theme: a check that
was described in the design and never performed by the phone.

- **The index was trusted because it arrived over TLS** (`R9-UP-01`). `index-v2.json` carries no
  signature, so any mirror, any mis-issued certificate and any host that answered with a
  plausible document could name a version and a hash the phone would install. F-Droid's v2 format
  already answers this: `entry.jar` is a signed JAR whose `entry.json` names the index file and
  its SHA-256. The phone now fetches the JAR first, verifies it with `JarFile(file, true)` — which
  checks each manifest digest as the entry is read, so the bytes parsed are the bytes signed —
  and requires **exactly one** signer whose certificate SHA-256 is the compiled-in pin for the
  repository key (`3dbe92…7b94`, `CN=vnic0`). A second signature block is a refusal: a co-signed
  archive is a different binary than the one the repository published. The index bytes are then
  checked against the claim's size, SHA-256 and filename, and against the newest entry this phone
  has accepted, so yesterday's genuinely-signed index cannot be replayed as today's. Raw
  `index-v2.json` is no longer fetched at all.
- **The TOCTOU window before `commit()`** (`R9-UP-02`). The updater hashed a cached APK, closed
  it, and reopened the same path to copy into the session — between the two opens the path is
  just a name any process could rewrite. The digest is now computed from the buffer that is
  written into `Session.openWrite()`, the length is counted as it is written, and both are
  compared to the signed index before `commit()`; the staged archive is read back out of the
  session and verified again, so the identity checks (`packageName`, `versionCode`, signer) run
  against the bytes `PackageInstaller` will actually install. Cached archives get a unique name
  per attempt and cleanup runs under the same monitor the staging holds. The signing block is
  read directly (`APK Sig Block 42`, v2 `0x7109871a`, v3 `0xf05368c0`) because no
  `PackageManager` API says which scheme produced a signature; a candidate may not be weaker than
  what is already installed, so once a v3 build is on the phone a v2-only archive cannot replace
  it.
- **`package_release_gates`** (`R9-UP-03`). A Device Owner installs for the family, so the
  repository's signature answers a narrower question than it looks: *the release key produced
  this*, not *this family agreed to it*. A curated package now needs a `(package, version_code,
  apk_sha256)` pin inside the signed policy, with an optional expiry; the app itself still
  updates on the repository signature alone, which is what a single-custody family has always
  relied on. An empty `curated_pkgs` used to authorise **every** package and now authorises none.
  A refusal by policy is recorded as *waiting for a parent* and does not burn the two-strike retry
  budget that exists for broken updates.
- **Rekor remote actions** (`R9-CR-03`, `R10-03`). The verification key used to arrive as a
  parameter, so a caller could pass its own key and sign its own proof; the signature was checked
  by searching for a base64 substring; and there was no inclusion proof at all. All three are
  closed. `RekorVerifier` pins the Sigstore Public Good instance's P-256 SPKI and its log id
  (`c0d23d6a…51801d`) as constants whose agreement is itself checked, parses the SET,
  re-canonicalises it (RFC 8785 via `JcsCanonical`) and requires the bytes to be **identical** to
  the ones signed, verifies ECDSA over them, and then verifies an RFC 6962/9162 Merkle inclusion
  proof (`Rfc6962`, leaf `0x00`, node `0x01`, the RFC 9162 §2.1.3.2 walk including the
  last-leaf-level step). The entry is bound to the action by the `hashedrekord` digest the device
  computes from `REMOTE_WIPE_ISSUED|<deviceId>|<commandId>`, so a proof for somebody else's wipe
  does not verify. Entry age is bounded to an hour with five minutes of future skew, and every
  replay-nonce write is `commit()`, not `apply()`. The production entry point takes no key
  at all: the key and the log id are one `Pin` value whose two halves must hash to each other
  (`rekor_pin_inconsistent` otherwise), and the fixture seam the test vectors need is a name
  no `src/main` file is allowed to contain — `RekorPinContractTest` reads every one of them
  and fails on a second reader.
- **72-hour stop block and a 24-hour cancellable wipe** (`R10-ADV8-04`). A wipe is no longer an
  act. A verified order schedules a 24-hour countdown, shows an ongoing notification, and is
  cancellable by the person holding the phone with the phone's own lockscreen credential
  (`WipeCancelActivity` → `KeyguardManager.createConfirmDeviceCredentialIntent`); an
  `EMERGENCY_STOP_COLLECTION` both cancels a running countdown and hard-blocks new ones for 72
  hours, checked again at execution time so a wipe scheduled before the stop cannot fire through
  it. Factory Reset Protection is cleared immediately before the wipe so the child is not left
  with a phone only a parent's account can set up again, and a failure there is a receipt rather
  than a reason to abandon the wipe. `device_admin.xml` now declares `force-lock` and
  `wipe-data`, the two policies the app actually performs.
- **`EMERGENCY_STOP_COLLECTION` and `CollectionGate`** (`R9-SM-01`). There was no way to say
  *stop recording, now*: a parent could narrow a policy and wait for the next sync, which is
  slow, silent and reversible by anyone who can write a policy row. The stop is its own control —
  immediate (every Class D collector reads `CollectionGateStore.isOpen()` before it reads a
  field: notifications, screen text, usage, location), loud (a `CaptureLog` receipt plus an
  `EMERGENCY_STOP_COLLECTION` event), and one-way against policy: only a later signed
  `resume_collection` reopens it, because a stop that a routine sync could undo is a suggestion.
  The first stop keeps the clock, and a resume issued before the stop cannot reopen the gate.
  Four kinds (`emergency_stop_collection`, `resume_collection`, `remote_lock`, `remote_wipe`)
  demand a signature **whatever the custody state is**, which is why `CommandApplier`'s gate now
  returns a `CommandGate` verdict (`Signed`/`Unsigned`/`Refused`) rather than the absence of a
  string.

**Server half.** `20261212120000_s0_4a2b_restricted_commands.sql` extends the closed kind list and
the `event_type_allowed` vocabulary (a receipt the server does not know makes it refuse the whole
sync batch), rebuilds `rpc_issue_command_v1` from its newest definition with the restricted
validator in front, and adds `pd_validate_restricted_command`: the three signature-bearing kinds
require `payload.authorization` to be an object, and `remote_wipe` additionally requires a
complete Rekor bundle and a TTL between 25 and 168 hours so the order outlives the countdown it
starts.

**What this does not do yet.** The inclusion proof is checked against the tree root carried in the
bundle rather than against a separately signed tree head, so the property proved is "this entry is
in the tree this bundle describes" — the SET itself, which is signed, is what makes the entry
authentic. `package_release_gates` covers curated packages and has no editor yet; `KB-W12-02D`'s `release_gate` pins the phone's own updater from the portal. The countdown runs in
WorkManager, so a phone that is off for the whole 24 hours wipes when it next wakes.

**Verification:** `./tools/check-android.sh` (ktlint, detekt, lint across six modules, the DPC
manifest gate, `:app:testDebugUnitTest`) with the new `FdroidEntryJarTest` (the positive case uses
the live repository's signed `entry.jar` and the compiled pin), `SelfUpdatePackageInstallerTest`,
`PackageReleaseGateTest`, `RekorVerifierTest`, `RemoteActionGuardTest`, `CollectionGateTest` and
`RestrictedCommandsTest` (which scans the sources so every synced receipt is a word the server's
vocabulary knows), plus pgTAP `68` (18 assertions).


### 18.17 The sweep the audit found: ADV-1..4 and ADV-8 on the phone

Four audit families, one shape: a rule written down and enforced somewhere other than where
it mattered.

**A second phone inside the phone.** `DISALLOW_ADD_PRIVATE_PROFILE` (API 35),
`DISALLOW_ADD_CLONE_PROFILE` (API 34), `DISALLOW_USER_SWITCH` and
`DISALLOW_ADD_MANAGED_PROFILE` are set on every managed profile — a clone or a private space
is the same apps with none of this policy applied to them. The names a platform does not
know are omitted rather than demanded (`DeviceOwnerDecision.secondaryProfileRestrictions`),
because a read-back that insists on a restriction an old image cannot store fails the whole
policy on that phone. `SecondaryProfileWatch` reports an extra user as
`SECONDARY_PROFILE_DETECTED` and restates the restrictions, so detection is evidence even on
an image that ignored the request.

**Debugging, sideloading and credentials.** `DISALLOW_DEBUGGING_FEATURES`,
`DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY` and `DISALLOW_CONFIG_CREDENTIALS` are
unconditional in `STANDARD` and `STRICT`. They used to hang off `lockDebugging` and
`autoUpdate`, so a family that turned automatic updates off silently re-opened wireless ADB
and sideloading.

**The accessibility switch.** Android 13 ignores
`setSecureSetting(ENABLED_ACCESSIBILITY_SERVICES)` for a Device Owner: the write returns
normally and changes nothing. `DeviceOwnerGuard.rearm` no longer pretends; it re-asserts
`setPermittedAccessibilityServices`, reports honestly that only a person can switch the
service back on, and leaves one receipt per hour instead of one per refresh. The permitted
set is this app plus every service already enabled plus every system service, because an
accessibility lock that switches TalkBack off is worse than the bypass it closes.
Keyboards (`setPermittedInputMethods`) and the launcher
(`addPersistentPreferredActivity`) are pinned the same way, and every lock is released in
`DeviceOwnerGuardrailRestorer` before `clearDeviceOwnerApp()` — a permitted list left behind
after offboarding is a phone nobody can change any more.

**The ways out.** `EmergencySafetyFloor` is the single list of packages a policy may never
hide, suspend or pause: dialers and the in-call screen across AOSP and four OEMs, System UI
(which draws the lock-screen emergency dialer), and the default messaging apps behind 988,
741741 and Text-to-911. `SystemAppController.applyHiddenPackages` and
`DeviceOwnerPackageController` ask it first and record `SAFETY_FLOOR_REFUSED` when a policy
tries; `PauseScope.EMERGENCY_PACKAGES` is the same object, not a third copy. A dial handler
is exempt from blocking only when it is the telecom default dialer or a system app
(`DialerPackages.admittedHandlers`), because `ACTION_DIAL` is answered by any app that
declares it.

**Local consent for the private categories.** A signed policy is a parent's request, not a
child's consent. `CollectionGate` answers "may this be read" for the categories that read
the inside of a life — screen text, messages and call text, notification words, audio,
camera, precise location — from a preference the person holding the phone set, default deny,
with the resolver installed in `Application.onCreate` before any collector can run. While
any of them is on, `ConsentEscalation` keeps an ongoing, non-dismissible notification in the
shade naming the category. Opting in can be taken back from the same screen with no network
call (`ConsentPreferences.revoke`, receipt `CONSENT_REVOKED`): collection stops on the next
event whether or not the server has been told, and the sentence says so in both directions.

**The session and the wipe.** `device.json` no longer holds a bearer token in the clear: the
access and refresh tokens are AEAD-wrapped by the Keystore key with their own domain labels,
so a ciphertext cannot be moved between slots, and an enrollment written before this is
migrated on first read. `clearLocalState()` wipes `noBackupFilesDir`, `cacheDir` and
`codeCacheDir` as well as the database, and calls `DeviceKeyVault.destroy()` — the
difference between deleting files and destroying access. SQLCipher runs `secure_delete = ON`
with `cipher_memory_security = ON`, the raw key bytes are zeroed, and `BackupCrypto` v2 uses
600,000 PBKDF2 iterations with the header authenticated as AAD (v1 files still open, because
a backup must survive the upgrade that reads it). The background KEK deliberately does
**not** set `setUnlockedDeviceRequired(true)`: the guard, the sync worker and the collectors
run while the phone is locked, and an earlier wave's version of that flag deadlocked them
into `CORRUPTED_OR_WIPED`. An interactive-only secret gets its own key; the locked-screen
boundary for everything else is file-based encryption.

**The network.** `network_security_config.xml` permits no cleartext and trusts only the
system store; the debug variant overrides it with a four-host domain list, never a blanket
switch. A release build refuses a non-`https` `pdSupabaseUrl` at configuration time and has
no emulator default to inherit. `PhoneDiaryApi` refuses a plaintext backend before opening a
socket, refuses redirects, refuses a declared length over 2 MiB, stops a streamed body at
the same cap, and refuses a `200 OK` that is not JSON — a captive portal's login page used to
parse into an empty success. Private DNS's captive-portal downgrade is bounded by a monotonic
ceiling (10-minute first attempt, 15-minute ceiling) evaluated by `fallbackAction`, restored
through `registerDefaultNetworkCallback` on the *default* network, and picked up after a
reboot by `resumePendingFallback` instead of staying downgraded forever.

**The graduation date.** `graduation_at` is bound once, from the first signed policy the
phone verifies (`GraduationGate.reconcile`), and can never be moved: a later date is
`GRADUATION_EXTENSION_REFUSED`, a date beyond five years is refused outright. On the day,
`DeviceOwnerUnenroller.unenrollSelf` runs the same teardown a signed offboarding does, with no
parent co-signature — requiring one would turn an eighteen-year-old's autonomy into a request
that can be refused. Before that day the device-management screen draws the control disabled
and says who can do it.

**Verification:** `AdvHardeningTest` (12: floor, dialer exemptions, accessibility permitting,
secondary-profile count, graduation bindings, suspend default), `GuardAccessTest` (the
watchdog's revocations), `PrivateDnsFallbackTest` (the ceiling and the reboot case),
`DeviceStoreTokensTest`, `BackupCryptoHardeningTest` (600k, AAD, v1 acceptance),
`TransportSecurityTest`, `ManifestAndTransportTest` (manifest and XML invariants),
`DeviceOwnerScreenTest` (the graduation card and its sentences), and `ConsentAccessSectionTest`
(the local stop). `./tools/check-android.sh` is the gate.


### 18.18 The P1 sweep: a diff instead of a window, a slot per secret, and a file that admits what it dropped

Seven findings from the Round-12 consolidation, each one a control that existed and was
enforced in a shape that cost something else.

- **Suspension was reconciled by clearing and re-applying** (`R12-A1-04`). `reconcile()` lifted
  every suspension and set it again, which is an unlock window one `setPackagesSuspended` call
  wide — a child who opens a blocked app in that window keeps it open — and it re-suspended
  hundreds of unchanged packages on every watchdog tick. `PackageSuspension.plan` now computes
  a `SuspensionDelta` (what to suspend, what to release) and `applyDesired` reads the platform's
  current state per package before acting, applies only the difference, and never releases a
  package the phone must keep (dialer, in-call screen, launcher, keyboard, emergency dialer) or
  one it could not read — an unreadable package is protected on both sides, because releasing
  something blocked is the failure that matters. The inventory behind a "pause everything" or a
  bedtime is now the launcher's own (`PausablePackages`): every package that answers a launcher
  intent plus every non-system package, so an OEM's own Chrome, YouTube or Photos is covered
  where "the packages the user installed" left the browser wide open, and the set is recomputed
  from the platform on each pass rather than stored, so an OS update that adds or renames a
  preload is picked up instead of pinned.
- **A poison row was deleted, silently** (`R12-A1-05`). A row the server refuses forever
  (`PT400`/`PT422`) blocks every batch behind it, so it cannot stay in the queue; deleting it
  left a gap in the diary with nothing to say a limit had been reached. It now moves to the
  phone's own `dead_letters` table (schema v2, bounded at 200 rows, trimmed oldest-first) and one
  signed `QUEUE_QUARANTINED` summary is written into the queue *before* the row leaves, naming
  the count, the kinds, the first twenty event ids and a digest over every row, under
  `PD_QUEUE_QUARANTINED_V1` domain separation so the signature cannot be replayed as an overflow
  receipt. The summary is in the queue's reserved lane and in `event_type_allowed`, so a parent
  can read it. A queue whose probe budget runs out mid-batch still sets aside what it named
  (`PoisonPillRecovery`), and a probe that already uploaded rows settles them rather than
  quarantining them.
- **The device-admin tier's two moments died with the admin** (`R12-A1-06`). Android asks before
  the app is removed while a device administrator is active, and both that request and the
  completed deactivation were written only to the phone's own receipt — which the uninstall that
  follows the deactivation erases, so the one event worth having vanished with the guard.
  `AdminReceipts` queues `ADMIN_DEACTIVATE_REQUESTED` and `ADMIN_DEACTIVATED` as ordinary synced
  events and runs one expedited sync inside the broadcast's ten-second leash (`goAsync`, six
  seconds of flush), so the row is usually already on the server before the app is uninstalled.
  `ADMIN_ACTIVATED` is deliberately **not** queued: it is not in the server's closed
  `event_type_allowed` vocabulary, and an unknown type makes the server refuse the whole batch —
  the receipt would have quarantined itself and pushed a `QUEUE_QUARANTINED` line into the diary
  in place of the deactivation it exists to deliver.
- **A restore trusted the file it was handed** (`R12-A2-03`). `authorization.backupVerified` was
  set by the server and never read, so a container the server did not recognise was one decrypt
  away from being applied. It is now refused twice: `RestoreGate.consume` will not hand out an
  authorization at all when the server answered `backup_verified = false` (or omitted the field
  — the default is false, so a server that stops sending it fails closed), and the refusal is
  `PersonFacing` because the code is already spent by then; `BackupService.verify` keeps its own
  `require` as the second line for an authorization built any other way. The size limit ran on an
  array `readBytes()` had already grown to the file's size, so it never prevented the allocation
  it described: `BoundedRead` reads in 64 KiB chunks and refuses the moment a 64 MiB cap is
  crossed, on both paths that read a file (`restoreBackup` from a document, and
  `BackupService.importFrom`, which took an `InputStream` and read it whole), and a payload's
  preference files (64), preferences (4,096) and extras (512) are counted before `apply()` walks
  them. A zip bomb, or simply the wrong file, is now a refusal on the screen where a child is
  trying to get their diary back.
- **One Keystore key wrapped eight secrets with no slot name** (`R12-A2-04`). Any ciphertext
  could be pasted into any other field — the session token into the field holding the signing
  key, the break-glass seed into the push endpoint — because the wrapping key was the only thing
  that had to match. `DeviceKeyVault.seal` now writes `pdkv1:<slot>:<base64(iv||ct)>` and binds
  the slot as the AEAD's associated data, `openTagged` refuses a value that names another slot
  **before** it decodes or decrypts, and every store has its own label from `VaultDomains`
  (`device_state/private_key`, `device_state/access_token`, `device_state/refresh_token`,
  `database_key`, `breakglass_seed`, `zerotouch_token`, `push_endpoint`, `push_cleanup`). A value
  written before slots existed still opens, with the empty label it was written with, and is
  re-sealed under its own slot on that first read. `VaultDomains` records why the plan's
  `policy_cache` and `sync_cursor` are not slots — both live inside the SQLCipher database and
  are opened by the database key, not by the wrapping key — and why the push endpoint and pending
  cleanup, which the plan did not name, are: leaving them unbound would have left the transplant
  hole open in the two places an attacker would try next. `AadBindingTest` now proves the
  binding itself against a real AES-GCM key (the Keystore does not exist on the JVM, so the
  cipher is the test's and everything above it is production code): a value round-trips in its
  own slot, all eight slots produce distinct ciphertexts for the same plaintext, a value whose
  slot name was rewritten to another domain still fails the tag, and a legacy unlabelled value
  opens only under the empty label.
- **A bundle was bound to a family, not to a phone** (`R12-A2-05`). `SneakernetPolicy.install`
  compared the family id and nothing else, so swapping two files between siblings in one family
  handed one child the other's limits — the file carried the same `family_id` and a valid
  signature. It now requires the bundle to name this device (`OTHER_DEVICE`) and refuses a bundle
  that names neither id when this phone is enrolled (`NO_IDENTITY`); the check that used to be
  skipped whenever either side was null was the hole. The PBKDF2 count a file declares is
  authenticated only *after* the key is derived with it, so a bundle declaring `Int.MAX_VALUE`
  was a CPU denial of service on the child's phone and one declaring `1` was barely stretched at
  all: `requireAcceptableIterations` refuses anything outside 100,000..600,000 by name, and
  derivation clamps to the same band as a second line (`clampIterations`).
- **`device.json` was rewritten in place and unlinked on reset** (`R12-A2-06`). Every write now
  goes through `AtomicFileStore` (staged sibling, `fd.sync()`, rename), so a torn write leaves
  the previous enrollment rather than half of a new one; a save that replaces a *different*
  phone's enrollment — a re-pair — goes through `replaceErasingOld`, which stages the new
  document, erases the old file's blocks with `SecureErase` and only then renames, because a
  plain rename leaves the previous family's wrapped signing key and session tokens in released
  blocks on a phone that is now somebody else's. `DeviceStore.clear()` erases instead of
  deleting on every unenroll, re-pair and export path, and the transient backup key and decrypted
  payload are zeroed in `finally` blocks. What neither can promise is physical erasure on flash;
  the Keystore key is destroyed on the same paths, which is what makes the leftover ciphertext
  worthless.

**What these do not do.** The subscription sweep's P2 items (overlay suppression on every modal
dialog, the VPN signer pin, update scratch namespacing, break-glass scoping, boot-count
anchoring) are `KB-S0-4B2`, and the deferred-exit paths they cover are unchanged here. The
device-admin tier still cannot stop a determined removal — it adds one dialog — and that is the
tier's whole claim.

**The follow-up: the diff is against the platform, and the admin flag follows it (t_bba3957c).**
Three things above were still trusting local memory.

- *The suspension diff read the ledger, not the phone.* `applyDesired` filtered the platform's
  suspended set to packages the ledger already knew, so a suspension the platform lost (an app
  update, a child with developer options, an OEM service) was invisible: it was in neither the
  desired set's "already done" nor the ledger, and nothing ever re-applied it.
  `PackageSuspension.readApplied` now returns the platform's answer split into suspended and
  unreadable for every package a pass may touch, and the plan is computed from that. The
  unreadable set stays protected on both sides.
- *A suspension could be created that nothing could lift.* `DeviceOwnerPackageController.suspend`
  ignored `capturePackageBaselines`' result and suspended its targets anyway; every restore path
  (`clearSuspensions`, `DeviceOwnerUnenroller`, `DeviceOwnerStateCleaner`) walks the ledger, so a
  package whose baseline was never recorded stayed suspended until the phone was unenrolled.
  It captures first and suspends only what the ledger holds, recording
  `DO_PACKAGES_NOT_RECORDED` for the rest; `clearSuspensions` also stops re-issuing a DPM call
  for a baseline that already matches.
- *Two launcher answers, and one of them unsafe.* `GuardExemptions` discarded a `FallbackHome`
  answer (Settings pretending to be HOME) and fell back to a query; `resolveExemptions` in this
  file did neither. On an image where HOME resolves to Settings, the suspension path exempted
  Settings and could suspend the real launcher during a pause. `LauncherPackages` is now the one
  rule, used by both, and `PausablePackages.pausableTargets` subtracts the emergency floor from
  the launcher inventory so a "pause everything" cannot suspend an OEM preload that is also the
  dialer or the messaging app behind 988.

**The user-space admin's flag is a cache with an expiry, and its sync runs where it can finish
(t_bba3957c).** The ordinary-install admin's state lives in the system, and the child can switch
it off from Settings at any moment; a stored boolean that outlived that was a control claiming
to be on after it was gone. `UserSpaceAdminState.read` reconciles the cached flag against
`isAdminActive` on every call and rewrites it when they differ, and the deactivation callback's
decision is a pure function: a transition clears the cache and notifies the family once, a
repeated callback is not a second event, and a callback that races a still-active platform
record claims nothing. The expedited sync that carries the receipt now runs under `goAsync()`
in a `Dispatchers.IO` scope that finishes the pending result, instead of a detached launch that
let the receiver return and the process die first; `UserSpaceAdminState.syncOnce` allows one
sync at a time so two callbacks cannot upload and trim the same batch twice.

**Verification:** `PackageSuspensionTest` (the delta is empty when nothing changed, a protected
package is never released, an unreadable one is neither, a lost suspension is planned again, a
pause-everything inventory keeps the floor out), `UserSpaceAdminStateTest` (the cache is
corrected in both directions, the deactivation race cases, one sync at a time, timeout,
failure), `LauncherPackagesTest` (Settings is never home, the query fallback), `QueueQuarantineTest` (a refused row is
kept, so is the receipt, and the table trims to 200; the same row twice is one letter and one receipt; a
refused receipt is shelved but never summarised by another; every event ends on the shelf or in the queue;
the state is entered by a refusal and left when a batch settles, with the letters kept),
`QueueQuarantineTransitionTest` (the pure transition rules: a no-op pass changes nothing, a receipt-only pass
keeps the last receipt id, settling resets the streak), `PoisonPillTest` / `PoisonPillRecoveryTest`
(dead-letter path, quarantine after the probe ceiling, settle-after-upload), `QuarantineHealthCardTest` (the
child-facing copy says the rows were kept and the family told, and the card is drawn only in the state),
`AdminReceiptsTest`
(the two queued types are the two the server's vocabulary holds, activation never leaves the
phone, the flush fits the leash), `RestoreBoundsTest` (a restore without `backupVerified` is
refused, a stream longer than the cap never allocates it, entry counts are bounded),
`VaultDomainsTest` (every slot distinct, a foreign slot refused before any key work, no main
source writes an unlabelled secret or a literal slot label), `DatabaseKeyVaultTest` (a legacy
value re-sealed exactly once), `SneakernetFormatTest` (iteration band, both refusals),
`SneakernetPolicyTest` (other device, no identity), `PreviousEnrollmentWipeTest` (a re-pair
leaves zeroed blocks where the previous family's record was, an ordinary save does not pay for
the erase), `DeviceStoreEraseTest` (an erase overwrites before unlinking, a second erase is a
no-op, a directory is refused, `clear()` removes all three copies and leaves other stores' files
alone, a failed erase is not published over, a clear racing a save leaves a whole document or
none, and the store works again afterwards). `./tools/check-android.sh` is the gate.
### 18.19 The remaining Round-12 P1/P2 Android sweep (KB-S0-4B2)

The P0s above were the findings that turned a control off. This pass is the ones that
left a control weaker than designed — a dialog that was a second unprotected window, a VPN
pinned by name and not by key, an updater that trusted its transport, a break-glass scope
whose name did not match its effect, two clocks that outlived their boot, and five smaller
lifecycle edges.

**Dialogs are windows too (R12-AN-02).** A Material `AlertDialog` renders in a
window of its own, so `SecureWindow.apply` on the activity's decor view never reached it:
an overlay could sit over a destructive confirm or a consent button on a screen that had
already been defended. `SecureDialogs.kt` carries the two halves — `secureDialogProperties()`
sets `SecureFlagPolicy.SecureOn`, and `SecureDialogWindow()` finds the dialog's window
through `DialogWindowProvider` and applies overlay hiding and `filterTouchesWhenObscured`.
`ManifestAndTransportTest` scans every `AlertDialog` in the app and fails if one omits
either, so a new dialog cannot quietly reopen the hole.

**A VPN is a signer, not a package name (R12-AN-03).** `AlwaysOnVpnCoordinator.apply` used to
check only that a package with the configured name was installed, then hand Android a
lockdown against it — and lockdown makes that app the phone's only route to the network.
`VpnSigner` compares the SHA-256 of the installed package's signing certificate against the
policy's `device_owner.always_on_vpn.signer_sha256`, refusing an unpinned VPN
(`vpn_signer_not_pinned`), a different key (`vpn_signer_mismatch`), or more than one signer
(`vpn_signer_not_single`), and records `DO_VPN_POLICY_REFUSED`. Both sides normalise the
digest the way `apksigner` and `keytool` print it (colons, spaces, hyphens, case), so
punctuation is never the reason a phone loses its VPN. The read itself is the signing
certificate, not the legacy `signatures` field: a rotated app contributes only its current
certificate (the last of `signingCertificateHistory`, which is ordered oldest first), while a
co-signed app contributes every certificate in `apkContentsSigners` so a build the pinned key
signed *alongside* another is refused rather than matched on one of its signers. The portal's
policy linter blocks publish with `VPN_SIGNER_MISSING` when a VPN is named with no valid
digest, the editor carries the field so an unrelated edit cannot drop it, and
`contracts/policy.schema.json` declares it.

**The updater trusts a direct 200 and its own directory (R12-AN-04/05).** `versionCode` is
`YYYYMMDDNN` across every app in an F-Droid repository, so `update-<versionCode>.apk` was one
filename shared by apps published on the same day. Every scratch file now lives under
`noBackupFilesDir/updates/<package>/<channel>/<versionCode>/<sha256 prefix>.apk` — the
channel segment being the repository host and path, so an archive staged for one repository
can never be found by another — and the old `cacheDir` tree is swept. Scratch is swept by
age, not by deleting the tree: a partial after a day, a verified archive after a week, under
the same monitor the download holds. The transport refuses redirects outright (require a
direct HTTP 200), refuses 204/206 and any declared type that is not an archive, and makes
that verdict a pure value (`SelfUpdateTransport`) so each rule is tested without a socket;
the verdict also refuses a `200` reached through any redirect, and every connection in the
app is opened with `instanceFollowRedirects = false`. `SelfUpdateArchive.stageVerifiedArchive`
writes and hashes the bytes in one pass and deletes the partial *and* the digest-named target
on any size or digest mismatch, so a tampered download cannot survive to be read later.

**A refused curated install is an attempt, not an infinite loop (R12-AN-06).** The submit
path consulted `UpdateAttemptLedger` and the result receiver never wrote to it, so an async
platform rejection left the failure count at zero and the next sync re-submitted the same
package forever. Both sites now go through one ledger call.

**Break-glass says what it does (R12-A8-07).** `dns_pause_15m` paused *apps* instead of
opening the internet, so typing the code on the block screen blocked the child in more apps
than before. It now temporarily releases Private DNS for fifteen minutes through the same
bounded downgrade path a captive portal uses (monotonic start, restore worker, ceiling), and
`unenroll` — which the phone deliberately never performs — is recognised and refused with
the sentence that sends the owner to the portal instead of "that code did not match". Every
redemption writes a `BREAKGLASS_REDEEMED` receipt, refusals included.

The pause is not a timer. Its window is a record (`DnsPauseStore`): the monotonic start, the
`BOOT_COUNT` it was measured on, and the code's own budget, written synchronously before the
DNS release is attempted and never widened by a second code. Anything that can read the
record can ask what is left of it, so the restore worker and the process start agree on when
the pause is over without either holding a callback, and a window from an earlier boot is
taken (its clock restarted) rather than honoured. Redemption itself is gated on a
`BreakGlassVerdict.Accepted` for exactly the scope being applied: the scope name is not a
credential, and a caller that forgets the verifier gets a refusal rather than an effect.

An unenroll ends the identity as well as the ownership: after the Device Owner teardown,
`EnrollmentRevocation` binds the push endpoint for cleanup while the old identity can still
authenticate it, erases the break-glass seed, the custody keys and the DNS window, erases the
enrollment document, and destroys the wrapping key last. `UnenrollReport.enrollmentCleared`
is the answer to that half, kept apart from `ownerCleared` because they fail separately.

**Two deadlines that outlived their boot (R12-CR-07/09).** `elapsedRealtime` restarts at
zero on reboot, so a break-glass lockout armed on a day-long uptime became a multi-day
lockout after a restart. The lockout now persists the `BOOT_COUNT` it was measured on
(`BootCount`), drops the deadline when that boot is not this one, and clamps the remainder to
the failure-count ceiling even when the count is unreadable. `PauseStore` stops requiring a
usable trusted-clock anchor for a pause already measured on this boot's `elapsedRealtime` (the
one clock a child cannot move), and treats either a changed `BOOT_COUNT` or an
`elapsedRealtime` smaller than the stored reading as a new boot. The TOTP `last_used_step` is
written with `commit()` before the action is applied and the redemption is refused if the
write fails, so a spent step cannot be replayed after a crash.

**The boot count is durable, and a moved clock is refused (KB-S0-4B2, R12-CR-07/09).**
`BOOT_COUNT` is a settings read that can fail, and a preferences file can be cleared, so
neither was a durable identity for a deadline. `BootCount` keeps its own count in
**device-protected storage** (readable before first unlock, where the guard, block screen and
accessibility service run), sealed by `DeviceKeyVault` under `VaultDomains.BOOT_IDENTITY`, and
moves it **exactly once per boot** from either a changed platform count or a monotonic reading
that went backwards. The reading that proved the boot is persisted with the count, so a second
read in the same boot cannot count again. A record that does not open, is below its
high-water mark, or is missing while the mark survives is reported as
`BootIdentity.tampered` and counted *forward* from the highest value the phone can still vouch
for; a platform count that went backwards is the same answer. That is a guard against the file copy and
the settings edit, not against code running inside the app's sandbox.

`TrustedClock` answers a verdict rather than only a number: `ANCHORED`, `NO_ANCHOR`,
`BOOT_CHANGED`, `WALL_ROLLBACK`, `WALL_FORWARD_JUMP`. An anchor (trusted wall instant, the
phone's wall reading at that moment, monotonic reading, boot) projects what the wall clock must
read; more than two minutes of disagreement either way is a *move*, not drift. The projection is
relative, so a phone whose clock is wrong but stable is anchored and answers the server's instant
advanced by elapsed time, while a phone whose clock was moved is refused. Across a reboot the
anchor is gone and the persisted trusted-wall floor is what catches a rollback; a forward jump
across a reboot is not claimed to be detectable. `TrustedClock.trustedNowMillis()` is the
fail-closed form (null, never a guess), and `GraduationGate` uses it: an untrusted clock decides
nothing (`Decision.ClockUntrusted`, `Binding.RefusedUntrustedClock`, `GRADUATION_REFUSED_CLOCK`)
instead of comparing the graduation date against a child-settable wall clock. `TrustedTimeAnchor`
+ `TrustedClockStore` persist the anchor and floor (sealed under `VaultDomains.CLOCK_ANCHOR`), and
`SyncWorker` learns it from `rpc_sync_v1`'s `server_time`; a server time behind the floor is
refused so a rolled-back clock cannot lower the bound it is measured against.

**One exemption question, per-app debounce, a real focus release (R12-A1-07).**
`GuardExemptions` is the single answer for both the accessibility guard and the block
screen — the screen used to pass two empty sets, so a pause over every app left it standing
over the in-call UI the guard had exempted. The 1.2-second relaunch debounce is per package
(`BlockDebounce`) instead of one scalar for the whole phone. `exit_focus` now writes a
bounded `FocusRelease` (trusted clock, 1–120 minutes) which `DeviceOwnerScheduleCoordinator`
reads at the lifecycle point that can call `stopLockTask()` — the block screen cannot.

**The device proof of encryption now looks at the WAL (R12-A2-08).**
`EncryptedDatabaseOnDeviceTest` asserts `cipher_memory_security` and `secure_delete` read
back ON, that `journal_mode` is `wal`, that neither the database nor the `-wal` file carries
plaintext while a row with a marker payload is committed and uncheckpointed, and that
`DatabaseKeyVault` fails closed (no fresh key) when the wrapped key is missing beside a
database or cannot be unwrapped by the device Keystore.

**Push endpoints are public hosts (R12-AN-08).** `PushRegistrationMapper` refuses a literal
IP address (IPv4 or IPv6), `localhost`, and any port other than the default HTTPS port, so a
local UnifiedPush distributor cannot register an endpoint that points the relay at the
phone's loopback or LAN.

**The boot receiver is not exported (R12-AN-09).** `ScreenStateReceiver` declared
`exported="true"` although its manifest filter carries only the protected `BOOT_COMPLETED`
broadcast; it is now `exported="false"` (screen events arrive through the guard's own
runtime registration). The two activities a child can be trapped on already declare
`resizeableActivity="false"`.

**Verification:** `VpnSignerTest`, `AlwaysOnVpnCoordinator` on-device path in
`DeviceOwnerOnDeviceTest`, `DeviceOwnerAutoUpdateTest`/`FdroidUpdateTest` (namespacing,
transport verdict), `UpdateAttemptLedgerTest`, `BreakGlassRedeemerTest`,
`BreakGlassFocusReleaseTest`, `BreakGlassTest`, `BreakGlassLedgerContractTest`,
`PauseBootIdentityTest`, `PauseDeadlineTest`, `TrustedClockTest`, `BootCountTest`,
`TrustedClockStoreTest`, `GraduationGateClockTest`, `BlockDebounceTest`,
`BlockScreenExemptionContractTest`, `PushRegistrationMapperTest`, `ManifestAndTransportTest`,
`EncryptedDatabaseOnDeviceTest` (instrumentation), `portal/test/policy-linter.test.mjs`,
`policy-editor.test.mjs`, `policy-contract.test.mjs`, plus `./tools/check-android.sh` and
the portal unit suite.
### 17.14 Symmetric chain verification: the bundle, the offline verifier, and the pin (W12-02F)

**Who can check it.** `GET /f/:familyId/audit/verify-bundle` returns one JSON file — the
verification bundle — for any member of the household: owner, parent, **or viewer**. The
route is a thin wrapper over `rpc_verification_bundle_v1(p_family, p_max_events, p_max_audit)`,
which is `security definer`, asks `require_family_role(['owner','parent','viewer'])`, and
answers `PT404 NOT_FOUND` to anybody else. The tables it reads (`audit_log`,
`all_device_events`, `device_sync_proofs`, `policy_revisions`, `witness_checkpoints`,
`signing_keys`, `family_parent_keys`) carry no `authenticated` grant at all, so the bundle is
the only read path and there is exactly one place to audit it. A viewer is a first-class
caller on purpose: a chain the child has to take on a parent's word is a chain that proves
nothing about the parent.

`GET /f/:familyId/audit` renders the same facts for a reader — the head of the chain, each
phone's key fingerprint and attestation level, the signed policy revisions, the newest witness
checkpoint, and the last twenty `READ_SENSITIVE_DATA` entries — with the same content for every
role. `portal/test/audit-symmetry.test.mjs` pins that: the facts are identical across roles,
there is no role gate in the route, and an RPC refusal is thrown rather than rendered as an
empty chain.

**Why the bundle carries rendered text.** Postgres hashed its *own* renderings:
`detail::text`, `created_at::text`, `payload::text`. None of them is reproducible from JSON
with confidence (jsonb key order is the server's business; a `timestamptz` prints in the
session's `TimeZone`). The bundle therefore exports the rendered string beside the structured
value, and `tools/verify-family-chain.mjs` recomputes every hash over exactly those bytes. The
RPC pins `TimeZone` to UTC for the call, which is what the appending sessions used; `72_…`
asserts that recomputing from the exported text reproduces `entry_hash` for every audit row and
every device event.

**The six links.** The verifier is zero-dependency Node (standard library only), makes no
network calls, and needs no database:

| Link | What it recomputes | Refuses with |
|---|---|---|
| 1 | `audit_log` chain: `sha256(prev | action | actor | target | detail_text | created_text)` from genesis to `family_chain.head_hash`, count against `seq` | `AUDIT_HASH_MISMATCH`, `AUDIT_TAIL_TRUNCATED`, `AUDIT_HEAD_MISMATCH`, `AUDIT_GENESIS_BROKEN` |
| 2 | per-device event chains (live + archived): `sha256(prev | event_id | payload_text)`, linkage, `local_seq` order and gaps | `DEVICE_CHAIN_BROKEN`, `LOCAL_SEQ_GAP`, `LOCAL_SEQ_OUT_OF_ORDER`, `UNPROVEN_DEVICE_EVENT` |
| 3 | every event that names a `device_sync_proofs` batch: same device, `local_seq` inside the batch window, event count, and the phone's Ed25519 signature over `batch_sha256` | `PROOF_MISSING`, `PROOF_SEQ_OUT_OF_RANGE`, `PROOF_COUNT_MISMATCH`, `PROOF_SIGNATURE_INVALID` |
| 4 | every policy revision's server signature over the **stored signed payload** (`PD_POLICY_V1\0` + canonical envelope, base64 because a NUL cannot live in a Postgres string), its bindings to the row, and — when split custody is on — the other parent's co-signature (Ed25519 card, or a WebAuthn P-256 assertion with challenge, origin, rpIdHash, UP and UV) | `POLICY_SIGNATURE_INVALID`, `POLICY_ENVELOPE_BINDING`, `POLICY_COSIGNATURE_MISSING`, `POLICY_COSIGNATURE_CHALLENGE`, `POLICY_COSIGNATURE_INVALID` |
| 5 | the witness checkpoint chain: `sha256(previous | catalog_canonical | stamp)` for each checkpoint, linked to its predecessor from genesis | `WITNESS_CHAIN_BROKEN`, `WITNESS_GENESIS_BROKEN` |
| 6 | running-vs-pinned software parity: each phone's reported `apk_sha256` against the release-gate hashes (`apk_sha256` / `allowed_apk_sha256`, array or keyed-object gate) of its latest signed policy revision; either side missing is reported, not passed | `APK_HASH_MISMATCH`, `APK_HASH_UNVERIFIED`, `RELEASE_UNREPORTED` |

The same six links can be checked with no install and no terminal: `tools/verify-standalone/verify.html` is one unminified HTML page under 500 lines that uses WebCrypto only (`SHA-256`, Ed25519, ECDSA P-256, PBKDF2), refuses every network request through a strict hash-pinned CSP, and is served by the portal at `/verify.html` (W12-02G). It reads the same bundle, renders the six verdicts and the Operation SAS of every co-signed policy, and is held to the CLI fixtures by a Playwright run in real Chromium (`portal/test/verify/verify-standalone.spec.mjs`) plus structural tests (`tools/verify-standalone/verify-standalone.test.mjs`). Neither verifier offers synthetic tamper buttons.

**The Operation SAS (`W12-02G`, `R9-PT-06`).** Every co-sign page shows six numbered words (`14 · amber`) derived from the exact canonical bytes with PBKDF2-HMAC-SHA256 (200,000 iterations) over `PD_COSIGN_V1|<operation>|sha256(canonical)`. The portal imports `supabase/functions/sign-policy/operation-sas.mjs`, the offline card tool (`tools/signing/cosign-offline.mjs sas` / `sign --op`) prints the same words, and `tools/verify-standalone/verify.html` and `tools/verify-family-chain.mjs` are held to `tools/signing/operation-sas-vectors.json`. Destructive co-signs (`DELETE_FAMILY`, `UNENROLL_DEVICE_OWNER`) additionally require the typed household name or device nickname and a consequence sentence before the passkey prompt opens.

**Custody closures shipped with it.** Under split custody the server-held `unenroll` break-glass code is refused (`PT403 SCOPE_RETIRED`); a deletion request writes an immediate `FAMILY_DELETION_SCHEDULED` audit entry with a witness-receipt digest and every member (including a viewer) can read the 72-hour cooling-off notice; `rpc_update_device_info_v1` accepts a 64-hex `apk_sha256`; `rpc_device_proof_summary_v1` serves the child's own phone the facts its Proof & Privacy card shows; and `tools/backup/run-backup.sh` refuses any `AGE-SECRET-KEY-` in its config or environment.

Exit status: `0` every link verified; `1` a link failed; `2` `WITNESS_FORK_DETECTED` (the
bundle contradicts a pin); `3` the bundle could not be verified at all — an unreadable file, an
unknown format, a bundle with no `audit.entries` array. "We did not look" is never `0`.

**The pin is the anti-gaslighting half.** A server that rewrites the whole database and
recomputes every hash produces a bundle that verifies against itself; link 1 and link 2 cannot
tell the difference, and the verifier says so rather than implying otherwise. `--write-pin
pin.json` records the audit head at its sequence number, each device chain head, and the newest
checkpoint hash; `--pin pin.json` on a later run fails with `WITNESS_FORK_DETECTED` (exit 2) if
the chain before that point was rewritten, the tail was truncated, a device vanished, or the
witness chain rolled back. Keep the pin where the server cannot write — a parent's own device, a
printed sheet, another account. `tools/redteam/redteam.py` `RT-ADV7-01` executes both halves: the
rescaled rewrite passes with no pin and exits 2 with it.

**What link 5 does and does not cover.** Checkpoints are a chained digest of the *catalogue and
code* that enforce the audit trail (`pd_catalog_digest()`: trigger definitions and enabled mode,
function bodies, event triggers, cron jobs, schema audit log) plus the day's usage Merkle root.
They do **not** name a family's audit head, so a checkpoint cannot by itself prove where a
family chain stood; the pin does that. The usage root is stored beside the checkpoint but is not
inside the hash that covers it, and the verifier reports exactly that
(`WITNESS_USAGE_ROOT_UNBOUND`) instead of claiming it.

**A defect this work found and fixed.** `device_events.entry_hash` is `sha256(prev | event_id |
payload::text)`, but `device_events_chain` sorted *before* `device_events_consent`, so the hash
was taken over the payload as it arrived and the redaction trigger then removed `title`, `text`,
`big_text`, `sub_text` and `screen_text`. A redacted notification row could never be recomputed —
the chain did not attest the bytes that were stored. `20261214200000_w12_02f_chain_after_redaction.sql`
renames the redaction trigger to `device_events_apply_consent` so it fires first; `72_…` asserts a
redacted row recomputes. Rows written before that migration may still fail link 2, and the
verifier reports them: that is an accurate statement about data written by the buggy order, not a
reason to rewrite a chain.

**Verification.** `node --test tools/verify-family-chain.test.mjs` (ten tests over the honest
bundle and one tampered bundle per refusal code, built with real keys
by `tools/verify-chain-fixtures.mjs`); `supabase/tests/72_w12_02f_verification_bundle.sql`
(29 assertions: role symmetry, genesis, per-row recomputation, no ingress metadata, ordering,
truncation flag, empty household); `portal/test/audit-symmetry.test.mjs`; and the four new
`RT-ADV7-01`/`RT-ADV7-02`/`RT-ADV8-01`/`RT-ADV9-01` attacks, each proved able to fail by
`tools/test_redteam.py`.

**What this does not prove.** It does not prove a phone signed a batch when the phone's build
predates `sync_proof_id` stamping: proofs exist and the verifier says `PROOF_UNLINKED` rather
than pretending the counts prove absence. It does not reach the hosted server's own storage, so
a witness bucket that stopped being written is caught by the dead-man monitor (docs/16), not by
this verifier. And it cannot make quiet tampering impossible; it makes it loud, and it makes a
corroborated lie (a rewrite the parent has a pin for) impossible to sustain.

### 18.20 Split custody on the phone: a one-way latch, pinned parent keys, and two signatures (W12-02C)

`KB-W12-02B` put the registry, the co-signature checks and the prepared-action binding in
Postgres, `sign-policy` and the portal. None of that survives a compromised server: the phone
is the enforcement point, and this is the half that makes "two parents must agree" a fact the
server cannot undo.

**The latch and the keys live in SQLCipher.** `SplitCustodyStore` keeps `split_custody_latched`
and `pinned_parent_keys` as two `meta` rows in the SQLCipher store the `DatabaseKeyVault` key
opens — the same ciphertext the queue and the signed policy live in, and deliberately not in
`device.json` or a backup, so a restore cannot roll custody back (`BackupService.neverRestoredKeys`
refuses both names). `Application.onCreate` installs three lazy readers from it: `CustodyLatch`
(reads as latched when the store throws), `PinnedParentKeys` (an unreadable store answers no
keys, so no co-signature can verify), and `CustodyCommit` (where a verified policy's block is
written). `latch()` is provisioning's entry point: it writes once and refuses a second ceremony
with a different key list. Nothing anywhere writes `latched = false`.

**A policy is not accepted on one signature after the latch.** `PolicyAcceptance.apply` keeps
the server-signature and envelope order unchanged and then asks `custodyRefusal`: a custody
block it cannot parse is refused; a latched phone requires a parent co-signature over the exact
body canonical from a key in `pinned_parent_keys` — never a PEM that travelled with the
delivery; a body that says `split_custody.latched = false` is refused even when validly signed;
and a different key list is committed only after a signature by a key that was already pinned,
so a server-only rotation cannot happen. The latch itself is written only after hardening
accepts the policy (`commitCustody`), so a policy refused later does not leave the phone
latched against a body it never stored. `PolicyEnvelopeCheck.verify`/`verifyTagged` carry the
same `ParentCustodyCheck` for any other caller, and `PolicyApplier` records a
`POLICY_COSIGN_REJECTED` receipt and keeps the last-known-good policy when custody is the
reason. `PolicyApplier` reads `parent_cosignature` from `rpc_fetch_policy_v1`, which §17.13
already returns beside the server's signature.

**The second scheme is verified on the phone, not described.** `ParentCosignVerifier` checks
`ed25519` (raw 64-byte signature over the UTF-8 canonical) and `webauthn_es256` (`clientDataJSON`
type `webauthn.get`, challenge equal to `base64url(sha256(canonical))`, `rpIdHash` equal to the
pinned `rp_id`, UP and UV both set, ECDSA-P256 over `authenticatorData || sha256(clientDataJSON)`
with DER or raw `r||s` accepted). `ClientDataJson` is a small strict parser rather than
`org.json`, so the JVM gate verifies the real bytes and a duplicated `challenge` key is refused.

**Unenrollment needs both halves and an anchored clock.**
`DeviceOwnerUnenroller.remoteAuthorizationError` keeps the command header and every binding
check, then asks `ParentUnenrollAuthorization` when the phone is latched: the parent signature
must verify over the prepared canonical (rebuilt from the v2 envelope's fields, or the exact
`prepared_canonical` when the authorization carries it, bound to the same command, device, key
and instant) against a pinned key. `unenrollRemote` reads `TrustedClock` from `PauseStore` and
refuses (`trusted_clock_unavailable`) when it is not anchored, because an unanchored clock
cannot judge `expires_at`. Any refusal returns `invalid_parent_cosignature` or
`trusted_clock_unavailable` with `authorized = false` and leaves every Device Owner restriction
in place.

**The prepared canonical travels with the command.** A v2 envelope normalises `expires_at`
to milliseconds while the parent signs the microsecond-rendered canonical from
`rpc_prepare_unenroll_v1`, so the phone cannot rebuild those bytes from the envelope's fields.
`sign-policy` now returns the exact `prepared_canonical` it verified the parent's signature
over; `unenrollAuthorization` carries it inside the command's `authorization` object; the queue
payload's `sha256` is the prepared canonical's digest (the same digest the co-signature's
challenge names) while `authorization.sha256` stays the tagged-envelope hash the queue RPC
checks; and the phone verifies the carried canonical names the same command, device, key,
fingerprint, revision and expiry instant before checking the second signature over it. A
co-signed offboarding therefore reaches the device rather than being refused as unrebuildable
bytes, and any mismatch is still `invalid_parent_cosignature` with Device Owner retained.

**Verification:** `ParentCosignVerifierTest` (server-only bypass attempts, wrong challenge,
wrong rpId, missing UP/UV, key and scheme mismatch, real WebAuthn assertion),
`SplitCustodyStoreTest` (one-way latch, signed first latch, rotation authorised only by an
existing key, unreadable store), `PolicyCosignVerificationTest` (missing, forged and
unpinned-key signatures, unlatch refusal, key rotation, hardening refusal), and
`DeviceOwnerUnenrollerCosignTest` (latched and unlatched v1 and v2, other-command signatures,
unanchored clock, anchored expiry, exact prepared canonical). The existing `PolicyAcceptanceTest`,
`PolicyApplierTest`, `SneakernetPolicyTest` and `DeviceOwnerUnenrollerTest` keep passing for
unlatched devices. `./tools/check-android.sh` is the gate.

### 18.21 The phone's own updater pinned by its parents (W12-02D)

A Device Owner installs on a family's behalf, so the repository signature answers *the
maintainer's release key produced these bytes* and never *this family agreed to run them*.
When a household splits custody, `device_owner.auto_update.release_gate` is the missing
statement: one `parent_pinned` archive named by `allowed_apk_sha256`,
`allowed_version_code` and `allowed_signer_sha256`, with an `expires_at` deadline, inside
the policy the parents co-signed. The phone fails closed on a gate it cannot read, refuses
to go backwards even if a pin names an older version, and refuses a pin whose signer is not
the compiled allowlist or whose expiry is compared against an unanchored clock. Without a pin
a latched phone records `AWAITING_PARENT_PIN` and waits rather than burning its two-strike
retry budget; after download it re-hashes the file and re-reads the archive's signing
certificates before the install session commits. `MY_PACKAGE_REPLACED` and every sync
heartbeat report `UNAPPROVED_BINARY_DETECTED` when the running APK is not the pinned one.
The portal `/updates` page writes the pin through the 2-of-2 co-sign flow, and the
production F-Droid watcher refuses local trees and requires clean-CI release evidence.

**Verification:** `SelfUpdateReleaseGateTest` (the 14-case matrix), `SelfUpdatePinParseTest`,
`SelfUpdateGateNoticeTest`, `PolicyAcceptanceTest`, pgTAP `72`, and
`portal/test/updates-release-gate.test.mjs`. `python3 -m unittest deploy/test_fdroid_watcher.py`
covers the production lockout and evidence gate.
