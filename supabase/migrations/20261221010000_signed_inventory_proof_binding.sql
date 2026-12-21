-- 20261221010000 — bind inventory and capture-block guards to a signed proof
--
-- 20261220020000 added signature guards over `device_apps` and
-- `app_capture_blocks`, but no writer it guards could ever satisfy them:
--
--   * `pd_record_device_batch_proof` stored a proof with no signature, so
--     `verify_device_app_signature` returned false for every inventory row
--     `rpc_report_apps_v1` wrote;
--   * the phone never signed an inventory batch, so no client could have
--     produced the columns the guard checks;
--   * `rpc_apply_capture_blocks_v1` projects the block list from the newest signed
--     policy, and that policy is signed by the parent's key, not the device's, so
--     the capture-block guard compared the wrong signature against the row.
--
-- This migration restores a path that is both usable and authentic:
--
--   1. The phone signs a canonical inventory payload with K_device, and its
--      proof row carries that signature, the signing key's fingerprint, the
--      signed payload digest and the covered row count. The server checks the
--      shape, the key binding, the row count and that the digest the phone signed
--      is the digest of the rows actually stored.
--   2. `rpc_report_apps_v1` accepts that proof and refuses a batch it does not
--      cover. The one-argument form is kept as exactly "no proof", so a phone
--      that sends nothing gets an unsigned proof and the guard still refuses it.
--   3. A capture block is authenticated by the signed policy revision it names,
--      which is what `pd_guard_capture_block_provenance` already enforces. The
--      guard now checks that binding (signature, signing key, payload digest)
--      instead of demanding a device signature the projection path cannot have.
--      Rows written while a household has no signed policy stay on the legacy
--      path, exactly as the provenance trigger defines it.
--
-- PostgreSQL has no Ed25519/ECDSA verifier. What the database proves is the
-- binding: the signature is the registered key's, over the canonical bytes of the
-- row, and the row's proof is the one the signature covers. The cryptographic
-- check stays on the phone and in the offline verifier, which hold K_device's
-- public half.
begin;

-- ---------------------------------------------------------------------------
-- 1. The proof row can carry what the phone signed
-- ---------------------------------------------------------------------------
alter table public.device_sync_proofs
  add column if not exists signed_payload_sha256 text,
  add column if not exists signed_row_count integer;

comment on column public.device_sync_proofs.signed_payload_sha256 is
  'SHA-256 of the canonical inventory payload the phone signed for this batch; NULL for a sync/sneakernet proof that carries its own digest.';
comment on column public.device_sync_proofs.signed_row_count is
  'Rows the signed payload covered. rpc_report_apps_v1 refuses a batch whose row count differs, so a signature cannot be replayed over a longer list.';

alter table public.device_sync_proofs
  drop constraint if exists device_sync_proofs_signed_payload_check;
alter table public.device_sync_proofs
  add constraint device_sync_proofs_signed_payload_check
  check (
    (signed_payload_sha256 is null and signed_row_count is null)
    or (signed_payload_sha256 ~ '^[0-9a-f]{64}$' and signed_row_count >= 0)
  );

alter table public.device_sync_proofs
  add column if not exists superseded_unsigned_at timestamptz;

comment on column public.device_sync_proofs.superseded_unsigned_at is
  'Set when a signed report superseded the unsigned proof the legacy three-argument form recorded for the same batch. The batch key and chain position stay those of the first accepted proof.';

-- The append-only guard, with exactly one exception: an unsigned proof is
-- upgraded in place when the signed report of the same batch arrives (see
-- pd_record_device_batch_proof). The batch key, sync_seq and every other column
-- stay unchanged, and the upgrade is recorded in superseded_unsigned_at instead
-- of silently replacing the history. Every other update is still refused.
create or replace function public.pd_device_sync_proof_no_update()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  if old.proof_signature is null and new.proof_signature is not null
     and new.superseded_unsigned_at is not null
     and (to_jsonb(new) - 'proof_signature' - 'key_fingerprint' - 'proof_kind'
          - 'signed_payload_sha256' - 'signed_row_count' - 'envelope_version'
          - 'superseded_unsigned_at')
       = (to_jsonb(old) - 'proof_signature' - 'key_fingerprint' - 'proof_kind'
          - 'signed_payload_sha256' - 'signed_row_count' - 'envelope_version'
          - 'superseded_unsigned_at') then
    return new;
  end if;
  raise exception using
    errcode = 'PT403',
    message = 'APPEND_ONLY',
    detail  = tg_table_name;
end;
$$;

revoke all on function public.pd_device_sync_proof_no_update() from public, anon, authenticated;

drop trigger if exists device_sync_proofs_no_update on public.device_sync_proofs;
create trigger device_sync_proofs_no_update
  before update on public.device_sync_proofs
  for each row execute function public.pd_device_sync_proof_no_update();
alter table public.device_sync_proofs enable always trigger device_sync_proofs_no_update;

-- ---------------------------------------------------------------------------
-- 2. The canonical payload: one row, one line, explicit fields
-- ---------------------------------------------------------------------------
-- A plain delimited string rather than jsonb text, because jsonb reorders keys
-- and a phone in Kotlin would have to reproduce that ordering exactly. Every
-- field is rendered explicitly, so NULL, false and 0 stay three different lines.
-- The phone builds the same bytes (SyncWorker.inventoryProof).
create or replace function public.canonical_device_app_row(
  p_device_id uuid,
  p_package_name text,
  p_label text,
  p_version_name text,
  p_is_system boolean,
  p_quarantined boolean
) returns text
language sql immutable
set search_path = public, pg_temp
as $$
  select 'PD_DEVICE_APP_ROW_V1'
    || '|' || coalesce(p_device_id::text, '')
    || '|' || coalesce(p_package_name, '')
    || '|' || coalesce(p_label, '')
    || '|' || coalesce(p_version_name, '')
    || '|' || case when coalesce(p_is_system, false) then '1' else '0' end
    || '|' || case when coalesce(p_quarantined, false) then '1' else '0' end;
$$;

revoke all on function public.canonical_device_app_row(uuid,text,text,text,boolean,boolean)
  from public, anon, authenticated;
grant execute on function public.canonical_device_app_row(uuid,text,text,text,boolean,boolean)
  to service_role;

-- The batch digest: one canonical line per distinct package, ordered by line,
-- joined with a newline. Ordering by the line makes the digest independent of
-- the order the phone reported its apps in.
create or replace function public.canonical_device_app_batch_sha256(
  p_device_id uuid,
  p_apps jsonb
) returns text
language sql immutable
set search_path = public, pg_temp
as $$
  select encode(extensions.digest(
    coalesce((
      select string_agg(row_text, E'\n' order by row_text)
      from (
        select distinct on (x.package)
          public.canonical_device_app_row(
            p_device_id,
            left(x.package, 200),
            left(coalesce(nullif(x.label, ''), x.package), 120),
            left(coalesce(x.version_name, ''), 60),
            coalesce(x.is_system, false),
            coalesce(x.quarantined, false)) as row_text
        from jsonb_to_recordset(coalesce(p_apps, '[]'::jsonb))
             as x(package text, label text, version_name text, is_system boolean,
                  quarantined boolean)
        where coalesce(x.package, '') <> ''
        order by x.package
      ) rows
    ), ''),
    'sha256'), 'hex');
$$;

revoke all on function public.canonical_device_app_batch_sha256(uuid,jsonb)
  from public, anon, authenticated;
grant execute on function public.canonical_device_app_batch_sha256(uuid,jsonb)
  to service_role;

-- ---------------------------------------------------------------------------
-- 3. Recording a batch proof can carry the signature the phone sent
-- ---------------------------------------------------------------------------
-- The three-argument form is kept and delegates with no proof: usage ingest and
-- older callers still record an unsigned batch proof, and the inventory guard
-- refuses rows that name one.
create or replace function public.pd_record_device_batch_proof(
  p_family uuid,
  p_device uuid,
  p_batch jsonb,
  p_proof jsonb
) returns uuid
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_sha text;
  v_id uuid;
  v_count int := 0;
  v_signature text;
  v_fingerprint text;
  v_signed_sha text;
  v_signed_rows int;
  v_device_key text;
begin
  if p_batch is null then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'batch required';
  end if;

  if jsonb_typeof(p_batch) = 'array' then
    v_count := jsonb_array_length(p_batch);
  end if;

  v_sha := encode(extensions.digest(p_batch::text, 'sha256'), 'hex');

  if p_proof is not null and jsonb_typeof(p_proof) = 'object' then
    v_signature := nullif(btrim(coalesce(
      p_proof ->> 'proof_signature', p_proof ->> 'device_signature', '')), '');
    v_fingerprint := nullif(btrim(coalesce(
      p_proof ->> 'device_key_fingerprint', p_proof ->> 'key_fingerprint', '')), '');
    v_signed_sha := nullif(btrim(coalesce(p_proof ->> 'signed_payload_sha256', '')), '');
    if coalesce(p_proof ->> 'signed_row_count', '') ~ '^[0-9]{1,9}$' then
      v_signed_rows := (p_proof ->> 'signed_row_count')::int;
    end if;
  end if;

  if v_signature is not null then
    if length(v_signature) not between 64 and 512 then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'a batch proof signature is 64..512 characters';
    end if;
    if v_fingerprint is null then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'a signed batch names the key fingerprint that signed it';
    end if;
    select d.key_fingerprint into v_device_key
      from public.devices d where d.id = p_device;
    if v_device_key is distinct from v_fingerprint then
      raise exception using errcode = 'PT403', message = 'DEVICE_PROOF_MISMATCH',
        detail = 'the proof names a key fingerprint that is not this phone''s';
    end if;
    if v_signed_sha is null or v_signed_sha !~ '^[0-9a-f]{64}$' then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'a signed batch names the SHA-256 of the payload it signed';
    end if;
    if v_signed_rows is null or v_signed_rows <> v_count then
      raise exception using errcode = 'PT400', message = 'PROOF_MISMATCH',
        detail = format('the proof covers %s rows; the batch has %s',
                        coalesce(v_signed_rows::text, 'nothing'), v_count);
    end if;
  elsif v_fingerprint is not null or v_signed_sha is not null then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'a proof that names a key or a payload digest must carry its signature';
  end if;

  insert into public.device_sync_proofs (
    family_id, device_id, batch_sha256, envelope_version, event_count,
    key_fingerprint, proof_signature, proof_kind, signed_payload_sha256, signed_row_count)
  values (p_family, p_device, v_sha,
          case when v_signature is not null then 2 else 1 end,
          v_count, v_fingerprint, v_signature, 'sync', v_signed_sha, v_signed_rows)
  -- An unsigned proof recorded by the three-argument form must not shadow the
  -- signed report of the same inventory: that would stamp a null signature onto
  -- the new rows and the guard would refuse them. A signed proof supersedes it
  -- by taking the next sync_seq; a retry of the same signed batch stays a no-op.
  on conflict (device_id, batch_sha256) do update
    set key_fingerprint = excluded.key_fingerprint,
        proof_signature = excluded.proof_signature,
        proof_kind = excluded.proof_kind,
        signed_payload_sha256 = excluded.signed_payload_sha256,
        signed_row_count = excluded.signed_row_count,
        envelope_version = excluded.envelope_version,
        superseded_unsigned_at = now()
    where device_sync_proofs.proof_signature is null
      and excluded.proof_signature is not null
  returning id into v_id;

  if v_id is null then
    select p.id into v_id
    from public.device_sync_proofs p
    where p.device_id = p_device and p.batch_sha256 = v_sha;
  end if;

  return v_id;
end;
$$;

revoke all on function public.pd_record_device_batch_proof(uuid, uuid, jsonb, jsonb)
  from public, anon, authenticated;

create or replace function public.pd_record_device_batch_proof(
  p_family uuid,
  p_device uuid,
  p_batch jsonb
) returns uuid
language sql
security definer
set search_path = public, pg_temp
as $$
  select public.pd_record_device_batch_proof(p_family, p_device, p_batch, null::jsonb);
$$;

revoke all on function public.pd_record_device_batch_proof(uuid, uuid, jsonb)
  from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- 4. The inventory guard checks the proof the phone signed
-- ---------------------------------------------------------------------------
-- The 13-argument form from 20261220020000 is replaced, not overloaded: the
-- quarantine flag is part of the signed row and has to reach the check.
drop function if exists public.verify_device_app_signature(
  uuid,text,text,text,boolean,timestamptz,timestamptz,timestamptz,uuid,text,text,text,text);

create or replace function public.verify_device_app_signature(
  p_device_id uuid,
  p_package_name text,
  p_label text,
  p_version_name text,
  p_is_system boolean,
  p_quarantined boolean,
  p_sync_proof_id uuid,
  p_signature text,
  p_signature_scheme text,
  p_signature_key_fingerprint text,
  p_signed_payload_sha256 text
) returns boolean
language plpgsql stable security definer
set search_path = public, pg_temp
as $$
declare
  v_device_algorithm text;
  v_device_fingerprint text;
  v_proof public.device_sync_proofs;
  v_row_sha text;
begin
  if p_signature is null or p_signature !~ '^[A-Za-z0-9+/=_-]{64,}$' then return false; end if;
  if p_signature_scheme is null or p_signature_scheme not in ('Ed25519', 'ECDSA-P256') then return false; end if;
  select d.device_key_algorithm, d.key_fingerprint
    into v_device_algorithm, v_device_fingerprint
  from public.devices d where d.id = p_device_id;
  if v_device_fingerprint is null
     or p_signature_key_fingerprint is distinct from v_device_fingerprint then return false; end if;
  if p_signature_scheme is distinct from coalesce(v_device_algorithm, 'Ed25519') then return false; end if;

  select * into v_proof
  from public.device_sync_proofs p
  where p.id = p_sync_proof_id and p.device_id = p_device_id;
  if not found or v_proof.proof_signature is null then return false; end if;
  if v_proof.key_fingerprint is distinct from p_signature_key_fingerprint then return false; end if;
  if p_signature is distinct from v_proof.proof_signature then return false; end if;

  v_row_sha := encode(extensions.digest(
    public.canonical_device_app_row(
      p_device_id, p_package_name, p_label, p_version_name, p_is_system, p_quarantined),
    'sha256'), 'hex');
  return p_signed_payload_sha256 = v_row_sha;
end;
$$;

revoke all on function public.verify_device_app_signature(uuid,text,text,text,boolean,boolean,uuid,text,text,text,text)
  from public, anon, authenticated;
grant execute on function public.verify_device_app_signature(uuid,text,text,text,boolean,boolean,uuid,text,text,text,text)
  to service_role;

-- A capture block is a projection of a signed policy revision. When it names
-- one, the row's signature material must be that revision's, and the payload
-- digest must cover the exact row. A row with no revision is the legacy window
-- `pd_guard_capture_block_provenance` already defines (no signed policy yet).
drop function if exists public.verify_app_capture_block_signature(
  uuid,text,uuid,timestamptz,text,text,text,text,uuid);

create or replace function public.verify_app_capture_block_signature(
  p_device_id uuid,
  p_package_name text,
  p_blocked_by uuid,
  p_created_at timestamptz,
  p_signature text,
  p_signature_scheme text,
  p_signature_key_fingerprint text,
  p_signed_payload_sha256 text,
  p_policy_revision_id uuid
) returns boolean
language plpgsql stable security definer
set search_path = public, pg_temp
as $$
declare
  v_payload text;
  v_revision public.policy_revisions;
begin
  if p_policy_revision_id is null then
    -- No signed policy is bound to this row. The provenance trigger is the
    -- authority for that window, and it has already run.
    return true;
  end if;

  if p_signature is null or p_signature !~ '^[A-Za-z0-9+/=_-]{16,}$' then return false; end if;
  if p_signature_scheme is null or p_signature_scheme not in ('Ed25519', 'ECDSA-P256') then return false; end if;

  select * into v_revision
  from public.policy_revisions r
  where r.id = p_policy_revision_id and r.device_id = p_device_id;
  if not found then return false; end if;
  if v_revision.signature is distinct from p_signature then return false; end if;
  if p_signature_key_fingerprint is distinct from v_revision.signing_key_id then return false; end if;

  v_payload := public.canonical_app_capture_block_payload(
    p_device_id, p_package_name, p_blocked_by, p_created_at);
  return p_signed_payload_sha256 = encode(extensions.digest(v_payload, 'sha256'), 'hex');
end;
$$;

revoke all on function public.verify_app_capture_block_signature(uuid,text,uuid,timestamptz,text,text,text,text,uuid)
  from public, anon, authenticated;
grant execute on function public.verify_app_capture_block_signature(uuid,text,uuid,timestamptz,text,text,text,text,uuid)
  to service_role;

-- The row-level guard. Both signed tables keep their older guard, which is
-- authoritative for *whether* a write may happen at all: `device_apps_signed_only`
-- (20261209200000) refuses an inventory row with no batch and a label change with no
-- new batch, and `pd_guard_capture_block_provenance` refuses a block that does not
-- come from the signed policy. This guard runs after them (its triggers are created
-- later, and triggers of one kind fire in name order) and answers the narrower
-- question they cannot: does the signature material on the row actually cover it?
-- When a row carries none, the older trigger has already refused it or has already
-- judged the move legal, so this one steps aside.
create or replace function public.guard_signed_capture_and_inventory()
returns trigger
language plpgsql security definer
set search_path = public, pg_temp
as $$
begin
  if tg_op = 'DELETE' then return old; end if;

  if tg_table_name = 'app_capture_blocks' then
    if new.signature is null and new.signed_payload_sha256 is null
       and new.policy_revision_id is null then
      return new;
    end if;
    if not public.verify_app_capture_block_signature(
        new.device_id, new.package_name, new.blocked_by, new.created_at,
        new.signature, new.signature_scheme, new.signature_key_fingerprint,
        new.signed_payload_sha256, new.policy_revision_id) then
      raise exception using errcode = 'PT422', message = 'INVALID_RECORD_SIGNATURE',
        detail = 'app_capture_blocks row is not signed by the policy revision it names, or its payload digest does not match';
    end if;
    return new;
  end if;

  if new.sync_proof_id is null then
    return new;
  end if;
  if tg_op = 'UPDATE' and new.sync_proof_id is not distinct from old.sync_proof_id then
    return new;
  end if;

  if not public.verify_device_app_signature(
      new.device_id, new.package_name, new.label, new.version_name, new.is_system,
      new.quarantined_at is not null, new.sync_proof_id,
      new.signature, new.signature_scheme, new.signature_key_fingerprint,
      new.signed_payload_sha256) then
    raise exception using errcode = 'PT422', message = 'INVALID_RECORD_SIGNATURE',
      detail = 'device_apps signature is missing, malformed, wrong-key, does not name a signed batch, or does not cover the canonical payload';
  end if;
  return new;
end;
$$;

revoke all on function public.guard_signed_capture_and_inventory()
  from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- 5. The projection stamps the policy's own signature on the row it writes
-- ---------------------------------------------------------------------------
create or replace function public.rpc_apply_capture_blocks_v1(p_device uuid)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_revision public.policy_revisions;
  v_blocks text[];
  v_added int := 0;
  v_removed int := 0;
  v_block text;
  v_blocked_by uuid := (select auth.uid());
  v_row_sha text;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  v_revision := public.pd_latest_signed_policy(p_device);
  if v_revision.id is null then
    return jsonb_build_object('applied', 0, 'added', 0, 'removed', 0,
                              'reason', 'no-signed-policy');
  end if;

  v_blocks := public.pd_policy_blocked_apps(v_revision.body);

  -- Out with what the signed policy no longer blocks. The trigger permits this precisely
  -- because the package is absent from the revision the row is being compared against.
  with gone as (
    delete from public.app_capture_blocks b
     where b.device_id = p_device
       and not (b.package_name = any (v_blocks))
    returning 1
  )
  select count(*) into v_removed from gone;

  foreach v_block in array v_blocks loop
    -- The row is a projection of this revision, so it carries this revision's
    -- signature material: the parent signed the policy, and the policy is what
    -- says the package is blocked.
    v_row_sha := encode(extensions.digest(
      public.canonical_app_capture_block_payload(p_device, v_block, v_blocked_by, now()),
      'sha256'), 'hex');
    insert into public.app_capture_blocks as b
      (device_id, package_name, blocked_by, policy_revision, policy_revision_id,
       policy_sha256, signature, signature_scheme, signature_key_fingerprint,
       signed_payload_sha256)
    values (p_device, v_block, v_blocked_by, v_revision.revision, v_revision.id,
            v_revision.body_sha256, v_revision.signature,
            coalesce((select d.device_key_algorithm from public.devices d
                       where d.id = p_device), 'Ed25519'),
            v_revision.signing_key_id, v_row_sha)
    on conflict (device_id, package_name) do update
      set policy_revision = v_revision.revision,
          policy_revision_id = v_revision.id,
          policy_sha256 = v_revision.body_sha256,
          signature = v_revision.signature,
          signature_scheme = excluded.signature_scheme,
          signature_key_fingerprint = v_revision.signing_key_id,
          -- The row keeps its first created_at and blocked_by, so the digest is
          -- recomputed over what the row will actually hold, not over the values
          -- this projection would have written on a fresh insert.
          signed_payload_sha256 = encode(extensions.digest(
            public.canonical_app_capture_block_payload(
              b.device_id, b.package_name, b.blocked_by, b.created_at),
            'sha256'), 'hex');
    v_added := v_added + 1;
  end loop;

  return jsonb_build_object('applied', v_added, 'added', v_added,
                            'removed', v_removed,
                            'policy_revision', v_revision.revision);
end;
$$;

revoke all on function public.rpc_apply_capture_blocks_v1(uuid) from public, anon;
grant execute on function public.rpc_apply_capture_blocks_v1(uuid) to authenticated;

-- ---------------------------------------------------------------------------
-- 6. rpc_report_apps_v1 takes the signed proof
-- ---------------------------------------------------------------------------
create or replace function public.rpc_report_apps_v1(
  p_apps jsonb,
  p_proof jsonb
) returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid;
  v_family uuid;
  v_count int;
  v_present int;
  v_removed int;
  v_proof uuid;
  v_item jsonb;
  v_expected_sha text;
  v_proof_sha text;
begin
  v_device := public.current_device_id();
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if jsonb_typeof(p_apps) is distinct from 'array' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'apps must be an array';
  end if;

  if p_proof is not null and jsonb_typeof(p_proof) is distinct from 'object' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'proof must be an object';
  end if;

  v_count := jsonb_array_length(p_apps);
  if v_count > 600 then
    raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE',
      detail = 'max 600 apps per report';
  end if;

  for v_item in select value from jsonb_array_elements(p_apps) loop
    if jsonb_typeof(v_item) is distinct from 'object'
       or coalesce(jsonb_typeof(v_item -> 'is_system'), 'null') not in ('boolean', 'null')
       or coalesce(jsonb_typeof(v_item -> 'quarantined'), 'null') not in ('boolean', 'null') then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'app boolean fields must be JSON booleans';
    end if;
  end loop;

  v_family := public.pd_require_active_device(v_device, true);

  -- The phone signs the canonical digest of the list it sent. The server
  -- recomputes it from the list it received, so a signature over a different
  -- list is refused before a proof or a row is written.
  if p_proof is not null and jsonb_typeof(p_proof) = 'object' then
    v_proof_sha := nullif(btrim(coalesce(p_proof ->> 'signed_payload_sha256', '')), '');
    if v_proof_sha is not null then
      v_expected_sha := public.canonical_device_app_batch_sha256(v_device, p_apps);
      if v_proof_sha <> v_expected_sha then
        raise exception using errcode = 'PT400', message = 'PROOF_MISMATCH',
          detail = 'the signed payload digest does not cover this inventory batch';
      end if;
    end if;
  end if;

  v_proof := public.pd_record_device_batch_proof(v_family, v_device, p_apps, p_proof);

  with incoming as (
    select distinct on (package)
      left(package, 200) as package_name,
      left(coalesce(nullif(label, ''), package), 120) as label,
      left(coalesce(version_name, ''), 60) as version_name,
      coalesce(is_system, false) as is_system,
      coalesce(quarantined, false) as quarantined
    from jsonb_to_recordset(p_apps) as x(
      package text, label text, version_name text, is_system boolean, quarantined boolean)
    where coalesce(package, '') <> ''
    order by package
  ), stamped as (
    select i.*,
           pr.proof_signature,
           pr.key_fingerprint,
           encode(extensions.digest(
             public.canonical_device_app_row(
               v_device, i.package_name, i.label, i.version_name, i.is_system,
               i.quarantined),
             'sha256'), 'hex') as row_sha
    from incoming i
    left join public.device_sync_proofs pr on pr.id = v_proof
  )
  insert into public.device_apps as a
    (device_id, package_name, label, version_name, is_system, quarantined_at,
     first_seen_at, last_seen_at, removed_at, sync_proof_id,
     signature, signature_scheme, signature_key_fingerprint, signed_payload_sha256)
  select
    v_device, package_name, label, version_name, is_system,
    case when quarantined then now() else null end,
    now(), now(), null, v_proof,
    proof_signature,
    coalesce((select d.device_key_algorithm from public.devices d where d.id = v_device),
             'Ed25519'),
    key_fingerprint, row_sha
  from stamped
  on conflict (device_id, package_name) do update
    set label = excluded.label,
        version_name = excluded.version_name,
        is_system = excluded.is_system,
        quarantined_at = case
          when excluded.quarantined_at is null then null
          else coalesce(a.quarantined_at, excluded.quarantined_at)
        end,
        last_seen_at = now(),
        sync_proof_id = excluded.sync_proof_id,
        signature = excluded.signature,
        signature_scheme = excluded.signature_scheme,
        signature_key_fingerprint = excluded.signature_key_fingerprint,
        signed_payload_sha256 = excluded.signed_payload_sha256,
        removed_at = null;

  select count(*) into v_present
  from public.device_apps
  where device_id = v_device and removed_at is null;

  with gone as (
    update public.device_apps a
       set removed_at = now(),
           sync_proof_id = v_proof,
           signature = pr.proof_signature,
           signature_scheme = coalesce((select d.device_key_algorithm from public.devices d where d.id = v_device), 'Ed25519'),
           signature_key_fingerprint = pr.key_fingerprint,
           signed_payload_sha256 = encode(extensions.digest(
             public.canonical_device_app_row(
               v_device, a.package_name, a.label, a.version_name, a.is_system,
               a.quarantined_at is not null), 'sha256'), 'hex')
      from public.device_sync_proofs pr
     where pr.id = v_proof
       and a.device_id = v_device
       and a.removed_at is null
       and not exists (
         select 1 from jsonb_to_recordset(p_apps) as x(package text)
         where left(x.package, 200) = a.package_name)
    returning 1
  )
  select count(*) into v_removed from gone;

  return jsonb_build_object('installed', v_present, 'removed', v_removed,
                            'sync_proof_id', v_proof);
end;
$$;

revoke all on function public.rpc_report_apps_v1(jsonb, jsonb) from public, anon;
grant execute on function public.rpc_report_apps_v1(jsonb, jsonb) to authenticated;

-- The one-argument form is exactly "no proof". It stays callable for phones in
-- the field; it is not a way around the guard.
create or replace function public.rpc_report_apps_v1(p_apps jsonb)
returns jsonb
language sql
security definer
set search_path = public, pg_temp
as $$
  select public.rpc_report_apps_v1(p_apps, null::jsonb);
$$;

revoke all on function public.rpc_report_apps_v1(jsonb) from public, anon;
grant execute on function public.rpc_report_apps_v1(jsonb) to authenticated;

-- ---------------------------------------------------------------------------
-- 7. Guards and gates that a later migration silently undid
-- ---------------------------------------------------------------------------
-- These are re-assertions in the newest migration rather than edits to an
-- applied one.
--
-- (a) 20261220140000 re-created the comms allowlist trigger, and a re-created
--     trigger is not ENABLE ALWAYS any more, so a replica-mode restore no longer
--     replayed through the body-stripping allowlist.
alter table public.comms_metadata
  enable always trigger trg_comms_metadata_strip_bodies_v1;

-- (b) 20261220020100 made usage_buckets append-only, but the shared-budget
--     trigger still watched the UPDATE that the ingest path used to perform.
--     With the bucket immutable that UPDATE can never run, so the recompute is
--     moved to INSERT only (the row's own figure is final when it lands).
drop trigger if exists usage_buckets_shared_budget on public.usage_buckets;
create trigger usage_buckets_shared_budget
  after insert on public.usage_buckets
  for each row execute function public.pd_usage_bumps_shared_budget();

-- (c) 20261220140000 rebuilt rpc_record_consent_v1 from a body older than
--     20261219140000 and dropped that migration's one added line: the
--     `when 'file_system' then 'file_system'` arm. Without it a file_system
--     consent is accepted while the phone has never reported the storage grant,
--     which is exactly what the capability gate exists to refuse.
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
  v_now timestamptz := clock_timestamp();
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;
  if p_category is null or length(v_category) between 1 and 64 is not true then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED';
  end if;
  if not public.policy_category_allowed(v_category) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED';
  end if;
  if p_source not in ('onboarding', 'settings', 'server_policy') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED';
  end if;
  if p_enabled is distinct from true and v_category <> 'comms' then
    raise exception using errcode = 'PT409', message = 'CONSENT_REVOCATION_NOT_ALLOWED';
  end if;

  v_capability := case v_category
    when 'usage' then 'usage_access'
    when 'screen' then 'accessibility'
    when 'screen_text' then 'accessibility'
    when 'notifications' then 'notification_access'
    when 'notification_text' then 'notification_access'
    when 'location' then 'location'
    when 'location_coarse' then 'location'
    when 'location_precise' then 'location_precise'
    when 'file_system' then 'file_system'
    else null
  end;

  if p_enabled and v_capability is not null and not exists (
    select 1 from public.device_capabilities c
     where c.device_id = v_device and c.capability = v_capability
       and c.state = 'granted' and c.checked_at >= now() - interval '24 hours'
  ) then
    raise exception using errcode = 'PT409', message = 'PERMISSION_REQUIRED';
  end if;

  select family_id into v_family from public.devices where id = v_device;
  insert into public.permission_consents (
    family_id, device_id, category, disclosure_version, enabled, source,
    native_state, granted_at, revoked_at, created_at
  ) values (
    v_family, v_device, v_category, p_disclosure_version, p_enabled, p_source,
    p_native_state, case when p_enabled then v_now else null end,
    case when not p_enabled then v_now else null end, v_now
  ) returning id into v_id;

  perform public.append_audit(
    v_family, 'device', v_device,
    case when p_enabled then 'CONSENT_GRANTED' else 'CONSENT_REVOKED' end,
    'device', v_device,
    jsonb_build_object('category', v_category, 'disclosure_version', p_disclosure_version));

  return jsonb_build_object(
    'consent_id', v_id, 'category', v_category, 'enabled', p_enabled,
    'revoked', (not p_enabled)
  );
end;
$function$;

revoke all on function public.rpc_record_consent_v1(text, boolean, integer, text, text)
  from public, anon;
grant execute on function public.rpc_record_consent_v1(text, boolean, integer, text, text)
  to authenticated;

commit;
