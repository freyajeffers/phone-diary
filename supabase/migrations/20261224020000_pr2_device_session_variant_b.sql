-- PR2 Variant B: one-use device-session nonces.
-- The nonce table is intentionally inaccessible to client roles; the only entry point
-- is the service-role SECURITY DEFINER claim RPC below.

create table public.device_session_nonces (
  device_id uuid not null references public.devices(id) on delete cascade,
  nonce text not null,
  expires_at timestamptz not null,
  created_at timestamptz not null default now(),
  primary key (device_id, nonce)
);

create index device_session_nonces_expiry_idx
  on public.device_session_nonces (expires_at);

alter table public.device_session_nonces enable row level security;
revoke all on public.device_session_nonces from public, anon, authenticated, service_role;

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
volatile
security definer
set search_path = ''
as $$
declare
  v_device public.devices%rowtype;
  v_expires_at timestamptz;
begin
  if p_device_id is null
     or p_install_id is null
     or pg_catalog.btrim(p_install_id) = ''
     or p_nonce is null
     or p_nonce = ''
     or p_ttl_seconds is null
     or p_ttl_seconds < 1
     or p_ttl_seconds > 3600 then
    raise exception using errcode = 'PT403', message = 'DEVICE_REVOKED';
  end if;

  select d.*
    into v_device
    from public.devices d
   where d.id = p_device_id
   for update;

  if not found
     or v_device.install_id is distinct from pg_catalog.btrim(p_install_id)
     or v_device.enrollment_state is distinct from 'active'
     or v_device.revoked_at is not null
     or v_device.tombstone_kind is not null
     or v_device.user_id is null
     or v_device.public_key_pem is null then
    raise exception using errcode = 'PT403', message = 'DEVICE_REVOKED';
  end if;

  delete from public.device_session_nonces
   where expires_at <= pg_catalog.clock_timestamp();

  v_expires_at := pg_catalog.clock_timestamp()
    + (p_ttl_seconds::text || ' seconds')::interval;

  insert into public.device_session_nonces(device_id, nonce, expires_at)
  values (p_device_id, p_nonce, v_expires_at)
  on conflict (device_id, nonce) do nothing;

  if not found then
    raise exception using errcode = 'PT409', message = 'NONCE_REPLAYED';
  end if;

  user_id := v_device.user_id;
  public_key_pem := v_device.public_key_pem;
  device_key_algorithm := v_device.device_key_algorithm;
  return next;
end;
$$;

revoke all on function public.rpc_claim_device_session_nonce_v1(uuid, text, text, integer)
  from public, anon, authenticated;
grant execute on function public.rpc_claim_device_session_nonce_v1(uuid, text, text, integer)
  to service_role;

notify pgrst, 'reload schema';
