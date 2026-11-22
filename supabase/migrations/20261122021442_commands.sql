-- commands — pause, resume, bonus time, data requests, policy refresh
--
-- §14.9: a command is issued once with a nonce and a TTL, transitions through
-- an explicit state machine, and is acknowledged by the device separately from
-- being fetched. "Delivered" is not "applied"; only the device can say applied.

create table public.commands (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  device_id uuid not null references public.devices(id) on delete cascade,
  kind text not null check (kind in ('pause', 'resume', 'bonus_time', 'data_request',
                                     'deletion', 'policy_refresh')),
  payload jsonb not null default '{}'::jsonb,
  nonce uuid not null default gen_random_uuid(),
  issued_by uuid references public.users(id),
  issued_at timestamptz not null default now(),
  expires_at timestamptz not null,
  state text not null default 'queued'
    check (state in ('queued', 'delivered', 'applied', 'rejected', 'expired', 'cancelled')),
  applied_at timestamptz,
  rejection_code text,
  unique (device_id, nonce)
);

create index commands_device_state_idx on public.commands (device_id, state, expires_at);

comment on table public.commands is
  'State machine: queued -> delivered -> applied|rejected; queued|delivered -> cancelled|expired.';

-- ---------------------------------------------------------------------------
-- Transition guard: legal edges only, immutable columns otherwise (§17.4)
-- ---------------------------------------------------------------------------
create or replace function public.guard_command_transition()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_allowed text[] := array['state', 'applied_at', 'rejection_code'];
  v_before jsonb := to_jsonb(old) - v_allowed;
  v_after  jsonb := to_jsonb(new) - v_allowed;
begin
  if v_before <> v_after then
    raise exception using errcode = 'PT403', message = 'IMMUTABLE_COLUMNS';
  end if;

  if old.state = new.state then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'no-op transition on ' || old.state;
  end if;

  if not (
       (old.state = 'queued'    and new.state in ('delivered', 'cancelled', 'expired'))
    or (old.state = 'delivered' and new.state in ('applied', 'rejected', 'cancelled', 'expired'))
  ) then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = old.state || ' -> ' || new.state;
  end if;

  if new.state = 'applied' and new.applied_at is null then
    new.applied_at := now();
  end if;

  return new;
end;
$$;

create trigger commands_transition
  before update on public.commands
  for each row execute function public.guard_command_transition();

-- ---------------------------------------------------------------------------
-- Issue (§13.6): parent side
-- ---------------------------------------------------------------------------
create or replace function public.rpc_issue_command_v1(
  p_device uuid,
  p_kind text,
  p_payload jsonb default '{}'::jsonb,
  p_ttl_seconds integer default 3600
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_user uuid;
  v_id uuid;
  v_expires timestamptz;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  v_user := public.ensure_user();
  perform public.require_family_role(v_family, array['owner', 'parent']);

  if p_kind not in ('pause', 'resume', 'bonus_time', 'data_request', 'deletion', 'policy_refresh') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unknown command kind';
  end if;

  if p_ttl_seconds not between 60 and 86400 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'ttl must be between 60 and 86400 seconds';
  end if;

  v_expires := now() + make_interval(secs => p_ttl_seconds);

  insert into public.commands (family_id, device_id, kind, payload, issued_by, expires_at)
  values (v_family, p_device, p_kind, coalesce(p_payload, '{}'::jsonb), v_user, v_expires)
  returning id into v_id;

  perform public.append_audit(
    v_family, 'user', v_user, 'ISSUE_COMMAND', 'device', p_device,
    jsonb_build_object('command_id', v_id, 'kind', p_kind, 'expires_at', v_expires));

  return jsonb_build_object('command_id', v_id, 'expires_at', v_expires, 'state', 'queued');
end;
$$;

revoke all on function public.rpc_issue_command_v1(uuid, text, jsonb, integer) from public, anon;
grant execute on function public.rpc_issue_command_v1(uuid, text, jsonb, integer) to authenticated;

-- ---------------------------------------------------------------------------
-- Cancel (§13.6): issuer may cancel while still queued or delivered
-- ---------------------------------------------------------------------------
create or replace function public.rpc_cancel_command_v1(p_command uuid)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_user uuid;
begin
  select family_id into v_family from public.commands where id = p_command;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  v_user := public.ensure_user();
  perform public.require_family_role(v_family, array['owner', 'parent']);

  update public.commands
     set state = 'cancelled'
   where id = p_command
     and state in ('queued', 'delivered');

  if not found then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'command is no longer cancellable';
  end if;

  perform public.append_audit(
    v_family, 'user', v_user, 'CANCEL_COMMAND', 'command', p_command, '{}'::jsonb);

  return jsonb_build_object('ok', true, 'state', 'cancelled');
end;
$$;

revoke all on function public.rpc_cancel_command_v1(uuid) from public, anon;
grant execute on function public.rpc_cancel_command_v1(uuid) to authenticated;

-- ---------------------------------------------------------------------------
-- Fetch (§14.9): device side; fetching marks queued commands delivered
-- ---------------------------------------------------------------------------
create or replace function public.rpc_fetch_commands_v1()
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_result jsonb;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  -- expire anything past its TTL first, so it is never handed to the device
  update public.commands
     set state = 'expired'
   where device_id = v_device
     and state in ('queued', 'delivered')
     and expires_at <= now();

  update public.commands
     set state = 'delivered'
   where device_id = v_device
     and state = 'queued'
     and expires_at > now();

  select coalesce(jsonb_agg(jsonb_build_object(
           'command_id', id,
           'kind', kind,
           'payload', payload,
           'expires_at', expires_at
         ) order by issued_at), '[]'::jsonb)
    into v_result
  from public.commands
  where device_id = v_device
    and state = 'delivered'
    and expires_at > now();

  return v_result;
end;
$$;

revoke all on function public.rpc_fetch_commands_v1() from public, anon;
grant execute on function public.rpc_fetch_commands_v1() to authenticated;

-- ---------------------------------------------------------------------------
-- Acknowledge (§14.9): only applied or rejected, only by the owning device
-- ---------------------------------------------------------------------------
create or replace function public.rpc_ack_command_v1(
  p_command uuid,
  p_state text,
  p_rejection_code text default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if p_state not in ('applied', 'rejected') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'device may only report applied or rejected';
  end if;

  update public.commands
     set state = p_state,
         rejection_code = case when p_state = 'rejected' then p_rejection_code end
   where id = p_command
     and device_id = v_device
     and state in ('queued', 'delivered');

  if not found then
    -- either not this device's command, or no longer acknowledgeable
    if not exists (select 1 from public.commands where id = p_command and device_id = v_device) then
      raise exception using errcode = 'PT404', message = 'NOT_FOUND';
    end if;
    raise exception using errcode = 'PT410', message = 'EXPIRED',
      detail = 'command cannot be acknowledged in its current state';
  end if;

  return jsonb_build_object('ok', true, 'state', p_state);
end;
$$;

revoke all on function public.rpc_ack_command_v1(uuid, text, text) from public, anon;
grant execute on function public.rpc_ack_command_v1(uuid, text, text) to authenticated;

-- ---------------------------------------------------------------------------
-- Expiry sweep — run from pg_cron; also invoked at the top of fetch
-- ---------------------------------------------------------------------------
create or replace function public.job_expire_commands()
returns integer
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_count integer;
begin
  update public.commands
     set state = 'expired'
   where state in ('queued', 'delivered')
     and expires_at <= now();

  get diagnostics v_count = row_count;
  return v_count;
end;
$$;

revoke all on function public.job_expire_commands() from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- Sync now returns pending commands alongside the policy (§16)
-- ---------------------------------------------------------------------------
create or replace function public.rpc_sync_v1(p_envelope jsonb)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_events jsonb;
  v_usage jsonb;
  v_result_events jsonb := jsonb_build_object('accepted', 0, 'rejected', 0);
  v_result_usage jsonb := jsonb_build_object('accepted', 0, 'rejected', 0);
  v_policy jsonb;
  v_commands jsonb;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if jsonb_typeof(p_envelope) is distinct from 'object' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'envelope must be an object';
  end if;

  if octet_length(p_envelope::text) > 1048576 then
    raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE',
      detail = 'envelope exceeds 1 MB';
  end if;

  v_usage := p_envelope -> 'usage';
  if jsonb_typeof(v_usage) = 'array' and jsonb_array_length(v_usage) > 0 then
    v_result_usage := public.rpc_ingest_usage_v1(v_usage);
  end if;

  v_events := p_envelope -> 'events';
  if jsonb_typeof(v_events) = 'array' and jsonb_array_length(v_events) > 0 then
    v_result_events := public.rpc_ingest_events_v1(v_events);
  end if;

  if jsonb_typeof(p_envelope -> 'heartbeat') = 'object' then
    perform public.rpc_heartbeat_v1(p_envelope -> 'heartbeat');
  end if;

  v_policy := public.rpc_fetch_policy_v1();
  v_commands := public.rpc_fetch_commands_v1();

  return jsonb_build_object(
    'events', v_result_events,
    'usage', v_result_usage,
    'policy', v_policy,
    'commands', v_commands,
    'server_time', now()
  );
end;
$$;

-- ---------------------------------------------------------------------------
-- Row-level security
-- ---------------------------------------------------------------------------
alter table public.commands enable row level security;

create policy commands_read on public.commands
  for select to authenticated
  using (public.is_family_member(family_id) or device_id = public.current_device_id());

revoke all on public.commands from anon, authenticated;
grant select on public.commands to authenticated;
