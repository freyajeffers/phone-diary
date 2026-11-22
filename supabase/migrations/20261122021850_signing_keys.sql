-- signing_keys — pinned Ed25519 public keys for policy envelopes
--
-- §19.3: the device verifies each policy envelope against a public key pinned
-- in the APK. Postgres has no Ed25519 primitive, so this table stores the
-- public half and tracks rotation; the private half lives only in the
-- sign-policy Edge Function's secrets. Publishing refuses keys that are not
-- active, so a retired key cannot be used to claim authenticity.

create table public.signing_keys (
  key_id text primary key check (key_id ~ '^[A-Za-z0-9._-]{3,64}$'),
  algorithm text not null default 'Ed25519' check (algorithm = 'Ed25519'),
  public_key_pem text not null,
  status text not null default 'active' check (status in ('active', 'retired', 'revoked')),
  created_at timestamptz not null default now(),
  retired_at timestamptz,
  constraint signing_keys_retired_has_timestamp
    check ((status = 'retired') = (retired_at is not null))
);

-- at most one active key, so "the active key" is unambiguous during rotation
create unique index signing_keys_single_active
  on public.signing_keys (status) where status = 'active';

comment on table public.signing_keys is
  'Ed25519 public keys. Private keys never leave the sign-policy function.';

-- ---------------------------------------------------------------------------
-- Transition guard: key material is immutable, rotation is one-way
-- ---------------------------------------------------------------------------
create or replace function public.guard_signing_key_transition()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  if (to_jsonb(new) - array['status', 'retired_at'])
     <> (to_jsonb(old) - array['status', 'retired_at']) then
    raise exception using errcode = 'PT403', message = 'IMMUTABLE_COLUMNS',
      detail = 'key material cannot be edited; publish a new key instead';
  end if;

  if old.status <> 'active' and new.status <> old.status then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = old.status || ' is terminal';
  end if;

  if new.status = 'retired' and new.retired_at is null then
    new.retired_at := now();
  end if;

  return new;
end;
$$;

create trigger signing_keys_transition
  before update on public.signing_keys
  for each row execute function public.guard_signing_key_transition();

-- ---------------------------------------------------------------------------
-- Devices fetch the active key so rotation does not require an app update
-- ---------------------------------------------------------------------------
create or replace function public.rpc_signing_key_v1()
returns jsonb
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select coalesce(
    (select jsonb_build_object(
              'key_id', key_id,
              'algorithm', algorithm,
              'public_key_pem', public_key_pem,
              'created_at', created_at)
       from public.signing_keys
      where status = 'active'),
    '{}'::jsonb);
$$;

revoke all on function public.rpc_signing_key_v1() from public, anon;
grant execute on function public.rpc_signing_key_v1() to authenticated;

-- ---------------------------------------------------------------------------
-- Publish now requires a key that is registered and active
-- ---------------------------------------------------------------------------
create or replace function public.rpc_publish_policy_v1(
  p_device uuid,
  p_expected_revision integer,
  p_body jsonb,
  p_signature text,
  p_signing_key_id text
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_user uuid;
  v_policy uuid;
  v_current integer;
  v_revision integer;
  v_hash text;
  v_check jsonb;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  v_user := public.ensure_user();
  perform public.require_family_role(v_family, array['owner', 'parent']);

  if p_signature is null or length(p_signature) < 16 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'signature required';
  end if;

  -- The server cannot verify Ed25519 here (no primitive in Postgres); the
  -- device is the enforcement point. What the server can do is refuse keys it
  -- has never registered or has since retired.
  if p_signing_key_id is null or not exists (
       select 1 from public.signing_keys
        where key_id = p_signing_key_id and status = 'active'
     ) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unknown or inactive signing key';
  end if;

  v_check := public.rpc_validate_policy_v1(p_device, p_body);
  if not (v_check ->> 'valid')::boolean then
    raise exception using errcode = 'PT422', message = 'POLICY_INVALID',
      detail = v_check::text;
  end if;

  -- Serialize concurrent publishes for this device.
  select id, current_revision into v_policy, v_current
  from public.policies
  where device_id = p_device
  for update;

  if not found then
    insert into public.policies (family_id, device_id, created_by)
    values (v_family, p_device, v_user)
    returning id, current_revision into v_policy, v_current;
  end if;

  if v_current <> p_expected_revision then
    raise exception using errcode = 'PT412', message = 'STALE_REVISION',
      detail = v_current::text;
  end if;

  v_revision := v_current + 1;
  v_hash := encode(extensions.digest(p_body::text, 'sha256'), 'hex');

  insert into public.policy_revisions (
    policy_id, family_id, device_id, revision, body, envelope,
    body_sha256, signature, signing_key_id, published_by
  ) values (
    v_policy, v_family, p_device, v_revision, p_body,
    jsonb_build_object(
      'policy_id', v_policy,
      'device_id', p_device,
      'revision', v_revision,
      'body_sha256', v_hash,
      'signature', p_signature,
      'key_id', p_signing_key_id,
      'issued_at', now()
    ),
    v_hash, p_signature, p_signing_key_id, v_user
  );

  update public.policies
     set current_revision = v_revision,
         status = 'published',
         updated_at = now()
   where id = v_policy;

  perform public.append_audit(
    v_family, 'user', v_user, 'PUBLISH_POLICY', 'device', p_device,
    jsonb_build_object('revision', v_revision, 'sha256', v_hash,
                       'key_id', p_signing_key_id));

  return jsonb_build_object('revision', v_revision, 'sha256', v_hash);
end;
$$;

revoke all on function public.rpc_publish_policy_v1(uuid, integer, jsonb, text, text)
  from public, anon;
grant execute on function public.rpc_publish_policy_v1(uuid, integer, jsonb, text, text)
  to authenticated;

-- ---------------------------------------------------------------------------
-- Row-level security: keys are public material, but only the owner writes
-- ---------------------------------------------------------------------------
alter table public.signing_keys enable row level security;

create policy signing_keys_read on public.signing_keys
  for select to authenticated using (true);

revoke all on public.signing_keys from anon, authenticated;
grant select on public.signing_keys to authenticated;
