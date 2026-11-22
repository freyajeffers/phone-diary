-- time_requests — the child's side of the bargain
--
-- The block screen tells a child to ask a parent, and until now there was no
-- way to ask. This is the smallest honest mechanism: the device files a request,
-- the parent sees it in the portal and answers, and an approval becomes a
-- bonus_time command the device can act on.
--
-- Deliberately not a chat: one open request per app at a time, a bounded
-- duration, and a server-side record of who answered. A child who asks ten
-- times in a row gets one row, not a notification flood.

create table public.time_requests (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  device_id uuid not null references public.devices(id) on delete cascade,
  package_name text not null check (length(package_name) between 1 and 200),
  minutes_requested integer not null check (minutes_requested between 5 and 120),
  note text check (note is null or length(note) <= 200),
  state text not null default 'pending'
    check (state in ('pending', 'approved', 'denied', 'expired')),
  created_at timestamptz not null default now(),
  resolved_at timestamptz,
  resolved_by uuid references public.users(id),
  granted_command_id uuid references public.commands(id) on delete set null
);

create index time_requests_device_state_idx
  on public.time_requests (device_id, state, created_at desc);

-- One open request per app per device: asking again replaces nothing, it is
-- simply refused, so the parent's queue cannot be flooded from the device.
create unique index time_requests_one_pending_per_app
  on public.time_requests (device_id, package_name)
  where state = 'pending';

comment on table public.time_requests is
  'Device-initiated requests for more time; approval issues a bonus_time command.';

-- ---------------------------------------------------------------------------
-- The device asks
-- ---------------------------------------------------------------------------
create or replace function public.rpc_request_time_v1(
  p_package text,
  p_minutes integer default 15,
  p_note text default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_id uuid;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if p_package is null or length(btrim(p_package)) = 0 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'package required';
  end if;

  if p_minutes not between 5 and 120 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'minutes must be between 5 and 120';
  end if;

  select family_id into v_family from public.devices where id = v_device;

  if exists (
    select 1 from public.time_requests
    where device_id = v_device and package_name = btrim(p_package) and state = 'pending'
  ) then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'a request for this app is already waiting for an answer';
  end if;

  insert into public.time_requests (family_id, device_id, package_name, minutes_requested, note)
  values (v_family, v_device, btrim(p_package), p_minutes, nullif(btrim(coalesce(p_note, '')), ''))
  returning id into v_id;

  perform public.append_audit(
    v_family, 'device', v_device, 'REQUEST_TIME', 'request', v_id,
    jsonb_build_object('package', p_package, 'minutes', p_minutes));

  return jsonb_build_object('request_id', v_id, 'state', 'pending');
end;
$$;

revoke all on function public.rpc_request_time_v1(text, integer, text) from public, anon;
grant execute on function public.rpc_request_time_v1(text, integer, text) to authenticated;

-- ---------------------------------------------------------------------------
-- The parent answers; approval becomes an actionable command
-- ---------------------------------------------------------------------------
create or replace function public.rpc_resolve_time_request_v1(
  p_request uuid,
  p_approve boolean,
  p_minutes integer default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid;
  v_request public.time_requests;
  v_minutes integer;
  v_command uuid;
  v_expires timestamptz;
begin
  select * into v_request from public.time_requests where id = p_request for update;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  v_user := public.ensure_user();
  perform public.require_family_role(v_request.family_id, array['owner', 'parent']);

  if v_request.state <> 'pending' then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'already ' || v_request.state;
  end if;

  if not p_approve then
    update public.time_requests
       set state = 'denied', resolved_at = now(), resolved_by = v_user
     where id = p_request;

    perform public.append_audit(
      v_request.family_id, 'user', v_user, 'DENY_TIME_REQUEST', 'request', p_request, '{}'::jsonb);

    return jsonb_build_object('state', 'denied');
  end if;

  -- A parent may grant less than was asked, but not more than the ceiling.
  v_minutes := coalesce(p_minutes, v_request.minutes_requested);
  if v_minutes not between 5 and 120 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'granted minutes must be between 5 and 120';
  end if;

  v_expires := now() + interval '24 hours';

  insert into public.commands (family_id, device_id, kind, payload, issued_by, expires_at)
  values (
    v_request.family_id,
    v_request.device_id,
    'bonus_time',
    jsonb_build_object(
      'package', v_request.package_name,
      'minutes', v_minutes,
      'request_id', v_request.id),
    v_user,
    v_expires
  )
  returning id into v_command;

  update public.time_requests
     set state = 'approved', resolved_at = now(), resolved_by = v_user,
         granted_command_id = v_command
   where id = p_request;

  perform public.append_audit(
    v_request.family_id, 'user', v_user, 'APPROVE_TIME_REQUEST', 'request', p_request,
    jsonb_build_object('minutes', v_minutes, 'command_id', v_command));

  return jsonb_build_object('state', 'approved', 'command_id', v_command, 'minutes', v_minutes);
end;
$$;

revoke all on function public.rpc_resolve_time_request_v1(uuid, boolean, integer) from public, anon;
grant execute on function public.rpc_resolve_time_request_v1(uuid, boolean, integer) to authenticated;

-- ---------------------------------------------------------------------------
-- Row-level security: the family sees its requests, the device sees its own
-- ---------------------------------------------------------------------------
alter table public.time_requests enable row level security;

create policy time_requests_read on public.time_requests
  for select to authenticated
  using (public.is_family_member(family_id) or device_id = public.current_device_id());

revoke all on public.time_requests from anon, authenticated;
grant select on public.time_requests to authenticated;
