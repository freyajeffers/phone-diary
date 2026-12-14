-- KB-S0-4A4 — parent-authorized recovery of an existing device
--
-- Recovery is deliberately not pairing: the authorization names one existing device
-- row and the consuming phone must prove the same install_id. The row, policy, policy
-- history, acknowledgements and local state are never replaced or reset.

-- The plaintext code must be reusable when a parent reloads the page, but must not be
-- recoverable from a database dump. Encrypt it with the host-only key; code_hash remains
-- the lookup and one-way audit-safe representation.
alter table public.host_secrets drop constraint if exists host_secrets_name_check;
alter table public.host_secrets add constraint host_secrets_name_check check (
  name in ('breakglass_kek', 'deletion_receipt_key', 'attestation_secret', 'recovery_code_key')
);
insert into public.host_secrets (name, secret)
values ('recovery_code_key', encode(extensions.gen_random_bytes(32), 'hex'))
on conflict (name) do nothing;

create table public.device_recovery_authorizations (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  device_id uuid not null references public.devices(id) on delete cascade,
  code_hash text not null unique check (code_hash ~ '^[0-9a-f]{64}$'),
  code_ciphertext bytea not null,
  created_by uuid not null references public.users(id),
  created_at timestamptz not null default now(),
  expires_at timestamptz not null,
  consumed_at timestamptz,
  consumed_by uuid,
  revoked_at timestamptz,
  superseded_by uuid references public.device_recovery_authorizations(id),
  check (consumed_at is null or revoked_at is null)
);

create index device_recovery_authorizations_open_idx
  on public.device_recovery_authorizations (device_id, expires_at)
  where consumed_at is null and revoked_at is null;

alter table public.device_recovery_authorizations enable row level security;
revoke all on public.device_recovery_authorizations from public, anon, authenticated;

-- A valid code is returned rather than replaced unless the caller explicitly asks for
-- replacement. Replacement revokes the old row and records the successor relationship.
create or replace function public.rpc_create_device_recovery_code_v1(
  p_family uuid,
  p_device uuid,
  p_minutes integer default 15,
  p_replace boolean default false
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid := public.ensure_user();
  v_device public.devices;
  v_existing public.device_recovery_authorizations;
  v_code text;
  v_expires timestamptz;
  v_id uuid;
  v_had_existing boolean := false;
begin
  perform public.require_family_role(p_family, array['owner', 'parent']);
  if p_minutes not between 5 and 60 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED';
  end if;

  select * into v_device from public.devices where id = p_device for update;
  if not found or v_device.family_id <> p_family then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  if v_device.enrollment_state in ('wiped', 'revoked') then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE';
  end if;

  select * into v_existing
    from public.device_recovery_authorizations
   where device_id = p_device
     and consumed_at is null
     and revoked_at is null
     and expires_at > now()
   order by created_at desc
   limit 1
   for update;

  if found and not p_replace then
    return jsonb_build_object(
      'code', extensions.pgp_sym_decrypt(v_existing.code_ciphertext, public.pd_host_secret('recovery_code_key')),
      'expires_at', v_existing.expires_at,
      'family_id', p_family,
      'device_id', p_device,
      'model', v_device.model,
      'nickname', v_device.nickname,
      'reused', true);
  end if;

  if found then
    v_had_existing := true;
    update public.device_recovery_authorizations
       set revoked_at = now()
     where id = v_existing.id;
  end if;

  v_code := upper(encode(extensions.gen_random_bytes(10), 'hex'));
  v_expires := now() + make_interval(mins => p_minutes);
  insert into public.device_recovery_authorizations (
    family_id, device_id, code_hash, code_ciphertext, created_by, expires_at
  ) values (
    p_family, p_device, encode(extensions.digest(v_code, 'sha256'), 'hex'),
    extensions.pgp_sym_encrypt(v_code, public.pd_host_secret('recovery_code_key'), 'cipher-algo=aes256'),
    v_user, v_expires
  ) returning id into v_id;

  if v_had_existing then
    update public.device_recovery_authorizations set superseded_by = v_id where id = v_existing.id;
  end if;

  perform public.append_audit(
    p_family, 'user', v_user, 'CREATE_DEVICE_RECOVERY_CODE', 'device', p_device,
    jsonb_build_object('expires_at', v_expires, 'replaced', p_replace and v_existing.id is not null));

  return jsonb_build_object(
    'code', v_code, 'expires_at', v_expires, 'family_id', p_family,
    'device_id', p_device, 'model', v_device.model, 'nickname', v_device.nickname,
    'reused', false);
end;
$$;

revoke all on function public.rpc_create_device_recovery_code_v1(uuid, uuid, integer, boolean) from public, anon;
grant execute on function public.rpc_create_device_recovery_code_v1(uuid, uuid, integer, boolean) to authenticated;

-- A freshly installed app has an anonymous authenticated session. The code, not the
-- session, authorizes the exact device; install_id is a second continuity check and is
-- never used to locate or adopt a row.
create or replace function public.rpc_consume_device_recovery_v1(
  p_code text,
  p_nickname text,
  p_public_key_pem text,
  p_key_fingerprint text,
  p_install_id text
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid := public.ensure_user('Device');
  v_auth public.device_recovery_authorizations;
  v_device public.devices;
  v_hash text := encode(extensions.digest(upper(btrim(coalesce(p_code, ''))), 'sha256'), 'hex');
  v_nickname text := btrim(coalesce(p_nickname, ''));
begin
  if auth.uid() is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;
  if length(v_nickname) not between 1 and 60 or p_public_key_pem is null
     or length(p_public_key_pem) < 32
     or p_public_key_pem not like '-----BEGIN PUBLIC KEY-----%'
     or p_key_fingerprint is null or length(p_key_fingerprint) < 16
     or p_install_id is null or length(btrim(p_install_id)) < 8 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED';
  end if;

  select * into v_auth
    from public.device_recovery_authorizations
   where code_hash = v_hash
   for update;
  if not found or v_auth.revoked_at is not null or v_auth.consumed_at is not null
     or v_auth.expires_at <= now() then
    raise exception using errcode = 'PT410', message = 'EXPIRED';
  end if;

  select * into v_device from public.devices where id = v_auth.device_id for update;
  if not found or v_device.family_id <> v_auth.family_id then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE';
  end if;
  if v_device.install_id is null or v_device.install_id <> btrim(p_install_id) then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE';
  end if;
  -- An install identifier is continuity evidence, never an adoption selector.  A
  -- duplicate in another family is ambiguous and must not be silently accepted.
  if exists (
    select 1 from public.devices d
     where d.install_id = btrim(p_install_id)
       and d.id <> v_device.id
  ) then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE';
  end if;
  if exists (
    select 1 from public.devices d
     where d.family_id = v_device.family_id
       and d.key_fingerprint = p_key_fingerprint
       and d.id <> v_device.id
  ) then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE';
  end if;

  update public.devices
     set user_id = v_user,
         nickname = v_nickname,
         public_key_pem = p_public_key_pem,
         key_fingerprint = p_key_fingerprint,
         enrollment_state = 'active',
         revoked_at = null,
         revoked_by = null
   where id = v_device.id;

  update public.device_recovery_authorizations
     set consumed_at = now(), consumed_by = v_user
   where id = v_auth.id;

  perform public.append_audit(
    v_auth.family_id, 'device', v_user, 'RECOVER_DEVICE', 'device', v_device.id,
    jsonb_build_object('recovery_id', v_auth.id, 'install_id', p_install_id));

  return jsonb_build_object(
    'device_id', v_device.id, 'family_id', v_device.family_id,
    'family_name', (select f.name from public.families f where f.id = v_device.family_id),
    'enrollment_state', 'active', 'recovered', true);
end;
$$;

revoke all on function public.rpc_consume_device_recovery_v1(text, text, text, text, text) from public;
grant execute on function public.rpc_consume_device_recovery_v1(text, text, text, text, text) to authenticated;

notify pgrst, 'reload schema';
