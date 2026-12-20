-- Signed capture-block and app-inventory rows (S0-1A2 / R7-02).
--
-- PostgreSQL does not expose an Ed25519/ECDSA verifier.  The device remains the
-- cryptographic verifier; this migration enforces the server-side half of the
-- contract: the detached signature is bound to the registered key, the exact
-- canonical bytes, and the signed source object (policy revision or sync proof).
-- A signature copied from another device/source, a changed covered column, or a
-- missing/malformed signature therefore cannot become a stored row.
begin;

alter table public.app_capture_blocks
  add column if not exists signature text,
  add column if not exists signature_scheme text,
  add column if not exists signature_key_fingerprint text,
  add column if not exists signed_payload_sha256 text;

alter table public.device_apps
  add column if not exists signature text,
  add column if not exists signature_scheme text,
  add column if not exists signature_key_fingerprint text,
  add column if not exists signed_payload_sha256 text;

comment on column public.app_capture_blocks.signature is
  'Detached device/policy signature over canonical_app_capture_block_payload(); verified by the phone and source-binding trigger.';
comment on column public.device_apps.signature is
  'Detached K_device signature over canonical_device_app_payload(); verified by the phone and sync-proof binding trigger.';
comment on column public.app_capture_blocks.signed_payload_sha256 is
  'SHA-256 of the exact canonical payload covered by signature.';
comment on column public.device_apps.signed_payload_sha256 is
  'SHA-256 of the exact canonical payload covered by signature.';

create or replace function public.canonical_app_capture_block_payload(
  p_device_id uuid,
  p_package_name text,
  p_blocked_by uuid,
  p_created_at timestamptz
) returns text
language sql immutable
set search_path = public, pg_temp
as $$
  select jsonb_build_object(
    'device_id', p_device_id,
    'package_name', p_package_name,
    'blocked_by', p_blocked_by,
    'created_at', to_char(p_created_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
  )::text;
$$;

create or replace function public.canonical_device_app_payload(
  p_device_id uuid,
  p_package_name text,
  p_label text,
  p_version_name text,
  p_is_system boolean,
  p_first_seen_at timestamptz,
  p_last_seen_at timestamptz,
  p_removed_at timestamptz,
  p_sync_proof_id uuid
) returns text
language sql immutable
set search_path = public, pg_temp
as $$
  select jsonb_build_object(
    'device_id', p_device_id,
    'package_name', p_package_name,
    'label', p_label,
    'version_name', p_version_name,
    'is_system', p_is_system,
    'first_seen_at', to_char(p_first_seen_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
    'last_seen_at', to_char(p_last_seen_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
    'removed_at', case when p_removed_at is null then null else to_char(p_removed_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"') end,
    'sync_proof_id', p_sync_proof_id
  )::text;
$$;

revoke all on function public.canonical_app_capture_block_payload(uuid,text,uuid,timestamptz) from public, anon, authenticated;
revoke all on function public.canonical_device_app_payload(uuid,text,text,text,boolean,timestamptz,timestamptz,timestamptz,uuid) from public, anon, authenticated;
grant execute on function public.canonical_app_capture_block_payload(uuid,text,uuid,timestamptz) to service_role;
grant execute on function public.canonical_device_app_payload(uuid,text,text,text,boolean,timestamptz,timestamptz,timestamptz,uuid) to service_role;

create or replace function public.verify_app_capture_block_signature(
  p_device_id uuid,
  p_package_name text,
  p_blocked_by uuid,
  p_created_at timestamptz,
  p_signature text,
  p_signature_scheme text,
  p_signature_key_fingerprint text,
  p_signed_payload_sha256 text,
  p_policy_revision_id uuid default null
) returns boolean
language plpgsql stable security definer
set search_path = public, pg_temp
as $$
declare
  v_payload text;
  v_device_algorithm text;
  v_device_fingerprint text;
  v_policy_signature text;
  v_policy_key text;
begin
  if p_signature is null or p_signature !~ '^[A-Za-z0-9+/=_-]{64,}$' then return false; end if;
  if p_signature_scheme is null or p_signature_scheme not in ('Ed25519', 'ECDSA-P256') then return false; end if;
  select d.device_key_algorithm, d.key_fingerprint
    into v_device_algorithm, v_device_fingerprint
  from public.devices d where d.id = p_device_id;
  if v_device_fingerprint is null or p_signature_key_fingerprint is distinct from v_device_fingerprint then return false; end if;
  if p_signature_scheme is distinct from coalesce(v_device_algorithm, 'Ed25519') then return false; end if;
  v_payload := public.canonical_app_capture_block_payload(p_device_id, p_package_name, p_blocked_by, p_created_at);
  if p_signed_payload_sha256 is distinct from encode(extensions.digest(v_payload, 'sha256'), 'hex') then return false; end if;
  if p_policy_revision_id is null then return false; end if;
  select r.signature, r.signing_key_id into v_policy_signature, v_policy_key
  from public.policy_revisions r where r.id = p_policy_revision_id and r.device_id = p_device_id;
  if v_policy_signature is null or p_signature is distinct from v_policy_signature then return false; end if;
  return true;
end;
$$;

create or replace function public.verify_device_app_signature(
  p_device_id uuid,
  p_package_name text,
  p_label text,
  p_version_name text,
  p_is_system boolean,
  p_first_seen_at timestamptz,
  p_last_seen_at timestamptz,
  p_removed_at timestamptz,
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
  v_payload text;
  v_device_algorithm text;
  v_device_fingerprint text;
  v_proof public.device_sync_proofs;
begin
  if p_signature is null or p_signature !~ '^[A-Za-z0-9+/=_-]{64,}$' then return false; end if;
  if p_signature_scheme is null or p_signature_scheme not in ('Ed25519', 'ECDSA-P256') then return false; end if;
  select d.device_key_algorithm, d.key_fingerprint into v_device_algorithm, v_device_fingerprint
  from public.devices d where d.id = p_device_id;
  if v_device_fingerprint is null or p_signature_key_fingerprint is distinct from v_device_fingerprint then return false; end if;
  if p_signature_scheme is distinct from coalesce(v_device_algorithm, 'Ed25519') then return false; end if;
  select * into v_proof from public.device_sync_proofs p where p.id = p_sync_proof_id and p.device_id = p_device_id;
  if not found or v_proof.proof_signature is null then return false; end if;
  if v_proof.key_fingerprint is distinct from p_signature_key_fingerprint then return false; end if;
  if p_signature is distinct from v_proof.proof_signature then return false; end if;
  v_payload := public.canonical_device_app_payload(p_device_id, p_package_name, p_label, p_version_name, p_is_system, p_first_seen_at, p_last_seen_at, p_removed_at, p_sync_proof_id);
  return p_signed_payload_sha256 = encode(extensions.digest(v_payload, 'sha256'), 'hex');
end;
$$;

revoke all on function public.verify_app_capture_block_signature(uuid,text,uuid,timestamptz,text,text,text,text,uuid) from public, anon, authenticated;
revoke all on function public.verify_device_app_signature(uuid,text,text,text,boolean,timestamptz,timestamptz,timestamptz,uuid,text,text,text,text) from public, anon, authenticated;
grant execute on function public.verify_app_capture_block_signature(uuid,text,uuid,timestamptz,text,text,text,text,uuid) to service_role;
grant execute on function public.verify_device_app_signature(uuid,text,text,text,boolean,timestamptz,timestamptz,timestamptz,uuid,text,text,text,text) to service_role;

create or replace function public.guard_signed_capture_and_inventory()
returns trigger
language plpgsql security definer
set search_path = public, pg_temp
as $$
begin
  if tg_op = 'DELETE' then return old; end if;
  if tg_table_name = 'app_capture_blocks' then
    if not public.verify_app_capture_block_signature(new.device_id, new.package_name, new.blocked_by, new.created_at, new.signature, new.signature_scheme, new.signature_key_fingerprint, new.signed_payload_sha256, new.policy_revision_id) then
      raise exception using errcode = 'PT422', message = 'INVALID_RECORD_SIGNATURE', detail = 'app_capture_blocks signature is missing, malformed, source-mismatched, or does not cover the canonical payload';
    end if;
  else
    if not public.verify_device_app_signature(new.device_id, new.package_name, new.label, new.version_name, new.is_system, new.first_seen_at, new.last_seen_at, new.removed_at, new.sync_proof_id, new.signature, new.signature_scheme, new.signature_key_fingerprint, new.signed_payload_sha256) then
      raise exception using errcode = 'PT422', message = 'INVALID_RECORD_SIGNATURE', detail = 'device_apps signature is missing, malformed, wrong-key, or does not cover the canonical payload';
    end if;
  end if;
  return new;
end;
$$;

revoke all on function public.guard_signed_capture_and_inventory() from public, anon, authenticated;
drop trigger if exists app_capture_blocks_signature_guard on public.app_capture_blocks;
create trigger app_capture_blocks_signature_guard before insert or update on public.app_capture_blocks for each row execute function public.guard_signed_capture_and_inventory();
drop trigger if exists device_apps_signature_guard on public.device_apps;
create trigger device_apps_signature_guard before insert or update on public.device_apps for each row execute function public.guard_signed_capture_and_inventory();

commit;
