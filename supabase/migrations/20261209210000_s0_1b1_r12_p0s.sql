-- S0-1 Stage 2 — KB-S0-1B1: the Round-12 Postgres P0s, one sneakernet door, one deletion.
--
-- Five findings, one migration, because four of them are about the same mistake in different
-- places: a rule that exists in prose and not in the schema.
--
--   §1 `R12-PG-01` + `R8-03` — `rpc_import_sneakernet_events_v1` took a device id on a
--      member's word. Any member (a viewer included), any device in any state, no proof of
--      what carried the batch, no audit entry, and it stamped `devices.last_seen_at` — so a
--      parent carrying a file in made an offline phone look online and silenced the
--      `DEVICE_SILENT` alert that exists to notice a phone has gone quiet. Now: `FOR SHARE`
--      on the device row (the same lock the sync path takes), an active device in a family
--      that is not being deleted, an owner or parent, a proof record bound to the device's
--      registered key fingerprint and to the batch, an audit entry, and a separate
--      `devices.last_sneakernet_import_at`. `last_seen_at` is restored untouched.
--
--      What Postgres can and cannot prove here, stated plainly because the audit finding
--      says "K_device-signed": PostgreSQL has no Ed25519 verifier, and this repository has
--      said so since 20261201130000. The database therefore binds the proof instead of
--      pretending to check a signature: the fingerprint must be the device's own, the
--      event count must match the batch, the batch is hashed here rather than taken from
--      the caller, and the whole record is immutable (`device_sync_proofs` denies update).
--      A phone-emitted signature travels in `proof_signature` and is verified by whoever
--      holds the device's public key — the portal, which can (`node:crypto`), not SQL.
--
--   §2 `R12-PG-02` — three host secrets sat in `pg_db_role_setting` as `app.*` GUCs. Any
--      role that can read that catalogue could read the receipt HMAC key; any session
--      could shadow it with `set app.…`. They move into one `REVOKE ALL` table read only
--      by definer helpers, and the settings are dropped from this database.
--
--   §3 `R12-PG-03` — the storage breaker *deleted whole archived rows* at 85% and 95%. The
--      archive is the evidence that "kept for 7 days" was true; a maintenance job that
--      erases it to save space is the attack it is meant to survive. The breaker now sheds
--      only `event_embeddings` — isolated, regenerable, derived — and never mutates the
--      archive. One compromised phone could also exhaust cross-tenant storage by posting
--      unbounded `comms_metadata` and `enforcement_decisions`; both get a per-device hourly
--      budget, the same shape the event ingest has had since §19.4.
--
--   §4 `R12-PG-04` + `R9-SM-04` — one owner could end a household instantly: phones revoked
--      in the same statement, the audit chain and the family gone within five minutes, no
--      cooling-off, no second parent, no way to say "I did not mean that". Now the deletion
--      is a 72-hour notice anchored to a transparency-log timestamp when one is supplied,
--      needing a second parent's recorded approval when the household has two, cancellable
--      by the owner until it runs, and the archive guard that authorises the purge is the
--      `ENABLE ALWAYS` `guard_tenant_delete()` rather than the older audit-only trigger.
--
--   §5 `R12-A8-04` — the comms table accepted a family-wide, guessable salt label, had no
--      way to keep a crisis helpline out of a child's metadata, and consent for it could
--      never be withdrawn. Now the label is per device and registered once, rows the phone
--      marks as a crisis helpline are refused (and counted rather than stored), a helpline
--      number cannot hide in `meta`, and the child can revoke `comms` while every other
--      category stays enable-only — the asymmetry is the point: losing a permission is not
--      a consent withdrawal, but a child's decision about call metadata is.
--
-- Rebuilt rather than retyped: `job_storage_circuit_breaker_v1`, `process_family_deletion_v1`,
-- `job_process_deletions_v1`, `rpc_record_consent_v1` and `pd_attestation_level` are copied
-- from their newest live definitions in this chain (20261209190000, 20261208091000,
-- 20261209203000 [KB-S0-1A3], 20261207090000) plus the change this file is for. Hand-copying
-- an older body once silently reverted a guard; every body below is the latest one.
begin;

-- ---------------------------------------------------------------------------
-- §1  The sneakernet door (R12-PG-01 / R8-03)
-- ---------------------------------------------------------------------------
-- Two columns and one proof table extension first, so the function below can write them.
--
-- `last_sneakernet_import_at` is a separate fact from `last_seen_at` on purpose. The phone
-- being *seen* means its own session reached the server; a bundle being imported means
-- somebody else carried its file in, which says nothing about whether the phone is alive.
-- Folding them together is what made an offline phone look healthy.
alter table public.devices
  add column if not exists last_sneakernet_import_at timestamptz;

comment on column public.devices.last_sneakernet_import_at is
  'When a parent last imported a bundle carried off this phone. Deliberately separate from last_seen_at: a file carried in is not the phone checking in.';

-- The proof row the sync path already keeps, extended so a sneakernet batch leaves the same
-- kind of evidence: what the device's key fingerprint was, and the phone's signature over
-- the batch when it emitted one.
alter table public.device_sync_proofs
  add column if not exists key_fingerprint text,
  add column if not exists proof_signature text,
  add column if not exists proof_kind text not null default 'sync';

do $$
begin
  if not exists (
    select 1 from pg_constraint
    where conrelid = 'public.device_sync_proofs'::regclass
      and conname = 'device_sync_proofs_proof_kind_check'
  ) then
    alter table public.device_sync_proofs
      add constraint device_sync_proofs_proof_kind_check
      check (proof_kind in ('sync', 'sneakernet'));
  end if;

  if not exists (
    select 1 from pg_constraint
    where conrelid = 'public.device_sync_proofs'::regclass
      and conname = 'device_sync_proofs_signature_length'
  ) then
    alter table public.device_sync_proofs
      add constraint device_sync_proofs_signature_length
      check (proof_signature is null or length(proof_signature) between 16 and 512);
  end if;
end $$;

comment on column public.device_sync_proofs.proof_kind is
  'sync = the phone''s own upload reached the server; sneakernet = a parent carried the same queue in. Both are evidence; neither is a trust decision.';

create or replace function public.rpc_import_sneakernet_events_v1(
  p_device uuid,
  p_batch jsonb,
  p_proof jsonb default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_state text;
  v_device_key text;
  v_family_state text;
  v_previous_seen timestamptz;
  v_count int;
  v_batch_sha text;
  v_signature text;
  v_fingerprint text;
  v_proof_id uuid;
  v_result jsonb;
begin
  if (select auth.uid()) is null then
    raise exception using errcode = 'PT401', message = 'UNAUTHENTICATED';
  end if;

  -- FOR SHARE, exactly as the sync path locks it: a phone being unenrolled or revoked while
  -- a bundle for it is importing waits, instead of the two statements racing to a state
  -- where the batch was accepted for a device that is no longer active.
  select d.family_id, d.enrollment_state, d.key_fingerprint, d.last_seen_at, f.deletion_state
    into v_family, v_state, v_device_key, v_previous_seen, v_family_state
  from public.devices d
  join public.families f on f.id = d.family_id
  where d.id = p_device
  for share of d;

  -- A family this account is not in is refused as missing, so the function cannot be used
  -- to discover which device ids exist.
  if v_family is null or not public.is_family_member(v_family) then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  -- A viewer may read the diary; only the two roles that run the household may write into
  -- it by hand. This is the difference the audit found: `is_family_member` admitted
  -- everybody.
  perform public.require_family_role(v_family, array['owner', 'parent']);

  if v_state <> 'active' then
    raise exception using errcode = 'PT403', message = 'DEVICE_NOT_ACTIVE',
      detail = format('the phone is %s, so its queue cannot be imported', v_state);
  end if;

  if v_family_state <> 'active' then
    raise exception using errcode = 'PT409', message = 'FAMILY_NOT_ACTIVE',
      detail = 'this family is scheduled for deletion and accepts no new records';
  end if;

  if jsonb_typeof(p_batch) is distinct from 'array' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'batch must be an array';
  end if;

  -- The proof is required. It is not a signature check (see the header): it is the binding
  -- between this batch, the device whose key it claims, and the file a parent carried in.
  if p_proof is null or jsonb_typeof(p_proof) is distinct from 'object' then
    raise exception using errcode = 'PT400', message = 'PROOF_REQUIRED',
      detail = 'a bundle import must carry the proof record the bundle was carried with';
  end if;

  v_count := jsonb_array_length(p_batch);

  v_fingerprint := nullif(btrim(coalesce(p_proof ->> 'device_key_fingerprint', '')), '');
  if v_fingerprint is null or v_fingerprint <> v_device_key then
    raise exception using errcode = 'PT403', message = 'DEVICE_PROOF_MISMATCH',
      detail = 'the proof names a key fingerprint that is not this phone''s';
  end if;

  if p_proof ->> 'event_count' is not null
     and p_proof ->> 'event_count' !~ '^[0-9]{1,9}$'
     or p_proof ->> 'envelope_version' is not null
     and p_proof ->> 'envelope_version' !~ '^[0-9]{1,4}$'
     or nullif(p_proof ->> 'local_seq_from', '') is not null
     and p_proof ->> 'local_seq_from' !~ '^[0-9]{1,18}$'
     or nullif(p_proof ->> 'local_seq_to', '') is not null
     and p_proof ->> 'local_seq_to' !~ '^[0-9]{1,18}$' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'proof numeric fields are out of range';
  end if;

  if coalesce((p_proof ->> 'event_count')::integer, -1) <> v_count then
    raise exception using errcode = 'PT400', message = 'PROOF_MISMATCH',
      detail = format('the proof claims %s events; the batch has %s',
                      coalesce(p_proof ->> 'event_count', 'nothing'), v_count);
  end if;

  -- Hashed here, never taken from the caller: whatever the portal believed it carried, the
  -- row records the hash of the bytes that were actually stored.
  v_batch_sha := encode(extensions.digest(coalesce(p_batch, '[]'::jsonb)::text, 'sha256'), 'hex');

  v_signature := nullif(p_proof ->> 'signature', '');
  if v_signature is not null and length(v_signature) > 512 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'proof signature is at most 512 characters';
  end if;

  insert into public.device_sync_proofs (
    family_id, device_id, batch_sha256, envelope_version, local_seq_from, local_seq_to,
    event_count, key_fingerprint, proof_signature, proof_kind
  ) values (
    v_family, p_device, v_batch_sha,
    coalesce(
      case
        when p_proof ->> 'envelope_version' ~ '^[0-9]{1,4}$'
          then (p_proof ->> 'envelope_version')::smallint
        else null
      end,
      1
    ),
    case
      when p_proof ->> 'local_seq_from' ~ '^[0-9]{1,18}$'
        then (p_proof ->> 'local_seq_from')::bigint
      else null
    end,
    case
      when p_proof ->> 'local_seq_to' ~ '^[0-9]{1,18}$'
        then (p_proof ->> 'local_seq_to')::bigint
      else null
    end,
    v_count, v_fingerprint, v_signature, 'sneakernet'
  )
  on conflict (device_id, batch_sha256) do nothing
  returning id into v_proof_id;

  if v_proof_id is null then
    select p.id into v_proof_id
    from public.device_sync_proofs p
    where p.device_id = p_device and p.batch_sha256 = v_batch_sha;
  end if;

  v_result := public.ingest_events_for_device(p_device, p_batch);

  -- The core stamps `last_seen_at` because a phone's own upload is a sighting. This is not
  -- one, so the stamp is put back and the import gets its own timestamp instead — which is
  -- what keeps `DEVICE_SILENT` honest for a phone that has not been online for a week.
  update public.devices
     set last_seen_at = v_previous_seen,
         last_sneakernet_import_at = now()
   where id = p_device;

  perform public.append_audit(
    v_family, 'user', (select auth.uid()), 'SNEAKERNET_IMPORT', 'device', p_device,
    jsonb_build_object(
      'batch_sha256', v_batch_sha,
      'proof', v_proof_id,
      'events', v_count,
      'accepted', coalesce((v_result ->> 'accepted')::int, 0),
      'rejected', coalesce((v_result ->> 'rejected')::int, 0),
      'blocked', coalesce((v_result ->> 'blocked')::int, 0)));

  return v_result || jsonb_build_object(
    'batch_sha256', v_batch_sha,
    'proof', v_proof_id,
    'last_sneakernet_import_at', now());
end;
$$;

revoke all on function public.rpc_import_sneakernet_events_v1(uuid, jsonb, jsonb) from public, anon;
grant execute on function public.rpc_import_sneakernet_events_v1(uuid, jsonb, jsonb) to authenticated;

-- The two-argument shape is gone: a caller that omits the proof would otherwise keep the
-- unproven door open under another name.
drop function if exists public.rpc_import_sneakernet_events_v1(uuid, jsonb);

comment on function public.rpc_import_sneakernet_events_v1(uuid, jsonb, jsonb) is
  'Parent-side ingest of an encrypted sneakernet bundle: owner/parent only, active device, proof bound to the device key fingerprint, audited, and invisible to DEVICE_SILENT.';

-- ---------------------------------------------------------------------------
-- §2  The host secrets leave the GUC catalogue (R12-PG-02)
-- ---------------------------------------------------------------------------
-- `alter database … set app.deletion_receipt_key = '…'` put a secret where every role that
-- can read `pg_db_role_setting` could see it, and `current_setting('app.…')` reads whatever
-- the session last set — so a caller could shadow a key with one of its own choosing. One
-- table, revoked from every API role, read only inside definers.
create table if not exists public.host_secrets (
  name text primary key check (name in (
    'breakglass_kek', 'deletion_receipt_key', 'attestation_secret')),
  secret text not null check (length(secret) >= 32),
  created_at timestamptz not null default now(),
  rotated_at timestamptz
);

comment on table public.host_secrets is
  'Host-only key material (break-glass KEK, deletion receipt HMAC, attestation HMAC). No grants to any API role; read only by the definer helpers beside it. Replaces the app.* GUCs.';

revoke all on public.host_secrets from public, anon, authenticated;
alter table public.host_secrets enable row level security;

-- The old receipt key table held a real secret; it is carried across before it is dropped so
-- an environment that had one keeps verifying its own receipts.
do $$
begin
  if to_regclass('public.deletion_receipt_keys') is not null then
    insert into public.host_secrets (name, secret)
    select 'deletion_receipt_key', k.secret
    from public.deletion_receipt_keys k
    where k.key_id = 'host-hmac-sha256-v1'
    on conflict (name) do nothing;

    drop table public.deletion_receipt_keys;
  end if;
end $$;

-- Seeded here when absent, so a fresh database has working keys instead of two features that
-- fail closed on first use. Rotation is an owner write; nothing in the API can reach it.
insert into public.host_secrets (name, secret)
select v.name, encode(extensions.gen_random_bytes(32), 'hex')
from (values ('breakglass_kek'), ('deletion_receipt_key'), ('attestation_secret')) as v(name)
on conflict (name) do nothing;

-- One reader, three names. `p_required` is the difference between the two failure shapes the
-- callers need: a missing break-glass KEK must raise (a seed must never be stored in the
-- clear), while a missing attestation secret must return null (a token this database cannot
-- verify is "no attestation", not an enrollment failure).
create or replace function public.pd_host_secret(p_name text)
returns text
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_secret text;
begin
  select s.secret into v_secret from public.host_secrets s where s.name = p_name;
  return nullif(btrim(v_secret), '');
end;
$$;

revoke all on function public.pd_host_secret(text) from public, anon, authenticated;

create or replace function public.pd_breakglass_kek()
returns text
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_kek text := public.pd_host_secret('breakglass_kek');
begin
  if v_kek is null or length(v_kek) < 32 then
    raise exception using errcode = 'PT500', message = 'BREAKGLASS_KEK_MISSING',
      detail = 'no break-glass KEK is configured on this database (public.host_secrets)';
  end if;
  return v_kek;
end;
$$;

revoke all on function public.pd_breakglass_kek() from public, anon, authenticated;

create or replace function public.pd_deletion_receipt_key()
returns text
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_key text := public.pd_host_secret('deletion_receipt_key');
begin
  if v_key is null or length(v_key) < 32 then
    raise exception using errcode = 'PT500', message = 'DELETION_KEY_MISSING',
      detail = 'no deletion receipt key is configured on this database (public.host_secrets)';
  end if;
  return v_key;
end;
$$;

revoke all on function public.pd_deletion_receipt_key() from public, anon, authenticated;

-- The attestation verifier, rebuilt from its live definition with one line changed: the
-- secret comes from the table, and a missing secret is still "no attestation".
create or replace function public.pd_attestation_level(p_token text)
returns text
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_secret text := public.pd_host_secret('attestation_secret');
  v_parts text[];
  v_actual bytea;
  v_expected bytea;
  v_payload jsonb;
  v_level text;
begin
  if p_token is null or length(p_token) = 0 then
    return null;
  end if;
  -- A token is ~300 bytes. Anything far larger is not one, and must not be hashed.
  if length(p_token) > 4096 then
    return null;
  end if;
  if v_secret is null then
    -- No secret configured: a token exists that this database cannot verify.
    return null;
  end if;

  v_parts := string_to_array(p_token, '.');
  if coalesce(array_length(v_parts, 1), 0) <> 3 or v_parts[1] <> 'pda1' then
    return null;
  end if;

  v_expected := extensions.hmac(
    convert_to(v_parts[1] || '.' || v_parts[2], 'utf8'),
    convert_to(v_secret, 'utf8'),
    'sha256'
  );
  v_actual := public.pd_b64url_decode(v_parts[3]);
  if v_actual is null or v_actual <> v_expected then
    return null;
  end if;

  v_payload := convert_from(public.pd_b64url_decode(v_parts[2]), 'utf8')::jsonb;

  if coalesce((v_payload ->> 'exp')::numeric, 0) <= extract(epoch from now()) then
    return null;
  end if;
  -- The verdict names the package it attested. A token for another app is not this
  -- server's token, however well it verifies.
  if coalesce(v_payload ->> 'app', '') <> 'com.jeffers.phonediary' then
    return null;
  end if;

  v_level := v_payload ->> 'lvl';
  return case when v_level in ('strongbox', 'tee', 'software') then v_level else 'unknown' end;
exception
  when others then
    -- Any decoding failure is "no attestation", never a failed enrollment.
    return null;
end;
$$;

revoke all on function public.pd_attestation_level(text) from public, anon, authenticated;

-- And the settings themselves go. Both spellings matter: a database-level setting and a
-- role-level one are separate rows of `pg_db_role_setting`, and the audit named the table.
do $$
declare
  v_db text := current_database();
  r record;
begin
  begin
    execute format('alter database %I reset app.breakglass_kek', v_db);
  exception when others then
    raise warning 'could not reset app.breakglass_kek on %: %', v_db, sqlerrm;
  end;
  begin
    execute format('alter database %I reset app.deletion_receipt_key', v_db);
  exception when others then
    raise warning 'could not reset app.deletion_receipt_key on %: %', v_db, sqlerrm;
  end;
  begin
    execute format('alter database %I reset app.attestation_secret', v_db);
  exception when others then
    raise warning 'could not reset app.attestation_secret on %: %', v_db, sqlerrm;
  end;

  -- Role-level settings of the same names.
  for r in
    select distinct rolname
    from pg_db_role_setting s
    join pg_roles ro on ro.oid = s.setrole
    where s.setconfig::text like '%app.%'
  loop
    begin
      execute format('alter role %I reset app.breakglass_kek', r.rolname);
      execute format('alter role %I reset app.deletion_receipt_key', r.rolname);
      execute format('alter role %I reset app.attestation_secret', r.rolname);
    exception when others then
      raise warning 'could not reset host-secret settings on role %: %', r.rolname, sqlerrm;
    end;
  end loop;
end $$;

-- ---------------------------------------------------------------------------
-- §3  The breaker stops eating the archive, and the new tables get budgets (R12-PG-03)
-- ---------------------------------------------------------------------------
-- Rebuilt from the live definition in 20261209190000 (§12) minus every statement that
-- deleted or updated `archived_device_events`. What is left is the only thing that was ever
-- safe to shed: `event_embeddings`, which is derived, isolated, and regenerable by the
-- embedding job. The archive itself is now immutable to maintenance as well as to clients.
--
-- The trade is stated where an operator will look for it: a database that cannot shrink can
-- reach its ceiling, and the answer to that is a larger plan or an export, never a
-- maintenance job that quietly deletes the evidence the product's promises rest on.
CREATE OR REPLACE FUNCTION public.job_storage_circuit_breaker_v1(p_bytes bigint DEFAULT NULL::bigint)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'pg_temp'
AS $function$
declare
  v_budget bigint := coalesce(nullif(current_setting('app.storage_budget_bytes', true), '')::bigint, 524288000);
  v_shed_days int := coalesce(nullif(current_setting('app.archive_shed_days', true), '')::int, 90);
  v_critical_days int := coalesce(nullif(current_setting('app.archive_critical_days', true), '')::int, 30);
  v_bytes bigint;
  v_percent numeric;
  v_band text;
  v_shed int := 0;
  v_offloaded int := 0;
begin
  -- A 50 MB floor: a mistyped setting must not make the breaker believe a fresh database
  -- is full and start deleting history.
  v_budget := greatest(v_budget, 50 * 1024 * 1024);
  v_shed_days := greatest(7, least(v_shed_days, 3650));
  v_critical_days := greatest(1, least(v_critical_days, v_shed_days));

  -- The measured size is a parameter for one reason: a test has to prove each band
  -- without filling 500 MB, and a rule that cannot be tested at its boundary is a rule
  -- nobody knows the shape of. Scheduled runs pass null and measure the database.
  v_bytes := coalesce(p_bytes, pg_database_size(current_database()));
  v_percent := round(100.0 * v_bytes / v_budget, 2);
  v_band := case
              when v_percent >= 95 then 'critical'
              when v_percent >= 85 then 'high'
              when v_percent >= 75 then 'warn'
              else 'ok'
            end;

  if v_band = 'ok' then
    perform public.resolve_ops_alert('STORAGE_PRESSURE');
    return jsonb_build_object(
      'bytes', v_bytes, 'budget_bytes', v_budget, 'percent', v_percent, 'band', v_band,
      'shed_embeddings', 0, 'offloaded_live', 0, 'archive_mutated', false);
  end if;

  perform public.raise_ops_alert(
    'STORAGE_PRESSURE',
    case when v_band = 'critical' then 'critical' else 'warning' end,
    'STORAGE_PRESSURE',
    jsonb_build_object(
      'bytes', v_bytes,
      'budget_bytes', v_budget,
      'percent', v_percent,
      'band', v_band,
      'embedding_shed_days', case when v_band = 'critical' then v_critical_days else v_shed_days end));

  -- 85%: vectors on live events whose retention window has already closed. Those rows are
  -- the next thing the retention job moves, so the vector is both the largest per-row cost
  -- and the only part of it that is derived from something we keep. Bounded and oldest
  -- first: a single unbounded delete on a database that is already at its limit is how a
  -- maintenance job becomes an outage.
  --
  -- `archived_device_events` is not in this statement, and must not be: its rows are the
  -- evidence that "kept for 7 days" was true, and a ceiling is not a reason to erase it.
  if v_percent >= 85 then
    with expendable as (
      select m.event_row_id
      from public.event_embeddings m
      join public.device_events e on e.id = m.event_row_id
      where e.retention_expires_at < now() - make_interval(days => v_shed_days)
      order by e.retention_expires_at
      limit 5000
    ), gone as (
      delete from public.event_embeddings m
       using expendable x
       where m.event_row_id = x.event_row_id
      returning m.event_row_id
    )
    select count(*) into v_shed from gone;
  end if;

  -- 95%: the same shed with a shorter horizon, and expired live events offloaded now rather
  -- than at the next retention tick. Neither touches `archived_device_events`.
  if v_percent >= 95 then
    with expendable as (
      select m.event_row_id
      from public.event_embeddings m
      join public.device_events e on e.id = m.event_row_id
      where e.retention_expires_at < now() - make_interval(days => v_critical_days)
      order by e.retention_expires_at
      limit 20000
    ), gone as (
      delete from public.event_embeddings m
       using expendable x
       where m.event_row_id = x.event_row_id
      returning m.event_row_id
    )
    select count(*) into v_shed from gone;

    v_offloaded := coalesce((public.job_offload_expired_v1(50000)) ->> 'offloaded', '0')::int;
  end if;

  return jsonb_build_object(
    'bytes', v_bytes,
    'budget_bytes', v_budget,
    'percent', v_percent,
    'band', v_band,
    'shed_embeddings', v_shed,
    'offloaded_live', v_offloaded,
    'archive_mutated', false);
end;
$function$;

revoke all on function public.job_storage_circuit_breaker_v1(bigint) from public, anon, authenticated;
grant execute on function public.job_storage_circuit_breaker_v1(bigint) to service_role;

comment on function public.job_storage_circuit_breaker_v1(bigint) is
  'Storage bands and alerts. Sheds only event_embeddings; archived_device_events is never updated or deleted here (R12-PG-03).';

-- Per-device hourly budgets for the two tables a phone can write in bulk. Same shape as the
-- event budget (§19.4): configured so a test can prove the refusal with two rows instead of
-- two thousand, and clamped so a bad setting cannot open the door or lock the phone out.
create or replace function public.rpc_report_comms_metadata_v1(
  p_rows jsonb,
  p_permission text default 'unavailable'
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_policy jsonb;
  v_required jsonb;
  v_consent boolean;
  v_row jsonb;
  v_kind text;
  v_direction text;
  v_occurred timestamptz;
  v_duration integer;
  v_peer text;
  v_key text;
  v_package text;
  v_meta jsonb;
  v_peer_class text;
  v_count int;
  v_accepted int := 0;
  v_duplicate int := 0;
  v_helpline int := 0;
  v_hourly int;
  v_recent int;
  v_device_salt text;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if jsonb_typeof(p_rows) is distinct from 'array' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'rows must be an array';
  end if;

  v_count := jsonb_array_length(p_rows);
  if v_count = 0 then
    return jsonb_build_object('accepted', 0, 'duplicate', 0, 'helpline_excluded', 0);
  end if;
  if v_count > 50 then
    raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE',
      detail = 'max 50 comms rows per batch';
  end if;

  select d.family_id, d.comms_salt_label into v_family, v_device_salt
  from public.devices d where d.id = v_device;

  -- §19.4's budget, applied here too: one compromised phone must not be able to exhaust the
  -- storage of every household on the instance.
  v_hourly := coalesce(nullif(current_setting('app.hourly_comms_budget', true), '')::int, 200);
  v_hourly := greatest(1, least(v_hourly, 100000));

  select count(*) into v_recent
  from public.comms_metadata
  where device_id = v_device
    and received_at > now() - interval '1 hour';

  if v_recent + v_count > v_hourly then
    raise exception using errcode = 'PT429', message = 'RATE_LIMITED',
      detail = format(
        'hourly comms budget of %s would be exceeded (%s already received this hour)',
        v_hourly, v_recent);
  end if;

  -- Key 1: the family's policy. Read from the device's latest revision, the same row the
  -- phone applies, so "the parent allowed it" means the same thing on both sides.
  select pr.body into v_policy
  from public.policy_revisions pr
  where pr.device_id = v_device
  order by pr.revision desc
  limit 1;

  if v_policy is null then
    raise exception using errcode = 'PT409', message = 'POLICY_REQUIRED',
      detail = 'no policy has been published for this phone';
  end if;

  v_required := coalesce(v_policy #> '{rules,collection,required}', '[]'::jsonb);
  if not (
    coalesce((v_policy #>> '{rules,comms,enabled}')::boolean, false)
    or v_required ? 'comms'
  ) then
    raise exception using errcode = 'PT403', message = 'POLICY_DENIES_CATEGORY',
      detail = 'the published policy does not collect comms metadata';
  end if;

  -- Key 2: the child's own consent, as the newest record for the category. `comms` is the
  -- one category a child can withdraw (§5), so the newest row is not always `enabled`.
  select c.enabled into v_consent
  from public.permission_consents c
  where c.device_id = v_device
    and c.category = 'comms'
  order by c.created_at desc
  limit 1;

  if v_consent is distinct from true then
    raise exception using errcode = 'PT409', message = 'CONSENT_REQUIRED',
      detail = 'the child has not consented to comms metadata';
  end if;

  -- Key 3: the phone's attestation that the OS permission is held.
  if coalesce(p_permission, '') <> 'granted' then
    raise exception using errcode = 'PT409', message = 'PERMISSION_REQUIRED',
      detail = format('the phone reports the runtime permission as %s', coalesce(nullif(p_permission, ''), 'unknown'));
  end if;

  -- Key 4 (§5): the label the phone hashed under must be this device's own. The old default
  -- was `family-v1`, a constant — the same input hashed to the same value in every household
  -- using it. A phone that registers its label (`rpc_register_comms_salt_v1`) is held to it
  -- exactly; a phone that has not registered yet is given a device-specific label here and
  -- recorded, so the constant is never what a row is filed under. What protects the hash is
  -- the salt in the phone's Keystore; the server can only refuse to accept the guessable
  -- family-wide name for it, and it does.
  if v_device_salt is null then
    v_device_salt := 'dev-' || substr(replace(v_device::text, '-', ''), 1, 16);
    update public.devices set comms_salt_label = v_device_salt where id = v_device;
  end if;

  for v_row in select value from jsonb_array_elements(p_rows) loop
    if jsonb_typeof(v_row) is distinct from 'object' then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'each row must be an object';
    end if;

    v_kind := v_row ->> 'kind';
    if v_kind is null or v_kind not in ('CALL_LIFECYCLE', 'SMS_METADATA', 'MEDIA_SESSION') then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('%s is not a comms kind', coalesce(v_kind, 'null'));
    end if;

    -- A crisis helpline is not a peer. The phone classifies the row before it hashes it —
    -- the only place a number can be recognised — and a row it marks is counted here and
    -- never stored. Counting rather than silently dropping keeps the exclusion visible.
    v_peer_class := coalesce(nullif(v_row ->> 'peer_class', ''), 'unknown');
    if v_peer_class not in ('person', 'unknown', 'crisis_helpline') then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('%s is not a peer class', v_peer_class);
    end if;
    if v_peer_class = 'crisis_helpline' then
      v_helpline := v_helpline + 1;
      continue;
    end if;

    v_direction := coalesce(nullif(v_row ->> 'direction', ''), 'unknown');
    if v_direction not in ('incoming', 'outgoing', 'missed', 'unknown') then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('%s is not a direction', v_direction);
    end if;

    begin
      v_occurred := (v_row ->> 'occurred_at')::timestamptz;
    exception when others then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'occurred_at must be an ISO timestamp';
    end;

    if v_occurred is null then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'occurred_at is required';
    end if;
    if v_occurred > now() + interval '5 minutes' then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'occurred_at cannot be in the future';
    end if;
    if v_occurred < now() - interval '30 days' then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'occurred_at is older than the 30-day backfill window';
    end if;

    v_duration := nullif(v_row ->> 'duration_seconds', '')::int;
    if v_duration is not null and (v_duration < 0 or v_duration > 86400) then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'duration_seconds is a length of time in seconds, 0..86400';
    end if;

    v_peer := lower(coalesce(v_row ->> 'peer_hash', ''));
    if v_peer !~ '^[0-9a-f]{64}$' then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'peer_hash must be 64 hex characters';
    end if;

    v_key := coalesce(nullif(v_row ->> 'peer_hash_key', ''), v_device_salt);
    if v_key <> v_device_salt then
      raise exception using errcode = 'PT409', message = 'SALT_NOT_REGISTERED',
        detail = 'peer_hash_key must be the salt label this device registered';
    end if;

    v_package := nullif(v_row ->> 'package_name', '');
    if v_package is not null and v_package !~ '^[A-Za-z0-9_.]{1,128}$' then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'package_name must be a package name';
    end if;
    if v_kind = 'MEDIA_SESSION' and v_package is null then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'a media session names the app it played in';
    end if;

    v_meta := coalesce(v_row -> 'meta', '{}'::jsonb);
    if jsonb_typeof(v_meta) is distinct from 'object' then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'meta must be an object';
    end if;

    insert into public.comms_metadata (
      family_id, device_id, kind, direction, occurred_at, duration_seconds,
      peer_hash, peer_hash_key, package_name, meta, peer_class, expires_at)
    values (
      v_family, v_device, v_kind, v_direction, v_occurred, v_duration,
      v_peer, v_key, v_package, v_meta, v_peer_class, now() + interval '90 days')
    on conflict (device_id, kind, occurred_at, peer_hash) do nothing;

    if found then
      v_accepted := v_accepted + 1;
    else
      v_duplicate := v_duplicate + 1;
    end if;
  end loop;

  return jsonb_build_object(
    'accepted', v_accepted,
    'duplicate', v_duplicate,
    'helpline_excluded', v_helpline);
end;
$$;

revoke all on function public.rpc_report_comms_metadata_v1(jsonb, text) from public, anon;
grant execute on function public.rpc_report_comms_metadata_v1(jsonb, text) to authenticated;

-- The enforcement ledger gets the same budget.
create or replace function public.rpc_report_enforcement_decisions_v1(p_rows jsonb)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_row jsonb;
  v_outcome text;
  v_reason text;
  v_rule text;
  v_source text;
  v_meta jsonb;
  v_count int;
  v_accepted int := 0;
  v_rejected int := 0;
  v_hourly int;
  v_recent int;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if jsonb_typeof(p_rows) is distinct from 'array' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'rows must be an array';
  end if;

  v_count := jsonb_array_length(p_rows);
  if v_count = 0 then
    return jsonb_build_object('accepted', 0, 'rejected', 0);
  end if;
  if v_count > 50 then
    raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE',
      detail = 'max 50 decisions per batch';
  end if;

  select family_id into v_family from public.devices d where d.id = v_device;

  v_hourly := coalesce(nullif(current_setting('app.hourly_enforcement_budget', true), '')::int, 200);
  v_hourly := greatest(1, least(v_hourly, 100000));

  select count(*) into v_recent
  from public.enforcement_decisions
  where device_id = v_device
    and decided_at > now() - interval '1 hour';

  if v_recent + v_count > v_hourly then
    raise exception using errcode = 'PT429', message = 'RATE_LIMITED',
      detail = format(
        'hourly enforcement budget of %s would be exceeded (%s already recorded this hour)',
        v_hourly, v_recent);
  end if;

  for v_row in select value from jsonb_array_elements(p_rows) loop
    if jsonb_typeof(v_row) is distinct from 'object' then
      v_rejected := v_rejected + 1;
      continue;
    end if;

    v_outcome := v_row ->> 'outcome';
    if v_outcome is null or v_outcome not in ('allowed', 'blocked', 'degraded') then
      v_rejected := v_rejected + 1;
      continue;
    end if;

    v_reason := nullif(v_row ->> 'reason_code', '');
    if v_reason is null or v_reason !~ '^.{1,64}$' then
      -- An outcome with no reason is the thing this table exists to prevent, so the row
      -- is refused rather than stored without one.
      v_rejected := v_rejected + 1;
      continue;
    end if;

    v_rule := nullif(v_row ->> 'rule_id', '');
    if v_rule is not null and v_rule !~ '^.{1,120}$' then
      v_rejected := v_rejected + 1;
      continue;
    end if;

    v_source := coalesce(nullif(v_row ->> 'source', ''), 'device');
    if v_source not in ('device', 'server') then
      v_rejected := v_rejected + 1;
      continue;
    end if;

    v_meta := coalesce(v_row -> 'metadata', '{}'::jsonb);
    if jsonb_typeof(v_meta) is distinct from 'object' or octet_length(v_meta::text) > 512 then
      v_rejected := v_rejected + 1;
      continue;
    end if;

    insert into public.enforcement_decisions (
      family_id, device_id, outcome, rule_id, reason_code, source, metadata)
    values (
      v_family, v_device, v_outcome, v_rule, v_reason, v_source, v_meta);
    v_accepted := v_accepted + 1;
  end loop;

  return jsonb_build_object('accepted', v_accepted, 'rejected', v_rejected);
end;
$$;

revoke all on function public.rpc_report_enforcement_decisions_v1(jsonb) from public, anon;
grant execute on function public.rpc_report_enforcement_decisions_v1(jsonb) to authenticated;

-- ---------------------------------------------------------------------------
-- §4  A household ends in 72 hours, with two parents, or not at all (R12-PG-04 / R9-SM-04)
-- ---------------------------------------------------------------------------
-- The columns the notice needs. `execute_after` is the deadline; `required_approvals` is
-- decided at request time from who the household contains, so a co-parenting family cannot
-- be ended by one of its two parents and a single-parent family is not locked out by a
-- second signature that will never exist.
alter table public.deletion_jobs
  add column if not exists execute_after timestamptz,
  add column if not exists cancelled_at timestamptz,
  add column if not exists cancelled_by uuid references public.users(id) on delete set null,
  add column if not exists intent_sha256 text,
  add column if not exists required_approvals smallint not null default 1,
  add column if not exists rekor jsonb not null default '{}'::jsonb;

do $$
begin
  if exists (
    select 1 from pg_constraint
    where conrelid = 'public.deletion_jobs'::regclass
      and conname = 'deletion_jobs_state_check'
      and pg_get_constraintdef(oid) not like '%cancelled%'
  ) then
    alter table public.deletion_jobs drop constraint deletion_jobs_state_check;
  end if;

  if not exists (
    select 1 from pg_constraint
    where conrelid = 'public.deletion_jobs'::regclass
      and conname = 'deletion_jobs_state_check'
  ) then
    alter table public.deletion_jobs
      add constraint deletion_jobs_state_check
      check (state in ('queued', 'running', 'done', 'failed', 'cancelled'));
  end if;

  if not exists (
    select 1 from pg_constraint
    where conrelid = 'public.deletion_jobs'::regclass
      and conname = 'deletion_jobs_required_approvals_check'
  ) then
    alter table public.deletion_jobs
      add constraint deletion_jobs_required_approvals_check
      check (required_approvals between 1 and 2);
  end if;
end $$;

-- pd-backfill: existing deletion_jobs rows receive requested_at plus 72 hours before execute_after becomes required
-- A job queued before this migration gets the notice it never had.
update public.deletion_jobs
   set execute_after = requested_at + interval '72 hours'
 where execute_after is null;

-- pd-backfill: every existing row was filled from requested_at before execute_after became required.
alter table public.deletion_jobs
  alter column execute_after set not null,
  alter column execute_after set default (now() + interval '72 hours');

create index if not exists deletion_jobs_due
  on public.deletion_jobs (execute_after) where state = 'queued';

comment on column public.deletion_jobs.execute_after is
  'The earliest instant the purge may run: 72 hours after the request, measured from the transparency-log anchor when one was supplied.';

-- One row per parent who approved. The uniqueness is the rule: a second approval from the
-- same person is not a second signature, however many times the button is pressed.
create table if not exists public.deletion_approvals (
  id uuid primary key default gen_random_uuid(),
  job_id uuid not null references public.deletion_jobs(id) on delete cascade,
  approved_by uuid not null references public.users(id) on delete cascade,
  role text not null check (role in ('owner', 'parent')),
  key_fingerprint text,
  signature text check (signature is null or length(signature) between 16 and 512),
  intent_sha256 text not null check (intent_sha256 ~ '^[0-9a-f]{64}$'),
  approved_at timestamptz not null default now(),
  unique (job_id, approved_by)
);

comment on table public.deletion_approvals is
  'Each parent''s recorded approval of a pending family deletion, bound to the hashed intent (family, deadline, receipt code). K_parent signatures are stored and verified by the portal; SQL cannot check Ed25519.';

revoke all on public.deletion_approvals from public, anon, authenticated;
alter table public.deletion_approvals enable row level security;

-- The deadline helper. An anchor can only push the clock *later* than the request: a server
-- that wanted to shorten the notice could otherwise supply an older integrated time.
create or replace function public.pd_deletion_execute_after(
  p_requested_at timestamptz,
  p_rekor jsonb
)
returns timestamptz
language plpgsql
immutable
set search_path = public, pg_temp
as $$
declare
  v_anchor timestamptz;
begin
  if p_rekor is null or jsonb_typeof(p_rekor) is distinct from 'object' then
    return p_requested_at + interval '72 hours';
  end if;

  begin
    v_anchor := to_timestamp(nullif(p_rekor ->> 'integrated_time', '')::numeric);
  exception when others then
    v_anchor := null;
  end;

  if v_anchor is null then
    return p_requested_at + interval '72 hours';
  end if;

  return greatest(v_anchor, p_requested_at) + interval '72 hours';
end;
$$;

revoke all on function public.pd_deletion_execute_after(timestamptz, jsonb) from public, anon, authenticated;

-- How many signatures a deletion needs.
--
-- The plan's rule is "2-of-2 K_parent co-sign when latched", and the latch is already
-- defined in the stage-2 state-machine migration (two distinct active custody keys). When
-- that function is present it decides; when this migration is applied without it, the
-- household's own shape stands in — two or more active parents means two signatures, because
-- the rule exists to stop one of them ending a household the other still lives in. Checked
-- with `to_regprocedure` rather than assumed, so this file is correct on either tree.
create or replace function public.pd_deletion_required_approvals(p_family uuid)
returns smallint
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_latched boolean := false;
  v_parents integer := 0;
begin
  if to_regprocedure('public.pd_family_latched(uuid)') is not null then
    execute 'select public.pd_family_latched($1)' into v_latched using p_family;
  end if;

  if v_latched then
    return 2::smallint;
  end if;

  select count(*) into v_parents
  from public.family_memberships m
  where m.family_id = p_family
    and m.status = 'active'
    and m.role in ('owner', 'parent')
    and (m.expires_at is null or m.expires_at > now());

  return case when v_parents >= 2 then 2::smallint else 1::smallint end;
end;
$$;

revoke all on function public.pd_deletion_required_approvals(uuid) from public, anon, authenticated;

create or replace function public.rpc_request_family_deletion_v1(
  p_family uuid,
  p_confirm_name text,
  p_rekor jsonb default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid;
  v_family public.families;
  v_job public.deletion_jobs;
  v_code text;
  v_execute timestamptz;
  v_required smallint := 1;
  v_intent text;
  v_approvals integer := 0;
begin
  v_user := public.ensure_user();

  -- Owner only: the same rule §13.7 states for ownership change, because this is the one
  -- action that cannot be undone by another parent. It is now also undoable by the owner
  -- for 72 hours, which is the difference between a mistake and an erasure.
  perform public.require_family_role(p_family, array['owner']);

  select * into v_family from public.families where id = p_family for update;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  if v_family.deletion_state = 'deleted' then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'family already deleted';
  end if;

  if not public.pd_deletion_name_matches(p_confirm_name, v_family.name) then
    raise exception using errcode = 'PT400', message = 'CONFIRMATION_MISMATCH',
      detail = 'the typed name does not match the family name';
  end if;

  -- Checked before anything is marked: a host without the receipt key must refuse the
  -- request, not queue a deletion it will later be unable to sign.
  perform public.pd_deletion_receipt_key();

  -- Asking twice is the same ask, not two jobs.
  select * into v_job
  from public.deletion_jobs
  where family_id = p_family and state in ('queued', 'running')
  order by requested_at desc
  limit 1;

  if found then
    select count(*) into v_approvals from public.deletion_approvals a where a.job_id = v_job.id;
    return jsonb_build_object(
      'job', v_job.id,
      'state', v_job.state,
      'receipt_code', v_job.receipt_code,
      'execute_after', v_job.execute_after,
      'required_approvals', v_job.required_approvals,
      'approvals', v_approvals,
      'already_requested', true);
  end if;

  -- How many parents the household has decides whether this needs a second signature. The
  -- rule is about the household, not the request: a family that will still have two parents
  -- living in it tomorrow must not be erased by one of them today.
  v_required := public.pd_deletion_required_approvals(p_family);

  v_code := encode(extensions.gen_random_bytes(32), 'hex');
  v_execute := public.pd_deletion_execute_after(now(), p_rekor);
  v_intent := encode(extensions.digest(
    'family-deletion-v1|' || p_family::text || '|' || v_execute::text || '|' || v_code,
    'sha256'), 'hex');

  insert into public.deletion_jobs (
    family_id, family_fingerprint, receipt_code, requested_by,
    execute_after, required_approvals, intent_sha256, rekor)
  values (
    p_family,
    encode(extensions.digest(p_family::text, 'sha256'), 'hex'),
    v_code,
    v_user,
    v_execute,
    v_required,
    v_intent,
    coalesce(p_rekor, '{}'::jsonb))
  returning * into v_job;

  -- The requester's own approval, recorded like any other so the count is one number rather
  -- than "the owner plus however many rows exist".
  insert into public.deletion_approvals (job_id, approved_by, role, intent_sha256)
  values (v_job.id, v_user, 'owner', v_intent);

  update public.families
     set deletion_state = 'pending_deletion'
   where id = p_family;

  -- Nothing is revoked here. The phones keep working — and keep recording — until the purge
  -- actually runs; a parent who cancels inside the notice finds the household exactly as it
  -- was, instead of one whose phones have already stopped and cannot be told to start again.
  perform public.append_audit(
    p_family, 'user', v_user, 'FAMILY_DELETION_REQUESTED', 'family', p_family,
    jsonb_build_object(
      'job', v_job.id,
      'execute_after', v_execute,
      'required_approvals', v_required,
      'anchor', case when p_rekor is null or jsonb_typeof(p_rekor) is distinct from 'object'
                     then 'request-time' else 'rekor' end));

  return jsonb_build_object(
    'job', v_job.id,
    'state', v_job.state,
    'receipt_code', v_job.receipt_code,
    'execute_after', v_execute,
    'required_approvals', v_required,
    'approvals', 1,
    'already_requested', false);
end;
$$;

revoke all on function public.rpc_request_family_deletion_v1(uuid, text, jsonb) from public, anon;
grant execute on function public.rpc_request_family_deletion_v1(uuid, text, jsonb) to authenticated;

drop function if exists public.rpc_request_family_deletion_v1(uuid, text);

-- A co-parent's agreement. The signature is bound to the hashed intent — the exact family,
-- deadline and receipt code the request produced — so an approval cannot be moved to a
-- different deletion, and the portal verifies the Ed25519 signature over those bytes before
-- it ever calls this.
create or replace function public.rpc_approve_family_deletion_v1(
  p_family uuid,
  p_key_fingerprint text default null,
  p_signature text default null,
  p_intent_sha256 text default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid;
  v_role text;
  v_job public.deletion_jobs;
  v_approvals integer;
begin
  v_user := public.ensure_user();

  v_role := public.require_family_role(p_family, array['owner', 'parent']);

  select * into v_job
  from public.deletion_jobs
  where family_id = p_family and state = 'queued'
  order by requested_at desc
  limit 1;

  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND',
      detail = 'no deletion is waiting for approval in this family';
  end if;

  if p_intent_sha256 is not null and p_intent_sha256 <> v_job.intent_sha256 then
    raise exception using errcode = 'PT400', message = 'INTENT_MISMATCH',
      detail = 'the approval names a different deletion than the one in flight';
  end if;

  if p_key_fingerprint is not null and not exists (
    select 1 from public.family_parent_keys k
    where k.family_id = p_family
      and k.user_id = v_user
      and k.key_fingerprint = p_key_fingerprint
      and k.status = 'active'
  ) then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'that key fingerprint is not an active key of yours in this family';
  end if;

  begin
    insert into public.deletion_approvals (
      job_id, approved_by, role, key_fingerprint, signature, intent_sha256)
    values (v_job.id, v_user, v_role, p_key_fingerprint, p_signature, v_job.intent_sha256);
  exception
    when unique_violation then
      raise exception using errcode = 'PT409', message = 'ALREADY_APPROVED',
        detail = 'this account has already approved this deletion';
  end;

  select count(*) into v_approvals from public.deletion_approvals a where a.job_id = v_job.id;

  perform public.append_audit(
    p_family, 'user', v_user, 'FAMILY_DELETION_APPROVED', 'family', p_family,
    jsonb_build_object(
      'job', v_job.id,
      'approvals', v_approvals,
      'required_approvals', v_job.required_approvals,
      'key_bound', p_key_fingerprint is not null));

  return jsonb_build_object(
    'job', v_job.id,
    'approvals', v_approvals,
    'required_approvals', v_job.required_approvals,
    'ready', v_approvals >= v_job.required_approvals,
    'execute_after', v_job.execute_after);
end;
$$;

revoke all on function public.rpc_approve_family_deletion_v1(uuid, text, text, text) from public, anon;
grant execute on function public.rpc_approve_family_deletion_v1(uuid, text, text, text) to authenticated;

-- Taking it back. Only while it is still queued: once the purge has started, the rows it is
-- deleting are the rows a cancel would have to restore.
create or replace function public.rpc_cancel_family_deletion_v1(p_family uuid)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid;
  v_job public.deletion_jobs;
begin
  v_user := public.ensure_user();

  perform public.require_family_role(p_family, array['owner']);

  select * into v_job
  from public.deletion_jobs
  where family_id = p_family and state in ('queued', 'running', 'cancelled')
  order by requested_at desc
  limit 1
  for update;

  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND',
      detail = 'no deletion is pending for this family';
  end if;

  if v_job.state = 'cancelled' then
    return jsonb_build_object('job', v_job.id, 'state', 'cancelled', 'already_cancelled', true);
  end if;

  if v_job.state <> 'queued' then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'the deletion has already started and cannot be cancelled';
  end if;

  update public.deletion_jobs
     set state = 'cancelled', cancelled_at = now(), cancelled_by = v_user
   where id = v_job.id;

  update public.families
     set deletion_state = 'active'
   where id = p_family;

  perform public.append_audit(
    p_family, 'user', v_user, 'FAMILY_DELETION_CANCELLED', 'family', p_family,
    jsonb_build_object('job', v_job.id, 'execute_after', v_job.execute_after));

  return jsonb_build_object(
    'job', v_job.id,
    'state', 'cancelled',
    'already_cancelled', false);
end;
$$;

revoke all on function public.rpc_cancel_family_deletion_v1(uuid) from public, anon;
grant execute on function public.rpc_cancel_family_deletion_v1(uuid) to authenticated;

-- What the page needs to say. The count of approvals and the deadline are the two facts a
-- parent needs; neither was in the old reply. Readable by a parent as well as the owner: a
-- co-parent is the second signature a deletion may be waiting for, and a page that cannot
-- tell them that is a page that asks for a signature it never requested.
create or replace function public.rpc_family_deletion_status_v1(p_family uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_family public.families;
  v_job public.deletion_jobs;
  v_approvals integer := 0;
  v_role text;
begin
  v_role := public.require_family_role(p_family, array['owner', 'parent']);

  select * into v_family from public.families where id = p_family;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  select * into v_job
  from public.deletion_jobs
  where family_fingerprint = encode(extensions.digest(p_family::text, 'sha256'), 'hex')
  order by requested_at desc
  limit 1;

  if not found then
    return jsonb_build_object(
      'state', v_family.deletion_state, 'job', null, 'receipt_code', null,
      'requested_at', null, 'execute_after', null, 'approvals', 0,
      'required_approvals', 0, 'role', v_role);
  end if;

  select count(*) into v_approvals from public.deletion_approvals a where a.job_id = v_job.id;

  return jsonb_build_object(
    'state', v_family.deletion_state,
    'job', v_job.id,
    'job_state', v_job.state,
    'requested_at', v_job.requested_at,
    'execute_after', v_job.execute_after,
    'receipt_code', v_job.receipt_code,
    'approvals', v_approvals,
    'required_approvals', v_job.required_approvals,
    'rekor', v_job.rekor,
    'role', v_role);
end;
$$;

revoke all on function public.rpc_family_deletion_status_v1(uuid) from public, anon;
grant execute on function public.rpc_family_deletion_status_v1(uuid) to authenticated;

-- The purge. Rebuilt from the live definition in 20261209190000 (§13) with the two gates,
-- the revocation that used to happen at request time, and the evidence the receipt now
-- carries. Everything else — the counts, the chain head, the FK-safe order, the identity
-- removal — is unchanged.
CREATE OR REPLACE FUNCTION public.process_family_deletion_v1(p_job uuid)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'pg_temp'
AS $function$
declare
  v_job public.deletion_jobs;
  v_family public.families;
  v_key text;
  v_counts jsonb := '{}'::jsonb;
  v_table text;
  v_n integer;
  v_events integer;
  v_embeddings integer;
  v_identities integer;
  v_audit_entries integer;
  v_audit_head text;
  v_audit_broken integer;
  v_fingerprint text;
  v_payload jsonb;
  v_payload_text text;
  v_sha text;
  v_signature text;
  v_receipt uuid;
  v_device_users uuid[];
  v_approvals integer := 0;
  v_devices integer := 0;
  v_cancelled integer := 0;
begin
  select * into v_job from public.deletion_jobs where id = p_job for update;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND', detail = 'no such deletion job';
  end if;

  if v_job.state = 'done' then
    return jsonb_build_object('job', p_job, 'state', 'done', 'skipped', true);
  end if;

  if v_job.state = 'cancelled' then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'this deletion was cancelled';
  end if;

  if v_job.family_id is null then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'the family for this job is already gone';
  end if;

  -- The notice. A job invoked early is refused by name rather than by a silent no-op, so an
  -- operator who ran it by hand learns what the state actually is.
  if v_job.execute_after is not null and now() < v_job.execute_after then
    raise exception using errcode = 'PT409', message = 'COOLING_OFF',
      detail = format('this deletion may not run before %s', v_job.execute_after);
  end if;

  select count(*) into v_approvals from public.deletion_approvals a where a.job_id = p_job;
  if v_approvals < v_job.required_approvals then
    raise exception using errcode = 'PT409', message = 'APPROVAL_REQUIRED',
      detail = format('%s of %s approvals recorded',
                      v_approvals, v_job.required_approvals);
  end if;

  v_key := public.pd_deletion_receipt_key();

  select * into v_family from public.families where id = v_job.family_id for update;
  if not found then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'the family for this job no longer exists';
  end if;
  if v_family.deletion_state <> 'pending_deletion' then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'the family is not marked for deletion';
  end if;

  update public.deletion_jobs
     set state = 'running', started_at = coalesce(started_at, now())
   where id = p_job;

  -- Every phone stops now, and not before: this is the moment the household begins to
  -- disappear, so it is the moment a sync would land in a family that no longer exists.
  with revoked as (
    update public.devices
       set enrollment_state = 'revoked',
           revoked_at = now(),
           revoked_by = v_job.requested_by
     where family_id = v_family.id
       and enrollment_state <> 'revoked'
    returning 1
  )
  select count(*) into v_devices from revoked;

  with stranded as (
    update public.commands
       set state = 'cancelled'
     where family_id = v_family.id
       and state in ('queued', 'delivered')
    returning 1
  )
  select count(*) into v_cancelled from stranded;

  -- What is about to be removed, counted while it still exists.
  foreach v_table in array array[
    'devices', 'device_events', 'archived_device_events', 'family_memberships',
    'permission_consents', 'policies', 'policy_revisions', 'policy_acknowledgements',
    'commands', 'archived_commands', 'time_requests', 'usage_buckets', 'family_invites',
    'push_endpoints', 'restore_authorizations',
    'enrollment_sessions', 'device_attestations', 'device_breakglass_keys',
    'family_home', 'alerts', 'audit_log',
    'comms_metadata', 'context_snapshots', 'enforcement_decisions', 'daily_summaries',
    'device_sync_proofs', 'family_parent_keys'
  ] loop
    if to_regclass('public.' || v_table) is null then
      continue;
    end if;
    execute format('select count(*) from public.%I where family_id = $1', v_table)
      into v_n using v_family.id;
    v_counts := v_counts || jsonb_build_object(v_table, v_n);
  end loop;

  select count(*) into v_events from public.device_events where family_id = v_family.id;
  select count(*) into v_embeddings
  from public.event_embeddings m
  join public.device_events e on e.id = m.event_row_id
  where e.family_id = v_family.id;

  -- The chain, still intact at this instant.
  select count(*) into v_audit_entries from public.audit_log where family_id = v_family.id;
  select entry_hash into v_audit_head
  from public.audit_log
  where family_id = v_family.id
  order by created_at desc, id desc
  limit 1;
  v_audit_broken := coalesce((public.verify_audit_chain(v_family.id) ->> 'broken')::integer, 0);

  v_fingerprint := encode(extensions.digest(v_family.id::text, 'sha256'), 'hex');
  v_counts := v_counts || jsonb_build_object('event_embeddings', v_embeddings);

  -- v2: the receipt now states the notice it was given and who agreed, because "when" and
  -- "on whose word" are the questions a deletion receipt has to answer years later.
  v_payload := jsonb_build_object(
    'v', 2,
    'kind', 'family_deletion_receipt',
    'family_fingerprint', v_fingerprint,
    'intent_sha256', v_job.intent_sha256,
    'requested_at', v_job.requested_at,
    'execute_after', v_job.execute_after,
    'completed_at', now(),
    'approvals', v_approvals,
    'required_approvals', v_job.required_approvals,
    'rekor', v_job.rekor,
    'counts', v_counts,
    'audit', jsonb_build_object(
      'entries', v_audit_entries,
      'head', coalesce(v_audit_head, repeat('0', 64)),
      'broken', v_audit_broken),
    'key_id', 'host-hmac-sha256-v1');

  v_payload_text := v_payload::text;
  v_sha := encode(extensions.digest(v_payload_text, 'sha256'), 'hex');
  v_signature := encode(extensions.hmac(v_payload_text, v_key, 'sha256'), 'hex');

  insert into public.deletion_receipts (
    job_id, code, family_fingerprint, completed_at, payload, payload_sha256, signature)
  values (
    p_job, v_job.receipt_code, v_fingerprint, now(), v_payload_text, v_sha, v_signature)
  returning id into v_receipt;

  select coalesce(array_agg(distinct d.user_id), '{}'::uuid[])
    into v_device_users
  from public.devices d
  where d.family_id = v_family.id and d.user_id is not null;

  -- The one transaction-local marker the tenant guards honour.
  perform set_config('app.family_deletion', v_family.id::text, true);

  delete from public.audit_log where family_id = v_family.id;
  delete from public.family_chain where family_id = v_family.id;

  -- FK-safe order. `archived_device_events` and `archived_commands` were created
  -- `like device_events including all`, and `LIKE` does not copy foreign keys, so no cascade
  -- reaches them; without these lines the oldest rows of the diary would survive.
  delete from public.archived_device_events where family_id = v_family.id;
  delete from public.archived_commands where family_id = v_family.id;
  delete from public.device_events where family_id = v_family.id;

  if to_regclass('public.enrollment_sessions') is not null then
    delete from public.enrollment_sessions
     where family_id = v_family.id
        or device_id in (select id from public.devices where family_id = v_family.id);
  end if;

  delete from public.families where id = v_family.id;

  with removed as (
    delete from public.users u
     where u.id = any (v_device_users)
       and not exists (select 1 from public.family_memberships m where m.user_id = u.id)
       and not exists (select 1 from public.devices d where d.user_id = u.id)
       and not exists (select 1 from public.families f where f.created_by = u.id)
    returning 1
  )
  select count(*) into v_identities from removed;

  perform set_config('app.family_deletion', '', true);

  update public.deletion_jobs
     set state = 'done',
         completed_at = now(),
         receipt_id = v_receipt,
         last_error = null
   where id = p_job;

  return jsonb_build_object(
    'job', p_job,
    'state', 'done',
    'receipt', v_receipt,
    'receipt_code', v_job.receipt_code,
    'device_identities_removed', v_identities,
    'devices_revoked', v_devices,
    'commands_cancelled', v_cancelled,
    'counts', v_counts);
end;
$function$;

revoke all on function public.process_family_deletion_v1(uuid) from public, anon, authenticated;
grant execute on function public.process_family_deletion_v1(uuid) to service_role;

-- The cron entry point: only jobs whose notice has expired and whose approvals are complete
-- are attempted, so a queued job is not an error every five minutes for three days.
create or replace function public.job_process_deletions_v1(p_limit integer default 10)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  r record;
  v_attempts integer;
  v_done integer := 0;
  v_failed integer := 0;
  v_waiting integer := 0;
  v_errors jsonb := '[]'::jsonb;
  v_result jsonb;
begin
  if p_limit is null or p_limit < 1 or p_limit > 100 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'limit must be between 1 and 100';
  end if;

  select count(*) into v_waiting
  from public.deletion_jobs
  where state = 'queued' and (execute_after is null or execute_after > now());

  for r in
    select j.id
    from public.deletion_jobs j
    where j.state = 'queued'
      and j.execute_after is not null
      and j.execute_after <= now()
      and (select count(*) from public.deletion_approvals a where a.job_id = j.id)
          >= j.required_approvals
    order by j.execute_after
    limit p_limit
  loop
    update public.deletion_jobs
       set attempts = attempts + 1
     where id = r.id
    returning attempts into v_attempts;

    begin
      perform public.process_family_deletion_v1(r.id);
      v_done := v_done + 1;
    exception
      when others then
        v_failed := v_failed + 1;
        v_errors := v_errors || to_jsonb(left(sqlerrm, 200));
        update public.deletion_jobs
           set state = case when v_attempts >= 3 then 'failed' else 'queued' end,
               last_error = left(sqlerrm, 500)
         where id = r.id;
        if v_attempts >= 3 then
          perform public.raise_ops_alert(
            'DELETION_STALLED', 'critical', 'DELETION_STALLED:' || r.id::text,
            jsonb_build_object('job', r.id, 'attempts', v_attempts,
                               'error', left(sqlerrm, 200)));
        end if;
    end;
  end loop;

  v_result := jsonb_build_object(
    'completed', v_done, 'failed', v_failed, 'waiting', v_waiting, 'errors', v_errors);
  perform public.job_run_record('deletions', true, v_result, null);
  return v_result;
exception
  when others then
    perform public.job_run_record('deletions', false, '{}'::jsonb, sqlerrm);
    raise warning 'phone-diary deletion job failed: %', sqlerrm;
    return jsonb_build_object('failed', true, 'error', sqlerrm);
end;
$$;

revoke all on function public.job_process_deletions_v1(integer) from public, anon, authenticated;
grant execute on function public.job_process_deletions_v1(integer) to service_role;

-- The audit chain's delete guard becomes the same `ENABLE ALWAYS` tenant guard every other
-- protected table uses, instead of the older audit-only trigger. Behaviour is identical —
-- both require the transaction marker *and* a running job — but there is now one rule to
-- reason about, and it fires under `session_replication_role = replica`.
drop trigger if exists audit_log_delete_guard on public.audit_log;
drop trigger if exists family_chain_delete_guard on public.family_chain;

create trigger audit_log_delete_guard
  before delete on public.audit_log
  for each row execute function public.guard_tenant_delete();
create trigger family_chain_delete_guard
  before delete on public.family_chain
  for each row execute function public.guard_tenant_delete();

alter table public.audit_log enable always trigger audit_log_delete_guard;
alter table public.family_chain enable always trigger family_chain_delete_guard;

-- ---------------------------------------------------------------------------
-- §5  Crisis helplines, a per-device salt, and a consent a child can withdraw (R12-A8-04)
-- ---------------------------------------------------------------------------
-- `comms_metadata` grows one column: the phone's classification of the peer, which is the
-- only place a helpline number can be recognised — the server sees a hash. `unknown` is the
-- default so an older phone keeps working, and `crisis_helpline` exists so it can say "do
-- not store this one" in a way the server can act on and count.
alter table public.comms_metadata
  add column if not exists peer_class text not null default 'unknown';

do $$
begin
  if exists (
    select 1 from pg_constraint
    where conrelid = 'public.comms_metadata'::regclass
      and conname = 'comms_metadata_peer_class_check'
  ) then
    alter table public.comms_metadata drop constraint comms_metadata_peer_class_check;
  end if;

  alter table public.comms_metadata
    add constraint comms_metadata_peer_class_check
    check (peer_class in ('person', 'unknown', 'crisis_helpline'));
end $$;

comment on column public.comms_metadata.peer_class is
  'The phone''s classification of the peer. A crisis helpline is classified before hashing and never stored: the server only ever sees a hash.';

-- The label is per device now. `family-v1` was a constant, so the same number produced the
-- same hash everywhere that used it; the device registers the label it derives its salt
-- under, and the server refuses a row hashed with anything else.
alter table public.devices
  add column if not exists comms_salt_label text;

do $$
begin
  if exists (
    select 1 from pg_constraint
    where conrelid = 'public.devices'::regclass
      and conname = 'devices_comms_salt_label_check'
  ) then
    alter table public.devices drop constraint devices_comms_salt_label_check;
  end if;

  alter table public.devices
    add constraint devices_comms_salt_label_check
    check (comms_salt_label is null
           or (comms_salt_label ~ '^[a-z0-9-]{1,32}$' and comms_salt_label <> 'family-v1'));
end $$;

comment on column public.devices.comms_salt_label is
  'The label this phone derives its peer HMAC salt under (Keystore-held). Never the family-wide "family-v1".';

create or replace function public.rpc_register_comms_salt_v1(p_label text)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_label text := btrim(coalesce(p_label, ''));
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if v_label !~ '^[a-z0-9-]{1,32}$' or v_label = 'family-v1' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'the salt label must be a short lowercase label that is not the family-wide default';
  end if;

  select family_id into v_family from public.devices where id = v_device;

  update public.devices
     set comms_salt_label = v_label
   where id = v_device;

  perform public.append_audit(
    v_family, 'device', v_device, 'COMMS_SALT_REGISTERED', 'device', v_device,
    jsonb_build_object('label', v_label));

  return jsonb_build_object('device', v_device, 'label', v_label);
end;
$$;

revoke all on function public.rpc_register_comms_salt_v1(text) from public, anon;
grant execute on function public.rpc_register_comms_salt_v1(text) to authenticated;

-- The backstop, independent of the RPC: no row may be stored with a helpline classification,
-- with a family-wide label, or with a helpline number hiding inside `meta`. (`meta` is
-- metadata, but "the number is only metadata" is exactly the argument this table exists to
-- refuse.)
create or replace function public.comms_metadata_strip_bodies_v1()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_helplines constant text[] := array['911', '988', '741741', '+1911', '+1988', '1-800-273-8255'];
  v_value text;
begin
  if new.peer_hash is null then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'peer_hash is required';
  end if;

  -- Uppercase hex is still hex; a phone that used a different encoder should not lose
  -- its batch. Anything else is a number or a name wearing a hash's clothes.
  if new.peer_hash !~ '^[0-9a-f]{64}$' then
    if new.peer_hash ~* '^[0-9a-f]{64}$' then
      new.peer_hash := lower(new.peer_hash);
    else
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'peer_hash must be 64 hex characters — a salted HMAC, never a raw number';
    end if;
  end if;

  if coalesce(new.peer_class, 'unknown') = 'crisis_helpline' then
    raise exception using errcode = 'PT400', message = 'HELPLINE_EXCLUDED',
      detail = 'a crisis helpline is not a peer and is never stored';
  end if;

  if new.peer_hash_key = 'family-v1' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'peer_hash_key must be this device''s own salt label, not the family-wide default';
  end if;

  new.meta := public.comms_metadata_clean_meta(new.meta);

  for v_value in select value #>> '{}' from jsonb_each(new.meta) where jsonb_typeof(value) = 'string' loop
    if lower(btrim(v_value)) = any (v_helplines) then
      raise exception using errcode = 'PT400', message = 'HELPLINE_EXCLUDED',
        detail = 'a crisis helpline number cannot be stored, not even as metadata';
    end if;
  end loop;

  if octet_length(new.meta::text) > 512 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'meta is at most 512 bytes';
  end if;

  if new.occurred_at > now() + interval '5 minutes' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'occurred_at cannot be in the future';
  end if;

  return new;
end;
$$;

revoke all on function public.comms_metadata_strip_bodies_v1() from public, anon, authenticated;

drop trigger if exists trg_comms_metadata_strip_bodies_v1 on public.comms_metadata;
create trigger trg_comms_metadata_strip_bodies_v1
  before insert or update on public.comms_metadata
  for each row execute function public.comms_metadata_strip_bodies_v1();

-- No API role reads the table directly: the category list and the consent gate were the
-- only doors, and a `SELECT` policy on the table went around both (the audit's "without
-- READ_SENSITIVE_DATA"). The rows stay reachable only through the audited readers.
drop policy if exists comms_metadata_read on public.comms_metadata;
revoke select on public.comms_metadata from authenticated, anon;

-- Consent: `comms` is the one category a child can withdraw.
--
-- Rebuilt from the live definition in 20261209203000 (KB-S0-1A3) with the withdrawal path
-- added. Every other category stays enable-only, and for a reason worth keeping in view: a
-- lost Android permission arrives here as "disabled", and turning that into a consent
-- withdrawal would let the platform silently make a decision that belongs to the child.
create or replace function public.rpc_record_consent_v1(
  p_category text,
  p_enabled boolean,
  p_disclosure_version integer default 1,
  p_source text default 'settings',
  p_native_state text default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $function$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_id uuid;
  v_category text := btrim(p_category);
  v_capability text;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if p_category is null or length(v_category) between 1 and 64 is not true then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'category required';
  end if;

  if not public.policy_category_allowed(v_category) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unsupported consent category';
  end if;

  if p_source not in ('onboarding', 'settings', 'server_policy') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'source must be onboarding, settings, or server_policy';
  end if;

  if p_enabled is distinct from true and v_category <> 'comms' then
    raise exception using errcode = 'PT409', message = 'CONSENT_REVOCATION_NOT_ALLOWED',
      detail = 'consent is enable-only; report lost Android access as a capability gap';
  end if;

  v_capability := case v_category
    when 'usage' then 'usage_access'
    when 'screen' then 'accessibility'
    when 'screen_text' then 'accessibility'
    when 'notifications' then 'notification_access'
    when 'notification_text' then 'notification_access'
    when 'location' then 'location'
    when 'location_precise' then 'location_precise'
    when 'location_coarse' then 'location'
    else null
  end;

  if p_enabled is distinct from true then
    -- Withdrawal: append an explicit "off" row and stop. The new row is the newest one, so
    -- every reader of `permission_consents` — the comms gate included — sees the decision
    -- without any of them needing to know about this branch.
    select family_id into v_family from public.devices where id = v_device;

    insert into public.permission_consents (
      family_id, device_id, category, disclosure_version, enabled, source, native_state,
      granted_at, revoked_at, created_at
    ) values (
      v_family, v_device, v_category, p_disclosure_version, false, p_source,
      p_native_state, null, clock_timestamp(), clock_timestamp()
    )
    returning id into v_id;

    perform public.append_audit(
      v_family, 'device', v_device, 'CONSENT_REVOKED', 'device', v_device,
      jsonb_build_object('category', v_category, 'disclosure_version', p_disclosure_version));

    return jsonb_build_object(
      'consent_id', v_id, 'category', v_category, 'enabled', false, 'revoked', true);
  end if;

  if v_capability is not null and not exists (
    select 1
    from public.device_capabilities c
    where c.device_id = v_device
      and c.capability = v_capability
      and c.state = 'granted'
      and c.checked_at >= now() - interval '24 hours'
  ) then
    raise exception using errcode = 'PT409', message = 'PERMISSION_REQUIRED',
      detail = format('consent cannot be enabled before %s is granted', v_capability);
  end if;

  select family_id into v_family from public.devices where id = v_device;

  insert into public.permission_consents (
    family_id, device_id, category, disclosure_version, enabled, source, native_state,
    granted_at, created_at
  ) values (
    v_family, v_device, v_category, p_disclosure_version, true, p_source,
    p_native_state, clock_timestamp(), clock_timestamp()
  )
  returning id into v_id;

  perform public.append_audit(
    v_family, 'device', v_device,
    'CONSENT_GRANTED',
    'device', v_device,
    jsonb_build_object('category', v_category, 'disclosure_version', p_disclosure_version));

  return jsonb_build_object('consent_id', v_id, 'category', v_category, 'enabled', true);
end;
$function$;

grant execute on function public.rpc_record_consent_v1(text, boolean, integer, text, text)
  to authenticated;

-- The predicate `rpc_record_consent_v1` asks, republished with the same list KB-S0-1A3 gives
-- it, so this migration is correct on a database that has not taken that one yet and
-- identical on one that has.
create or replace function public.policy_category_allowed(p_category text)
returns boolean
language sql
immutable
as $$
  select p_category in (
    'usage', 'screen', 'notifications', 'notification_text',
    'location', 'location_precise', 'location_coarse', 'screen_text',
    'sms_metadata', 'sms_text', 'call_log',
    'comms'
  );
$$;

commit;
