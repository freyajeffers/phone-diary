-- push_endpoints — UnifiedPush instead of FCM
--
-- §19.1 / decision 1: no Google Play, so FCM is not dependable — a de-Googled
-- device has no Play Services at all. UnifiedPush inverts the model: the
-- device registers with whichever distributor the *user* chose (ntfy,
-- NextPush, …), and the server posts to the endpoint that distributor issues.
-- No Google account, no service-account secret, and the same code path works
-- for every distributor.
--
-- Push is still an accelerator, never load-bearing (§19.1): polling is the
-- default and every command remains fetchable through rpc_sync_v1. A device
-- with no distributor behaves exactly like one whose distributor is down.
--
-- Content: the wake payload carries no child data at all — it says "sync now"
-- and nothing else. The distributor therefore sees traffic metadata only, and
-- becomes no part of the trust boundary.

create table public.push_endpoints (
  device_id uuid primary key references public.devices(id) on delete cascade,
  family_id uuid not null references public.families(id) on delete cascade,
  distributor text not null check (length(distributor) between 1 and 64),
  endpoint text not null
    check (endpoint like 'https://%' and length(endpoint) between 12 and 2048),
  -- distributor bearer token where one is required (ntfy topics)
  auth_secret text check (auth_secret is null or length(auth_secret) between 8 and 512),
  -- WebPush encryption material (§RFC 8291), both or neither
  p256dh text check (p256dh is null or length(p256dh) between 40 and 200),
  auth text check (auth is null or length(auth) between 8 and 100),
  status text not null default 'active' check (status in ('active', 'disabled')),
  failure_count integer not null default 0 check (failure_count >= 0),
  last_success_at timestamptz,
  last_failure_at timestamptz,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  constraint push_endpoints_webpush_keys_paired
    check ((p256dh is null) = (auth is null))
);

comment on table public.push_endpoints is
  'UnifiedPush distributor endpoints. Content-free wake-ups only; the device fetches commands itself.';

create index push_endpoints_status_idx
  on public.push_endpoints (status) where status = 'active';

-- ---------------------------------------------------------------------------
-- Register: the device says where it can be reached
-- ---------------------------------------------------------------------------
create or replace function public.rpc_register_push_v1(
  p_distributor text,
  p_endpoint text,
  p_auth_secret text default null,
  p_p256dh text default null,
  p_auth text default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_distributor text := btrim(coalesce(p_distributor, ''));
  v_endpoint text := btrim(coalesce(p_endpoint, ''));
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if length(v_distributor) < 1 or length(v_distributor) > 64 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'distributor must be 1..64 characters';
  end if;

  -- A push endpoint is an HTTPS URL by definition; anything else is either a
  -- mistake or an attempt to make the server POST somewhere it should not.
  if v_endpoint not like 'https://%' or length(v_endpoint) < 12 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'endpoint must be an https URL';
  end if;

  if (p_p256dh is null) <> (p_auth is null) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'webpush keys must be supplied together';
  end if;

  select family_id into v_family from public.devices where id = v_device;

  insert into public.push_endpoints (
    device_id, family_id, distributor, endpoint, auth_secret, p256dh, auth
  ) values (
    v_device, v_family, v_distributor, v_endpoint,
    nullif(btrim(coalesce(p_auth_secret, '')), ''),
    nullif(btrim(coalesce(p_p256dh, '')), ''),
    nullif(btrim(coalesce(p_auth, '')), '')
  )
  on conflict (device_id) do update
    set distributor = excluded.distributor,
        endpoint = excluded.endpoint,
        auth_secret = excluded.auth_secret,
        p256dh = excluded.p256dh,
        auth = excluded.auth,
        status = 'active',
        failure_count = 0,
        updated_at = now();

  perform public.append_audit(
    v_family, 'device', v_device, 'REGISTER_PUSH', 'device', v_device,
    jsonb_build_object('distributor', v_distributor,
                       'encrypted', p_p256dh is not null));

  return jsonb_build_object('ok', true, 'distributor', v_distributor,
                            'encrypted', p_p256dh is not null);
end;
$$;

revoke all on function public.rpc_register_push_v1(text, text, text, text, text)
  from public, anon;
grant execute on function public.rpc_register_push_v1(text, text, text, text, text)
  to authenticated;

-- ---------------------------------------------------------------------------
-- Unregister: stop sending, e.g. when the user removes the distributor
-- ---------------------------------------------------------------------------
create or replace function public.rpc_unregister_push_v1()
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_count int;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  select family_id into v_family from public.devices where id = v_device;

  delete from public.push_endpoints where device_id = v_device;
  get diagnostics v_count = row_count;

  if v_count > 0 then
    perform public.append_audit(
      v_family, 'device', v_device, 'UNREGISTER_PUSH', 'device', v_device, '{}'::jsonb);
  end if;

  return jsonb_build_object('ok', true, 'removed', v_count);
end;
$$;

revoke all on function public.rpc_unregister_push_v1() from public, anon;
grant execute on function public.rpc_unregister_push_v1() to authenticated;

-- ---------------------------------------------------------------------------
-- Row-level security: the endpoint holds a bearer token, so only the device
-- itself may read it. Not even the parent sees these rows.
-- ---------------------------------------------------------------------------
alter table public.push_endpoints enable row level security;

create policy push_endpoints_own_device on public.push_endpoints
  for select to authenticated
  using (device_id = public.current_device_id());

revoke all on public.push_endpoints from anon, authenticated;
grant select on public.push_endpoints to authenticated;
