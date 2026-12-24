-- Hardware-key device session recovery (Variant B).
--
-- Keeps all existing device RPCs and current_device_id() unchanged while
-- allowing the device-session Edge Function to mint a fresh GoTrue session
-- for an enrolled device's existing user_id after verifying its hardware key.

-- 1. Preserve anonymous-user guards when a device user is upgraded lazily to a
--    synthetic RFC 2606 @device.invalid email for server-side magiclink minting.
create or replace function public.pd_is_anonymous()
returns boolean
language sql
stable
set search_path = pg_catalog, public
as $$
  select
    coalesce((auth.jwt() ->> 'is_anonymous')::boolean, false)
    or coalesce((auth.jwt() ->> 'email') like 'device-%@device.invalid', false);
$$;

create or replace function public.pd_user_is_anonymous(p_user uuid)
returns boolean
language sql
stable
security definer
set search_path = pg_catalog, public
as $$
  select coalesce(
    (
      select
        coalesce((pg_catalog.to_jsonb(u) ->> 'is_anonymous')::boolean, false)
        or coalesce(u.email like 'device-%@device.invalid', false)
      from auth.users u
      where u.id = p_user
    ),
    false
  );
$$;

revoke all on function public.pd_user_is_anonymous(uuid) from public, anon, authenticated;
grant execute on function public.pd_user_is_anonymous(uuid) to service_role;

-- 2. Short-lived replay-protection nonces for signed device-session requests.
--    RLS is enabled with zero client policies so only service_role may access it.
create table if not exists public.device_session_nonces (
  device_id uuid not null references public.devices(id) on delete cascade,
  nonce text not null,
  expires_at timestamptz not null,
  created_at timestamptz not null default now(),
  primary key (device_id, nonce)
);

create index if not exists device_session_nonces_expires_idx
  on public.device_session_nonces (expires_at);

alter table public.device_session_nonces enable row level security;

-- 3. Atomically validate an active, non-revoked device + install_id + fresh nonce.
create or replace function public.rpc_claim_device_session_nonce_v1(
  p_device_id uuid,
  p_install_id text,
  p_nonce text,
  p_ttl_seconds integer default 600
)
returns table (
  user_id uuid,
  public_key_pem text,
  device_key_algorithm text
)
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
  v_device record;
  v_inserted integer;
  v_ttl integer;
begin
  if p_nonce is null or pg_catalog.length(p_nonce) < 16 or pg_catalog.length(p_nonce) > 128 then
    raise exception 'INVALID_NONCE' using errcode = '22023';
  end if;

  select d.user_id, d.public_key_pem, d.device_key_algorithm,
         d.enrollment_state, d.revoked_at, d.tombstone_kind, d.install_id
    into v_device
    from public.devices d
   where d.id = p_device_id;

  if not found
     or v_device.enrollment_state <> 'active'
     or v_device.revoked_at is not null
     or v_device.tombstone_kind is not null
     or v_device.install_id is distinct from p_install_id
     or v_device.public_key_pem is null
  then
    raise exception 'DEVICE_REVOKED' using errcode = 'PT403';
  end if;

  delete from public.device_session_nonces
   where expires_at < now();

  v_ttl := greatest(60, least(coalesce(p_ttl_seconds, 600), 1800));

  insert into public.device_session_nonces (device_id, nonce, expires_at)
  values (p_device_id, p_nonce, now() + pg_catalog.make_interval(secs => v_ttl))
  on conflict do nothing;

  get diagnostics v_inserted = row_count;
  if v_inserted = 0 then
    raise exception 'NONCE_REPLAYED' using errcode = 'PT409';
  end if;

  return query
    select v_device.user_id, v_device.public_key_pem, v_device.device_key_algorithm;
end;
$$;

revoke all on function public.rpc_claim_device_session_nonce_v1(uuid, text, text, integer)
  from public, anon, authenticated;
grant execute on function public.rpc_claim_device_session_nonce_v1(uuid, text, text, integer)
  to service_role;
