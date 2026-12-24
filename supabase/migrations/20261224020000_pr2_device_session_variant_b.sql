-- PR2 Variant B: one-use device session nonces; client roles never access the table.
create or replace function public.pd_is_anonymous() returns boolean language sql stable security definer set search_path = pg_catalog, public as $$
  select coalesce((auth.jwt() ->> 'is_anonymous')::boolean, false) or coalesce((auth.jwt() ->> 'email') ilike 'device-%@device.invalid', false);
$$;
revoke all on function public.pd_is_anonymous() from public, anon, authenticated;
grant execute on function public.pd_is_anonymous() to service_role;

create or replace function public.pd_user_is_anonymous(p_user uuid) returns boolean language sql stable security definer set search_path = pg_catalog, public as $$
  select coalesce((select (to_jsonb(u) ->> 'is_anonymous')::boolean from auth.users u where u.id = p_user), false)
      or coalesce((select u.email ilike 'device-%@device.invalid' from auth.users u where u.id = p_user), false);
$$;
revoke all on function public.pd_user_is_anonymous(uuid) from public, anon, authenticated;
grant execute on function public.pd_user_is_anonymous(uuid) to service_role;

create table public.device_session_nonces (
  id uuid primary key default gen_random_uuid(), nonce_hash bytea not null unique,
  install_id text not null, device_id uuid references public.devices(id) on delete cascade,
  issued_at timestamptz not null default now(), expires_at timestamptz not null,
  claimed_at timestamptz, revoked_at timestamptz,
  check (length(install_id) between 8 and 200), check (expires_at > issued_at)
);
create index device_session_nonces_active_idx on public.device_session_nonces (install_id, expires_at)
  where claimed_at is null and revoked_at is null;
alter table public.device_session_nonces enable row level security;
revoke all on public.device_session_nonces from public, anon, authenticated, service_role;

create or replace function public.rpc_claim_device_session_nonce_v1(p_nonce_hash bytea, p_install_id text, p_device_id uuid default null)
returns jsonb language plpgsql volatile security definer set search_path = pg_catalog, public as $$
declare v_row public.device_session_nonces;
begin
  if p_nonce_hash is null or octet_length(p_nonce_hash) <> 32 or p_install_id is null or length(btrim(p_install_id)) < 8 then
    return jsonb_build_object('ok', false, 'status', 'invalid');
  end if;
  update public.device_session_nonces n set claimed_at = clock_timestamp()
    where n.nonce_hash = p_nonce_hash and n.install_id = btrim(p_install_id)
      and (p_device_id is null or n.device_id = p_device_id) and n.claimed_at is null
      and n.revoked_at is null and n.expires_at > clock_timestamp()
    returning n.* into v_row;
  if found then return jsonb_build_object('ok', true, 'status', 'claimed', 'nonce_id', v_row.id, 'device_id', v_row.device_id, 'expires_at', v_row.expires_at); end if;
  if exists (select 1 from public.device_session_nonces n where n.nonce_hash = p_nonce_hash and n.install_id = btrim(p_install_id) and (p_device_id is null or n.device_id = p_device_id)) then
    return jsonb_build_object('ok', false, 'status', 'replay_or_inactive');
  end if;
  return jsonb_build_object('ok', false, 'status', 'mismatch');
end; $$;
revoke all on function public.rpc_claim_device_session_nonce_v1(bytea,text,uuid) from public, anon, authenticated;
grant execute on function public.rpc_claim_device_session_nonce_v1(bytea,text,uuid) to service_role;

create or replace function public.rpc_device_session_context_v1(p_install_id text, p_device_id uuid) returns jsonb language sql stable security definer set search_path = pg_catalog, public as $$
  select case when d.id is null or d.enrollment_state <> 'active' then jsonb_build_object('ok',false,'status','mismatch') else jsonb_build_object('ok',true,'device_id',d.id,'install_id',d.install_id,'public_key_pem',d.public_key_pem,'signature_scheme',coalesce(d.device_key_algorithm,'Ed25519')) end
  from (select 1) s left join public.devices d on d.id=p_device_id and d.install_id=btrim(p_install_id);
$$;
revoke all on function public.rpc_device_session_context_v1(text,uuid) from public, anon, authenticated;
grant execute on function public.rpc_device_session_context_v1(text,uuid) to service_role;

create or replace function public.rpc_attach_device_session_user_v1(p_install_id text, p_user uuid) returns jsonb language plpgsql volatile security definer set search_path = pg_catalog, public as $$
declare v_device public.devices;
begin
  select d.* into v_device from public.devices d where d.install_id=btrim(p_install_id) and d.enrollment_state='active' order by d.created_at desc limit 1 for update;
  if not found then return jsonb_build_object('ok',false,'status','mismatch'); end if;
  update public.devices set user_id=p_user where id=v_device.id;
  return jsonb_build_object('ok',true,'device_id',v_device.id,'user_id',p_user);
end; $$;
revoke all on function public.rpc_attach_device_session_user_v1(text,uuid) from public, anon, authenticated;
grant execute on function public.rpc_attach_device_session_user_v1(text,uuid) to service_role;
notify pgrst, 'reload schema';
