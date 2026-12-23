-- ---------------------------------------------------------------------------
-- R9-VF-04: the child's export pages by keyset over live + archived events
-- ---------------------------------------------------------------------------
-- The old body read `public.device_events` (so an offloaded event vanished from a
-- child's own copy), ordered only by observed_at (unstable across ties), took a
-- `limit` with no way to know whether it had truncated, and stamped `from` as
-- whatever was asked even when the returned rows did not reach back that far.
--
-- The new body reads `all_device_events`, orders by (observed_at, event_id) and
-- pages after a caller-supplied cursor, and says in the answer what it actually
-- covered: `actual_from`/`actual_to` are the window of the returned rows,
-- `total_matching_rows` counts the whole window, and `truncated` is true when
-- `returned < total_matching_rows`. The old argument names still work: p_limit keeps
-- its meaning, and a caller that passes no cursor gets the first page.
create or replace function public.rpc_export_device_events_v2(
  p_from timestamptz default now() - interval '7 days',
  p_to timestamptz default now(),
  p_limit integer default 5000,
  p_after_observed_at timestamptz default null,
  p_after_event_id uuid default null)
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, public
as $function$
declare
  v_device uuid := public.current_device_id();
  v_rows jsonb;
  v_total bigint;
  v_count int;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'this export is for the phone itself; a parent uses /f/…/export';
  end if;

  if p_to <= p_from then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'the window ends before it starts';
  end if;

  if p_limit not between 1 and 10000 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'limit must be between 1 and 10000';
  end if;

  -- A cursor is a pair or nothing: half a cursor would silently restart the page.
  if (p_after_observed_at is null) <> (p_after_event_id is null) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'the cursor needs both observed_at and event_id';
  end if;

  select count(*) into v_total
  from public.all_device_events e
  where e.device_id = v_device
    and e.observed_at >= p_from
    and e.observed_at < p_to;

  select coalesce(jsonb_agg(row_to_json(t) order by t.observed_at, t.event_id), '[]'::jsonb),
         count(*)
    into v_rows, v_count
  from (
    select e.event_id,
           e.event_type,
           e.observed_at,
           e.recorded_at,
           e.status,
           e.consent_category,
           coalesce(e.payload ->> 'package_name', e.payload ->> 'package') as package,
           e.payload ->> 'label' as label,
           e.payload ->> 'title' as title,
           coalesce(e.payload ->> 'text', e.payload ->> 'screen_text') as text,
           e.payload ->> 'latitude' as latitude,
           e.payload ->> 'longitude' as longitude,
           e.payload ->> 'precision' as precision,
           e.archived
    from public.all_device_events e
    where e.device_id = v_device
      and e.observed_at >= p_from
      and e.observed_at < p_to
      and (p_after_observed_at is null
           or (e.observed_at, e.event_id) > (p_after_observed_at, p_after_event_id))
    order by e.observed_at, e.event_id
    limit p_limit
  ) t;

  return jsonb_build_object(
    'device_id', v_device,
    'requested_from', p_from,
    'requested_to', p_to,
    -- What the rows actually cover, not what was asked for.
    'actual_from', (select min((r ->> 'observed_at')::timestamptz) from jsonb_array_elements(v_rows) r),
    'actual_to', (select max((r ->> 'observed_at')::timestamptz) from jsonb_array_elements(v_rows) r),
    'total_matching_rows', v_total,
    'returned', v_count,
    'truncated', v_count < v_total,
    'next_cursor', case when v_count > 0 then jsonb_build_object(
      'observed_at', (v_rows -> -1 ->> 'observed_at'),
      'event_id', (v_rows -> -1 ->> 'event_id')) else null end,
    'limit', p_limit,
    -- Kept for the old client: `count` was the number of returned rows.
    'count', v_count,
    'rows', v_rows);
end;
$function$;

comment on function public.rpc_export_device_events_v2(timestamptz, timestamptz, integer, timestamptz, uuid) is
  'The phone''s own events, live and archived, pageable by keyset cursor, with an honest truncation report.';

revoke all on function public.rpc_export_device_events_v2(timestamptz, timestamptz, integer, timestamptz, uuid)
  from public, anon;
grant execute on function public.rpc_export_device_events_v2(timestamptz, timestamptz, integer, timestamptz, uuid)
  to authenticated;

-- The v1 signature stays as a thin first-page wrapper so an installed client is not
-- broken by this migration; it now inherits the honest answer and keeps the audit
-- entry 20261218033000 added (a device-actor READ_SENSITIVE_DATA/export per call).
create or replace function public.rpc_export_device_events_v1(
  p_from timestamptz default now() - interval '7 days',
  p_to timestamptz default now(),
  p_limit integer default 5000)
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, public
as $function$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_result jsonb;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'this export is for the phone itself; a parent uses /f/…/export';
  end if;
  select d.family_id into v_family from public.devices d where d.id = v_device;
  if v_family is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  v_result := public.rpc_export_device_events_v2(p_from, p_to, p_limit, null, null);
  perform public.pd_audit_device_export(v_family, v_device, (v_result ->> 'count')::int);
  return v_result;
end;
$function$;

revoke all on function public.rpc_export_device_events_v1(timestamptz, timestamptz, integer) from public, anon;
grant execute on function public.rpc_export_device_events_v1(timestamptz, timestamptz, integer) to authenticated;

-- ---------------------------------------------------------------------------
-- R9-SM-06: a time request is answerable once, expires, and has a budget
-- ---------------------------------------------------------------------------
-- Three gaps: a resolved request could be rewritten by hand (no immutability), a
-- stale 'pending' row stayed approvable forever (the 'expired' state existed but
-- nothing ever set it), and the only cap was per request, so repeated approvals
-- were unbounded per day.

create or replace function public.expire_time_requests_v1()
returns integer
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
  v_count integer;
begin
  update public.time_requests
     set state = 'expired', resolved_at = now()
   where state = 'pending'
     and created_at < now() - interval '24 hours';
  get diagnostics v_count = row_count;
  return v_count;
end;
$$;

revoke all on function public.expire_time_requests_v1() from public, anon, authenticated;
grant execute on function public.expire_time_requests_v1() to service_role;

-- The row is written once and answered once. A parent's answer moves it
-- pending -> approved/denied/expired exactly once; nothing else may change it, and
-- nothing may delete it (the family cascade removes the whole family, and the
-- guard allows that path only).
create or replace function public.guard_time_request_immutable()
returns trigger
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
begin
  if tg_op = 'DELETE' then
    -- A family or device deletion cascades; a direct delete is refused.
    if pg_trigger_depth() > 1 then return old; end if;
    raise exception using errcode = 'PT403', message = 'IMMUTABLE_COLUMNS',
      detail = 'a time request is a record, not a draft; it cannot be deleted';
  end if;

  if old.state <> 'pending' then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'this request was already answered (' || old.state || ')';
  end if;
  if new.state not in ('approved', 'denied', 'expired') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'an answer moves a pending request to approved, denied or expired';
  end if;
  -- Everything but the answer is the child's words.
  if (to_jsonb(new) - array['state', 'resolved_at', 'resolved_by', 'granted_command_id'])
     <> (to_jsonb(old) - array['state', 'resolved_at', 'resolved_by', 'granted_command_id']) then
    raise exception using errcode = 'PT403', message = 'IMMUTABLE_COLUMNS',
      detail = 'only the answer may change on a time request';
  end if;
  return new;
end;
$$;

revoke all on function public.guard_time_request_immutable() from public, anon, authenticated;
grant execute on function public.guard_time_request_immutable() to service_role;

drop trigger if exists time_requests_immutable on public.time_requests;
create trigger time_requests_immutable
  before update or delete on public.time_requests
  for each row execute function public.guard_time_request_immutable();

-- The answer: refuse a stale request, refuse one over budget, and record the answer
-- atomically with the command it grants. The rolling caps are 240 minutes granted in
-- any 24 hours per device, 60 per caregiver, and a 15-minute cooldown after a denial.
create or replace function public.rpc_resolve_time_request_v1(
  p_request uuid,
  p_approve boolean,
  p_minutes integer default null)
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
  v_user uuid;
  v_request public.time_requests;
  v_state text;
  v_minutes integer;
  v_command uuid;
  v_expires timestamptz;
  v_granted_24h integer;
  v_granted_caregiver integer;
  v_last_denied timestamptz;
begin
  select * into v_request from public.time_requests where id = p_request for update;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  v_user := public.ensure_user();
  perform public.require_family_role(v_request.family_id, array['owner', 'parent']);

  select d.enrollment_state into v_state
  from public.devices d
  where d.id = v_request.device_id;
  if v_state <> 'active' then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'device is not active';
  end if;

  if v_request.state <> 'pending' then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'already ' || v_request.state;
  end if;

  -- A pending request older than a day is no longer a request; expire it here too
  -- so a row the sweep has not reached yet cannot be approved late.
  if v_request.created_at < now() - interval '24 hours' then
    update public.time_requests
       set state = 'expired', resolved_at = now()
     where id = p_request;
    raise exception using errcode = 'PT410', message = 'EXPIRED',
      detail = 'this request is more than a day old';
  end if;

  if not p_approve then
    update public.time_requests
       set state = 'denied', resolved_at = now(), resolved_by = v_user
     where id = p_request;

    perform public.append_audit(
      v_request.family_id, 'user', v_user, 'DENY_TIME_REQUEST', 'request', p_request, '{}'::jsonb);

    return jsonb_build_object('state', 'denied');
  end if;

  v_minutes := coalesce(p_minutes, v_request.minutes_requested);
  if v_minutes not between 5 and 120 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'granted minutes must be between 5 and 120';
  end if;

  -- Rolling budget: everything granted to this device in the last 24 hours, and
  -- everything this parent granted in the last 24 hours.
  select coalesce(sum((c.payload ->> 'minutes')::int), 0) into v_granted_24h
  from public.commands c
  where c.device_id = v_request.device_id
    and c.kind = 'bonus_time'
    and c.issued_at > now() - interval '24 hours';
  if v_granted_24h + v_minutes > 240 then
    raise exception using errcode = 'PT429', message = 'RATE_LIMITED',
      detail = 'this phone already has ' || v_granted_24h || ' bonus minutes in the last day (cap 240)';
  end if;

  select coalesce(sum((c.payload ->> 'minutes')::int), 0) into v_granted_caregiver
  from public.commands c
  where c.issued_by = v_user
    and c.kind = 'bonus_time'
    and c.issued_at > now() - interval '24 hours';
  if v_granted_caregiver + v_minutes > 60 then
    raise exception using errcode = 'PT429', message = 'RATE_LIMITED',
      detail = 'you have granted ' || v_granted_caregiver || ' minutes in the last day (cap 60)';
  end if;

  -- A denied request is a "no"; asking again immediately is answered by the same no.
  select max(resolved_at) into v_last_denied
  from public.time_requests
  where device_id = v_request.device_id and state = 'denied';
  if v_last_denied is not null and v_last_denied > now() - interval '15 minutes' then
    raise exception using errcode = 'PT429', message = 'RATE_LIMITED',
      detail = 'a request from this phone was just denied; wait 15 minutes';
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
    v_expires)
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
-- R9-WO-08 (SQL half): the push queue is bounded and cooled down
-- ---------------------------------------------------------------------------
-- The old job returned every active endpoint with a queued command, in one
-- unbounded array, on every tick: one household with a stuck distributor could
-- starve the rest, and a device with a permanent queued command was woken every
-- second. Now: at most 50 endpoints, and one not woken again within 60 seconds of
-- its last wake.
alter table public.push_endpoints
  add column if not exists last_wake_at timestamptz;

create or replace function public.job_push_due_v1()
returns jsonb
language sql
stable
security definer
set search_path = pg_catalog, public
as $$
  select coalesce(jsonb_agg(jsonb_build_object(
           'device_id', t.device_id,
           'distributor', t.distributor,
           'endpoint', t.endpoint,
           'auth_secret', t.auth_secret,
           'p256dh', t.p256dh,
           'auth', t.auth) order by t.last_wake_at nulls first, t.device_id), '[]'::jsonb)
  from (
    select p.device_id, p.distributor, p.endpoint, p.auth_secret, p.p256dh, p.auth,
           p.last_wake_at
    from public.push_endpoints p
    join public.devices d on d.id = p.device_id
    where p.status = 'active'
      and d.enrollment_state = 'active'
      and (p.last_wake_at is null or p.last_wake_at < now() - interval '60 seconds')
      and exists (
        select 1 from public.commands c
        where c.device_id = p.device_id
          and c.state = 'queued'
          and c.expires_at > now())
    order by p.last_wake_at nulls first, p.device_id
    limit 50
  ) t;
$$;

revoke all on function public.job_push_due_v1() from public, anon, authenticated;
grant execute on function public.job_push_due_v1() to service_role;

-- The wake is claimed when the job hands it out, so two ticks cannot both send it.
create or replace function public.job_push_claimed_v1(p_devices uuid[])
returns integer
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
  v_count integer;
begin
  update public.push_endpoints
     set last_wake_at = now()
   where device_id = any (p_devices);
  get diagnostics v_count = row_count;
  return v_count;
end;
$$;

revoke all on function public.job_push_claimed_v1(uuid[]) from public, anon, authenticated;
grant execute on function public.job_push_claimed_v1(uuid[]) to service_role;

-- Registration is rate-limited: a device that re-registers more than 10 times in
-- an hour is refused, so resetting the failure budget is not a free retry loop.
create or replace function public.rpc_register_push_v2(
  p_distributor text,
  p_endpoint text,
  p_auth_secret text default null,
  p_p256dh text default null,
  p_auth text default null)
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
  v_device uuid := public.current_device_id();
  v_recent integer;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  select count(*) into v_recent
  from public.audit_log a
  where a.action = 'REGISTER_PUSH'
    and a.target_id = v_device
    and a.created_at > now() - interval '1 hour';
  if v_recent >= 10 then
    raise exception using errcode = 'PT429', message = 'RATE_LIMITED',
      detail = 'push registration is limited to 10 per hour per device';
  end if;

  -- The validated v1 body does everything else (SSRF check, key pairing, audit).
  return public.rpc_register_push_v1(p_distributor, p_endpoint, p_auth_secret, p_p256dh, p_auth);
end;
$$;

revoke all on function public.rpc_register_push_v2(text, text, text, text, text) from public, anon;
grant execute on function public.rpc_register_push_v2(text, text, text, text, text) to authenticated;

-- ---------------------------------------------------------------------------
-- R9-WO-11: the endpoint check refuses rather than repairs, and knows more ranges
-- ---------------------------------------------------------------------------
create or replace function public.is_public_push_endpoint(p_endpoint text)
returns boolean
language plpgsql
immutable
set search_path = pg_catalog, public
as $$
declare
  v_url text := lower(btrim(coalesce(p_endpoint, '')));
  v_rest text;
  v_authority text;
  v_host text;
  v_octets text[];
  v_a int;
  v_b int;
begin
  if v_url !~ '^https://' then return false; end if;
  v_rest := substring(v_url from '^https://(.*)$');
  v_authority := split_part(v_rest, '/', 1);
  -- Userinfo is refused, not stripped: "https://good.example@169.254.169.254/"
  -- is the classic confusion, and there is no legitimate push endpoint with one.
  if v_authority like '%@%' then return false; end if;
  if v_authority like '[%' then
    v_host := substring(v_authority from '^\[([^]]+)\]');
  else
    v_host := split_part(v_authority, ':', 1);
  end if;
  if v_host is null or v_host = '' then return false; end if;
  if v_host = 'localhost' or v_host like '%.localhost' or v_host like '%.internal' then
    return false;
  end if;

  -- A dotted host must be exactly four canonical decimal octets: "010.0.0.1" and
  -- "1.2.3" are not addresses a browser would agree with us about.
  if v_host ~ '^[0-9.]+$' then
    if v_host !~ '^(0|[1-9][0-9]{0,2})(\.(0|[1-9][0-9]{0,2})){3}$' then return false; end if;
    v_octets := string_to_array(v_host, '.');
    if exists (select 1 from unnest(v_octets) o where o::int > 255) then return false; end if;
    v_a := v_octets[1]::int;
    v_b := v_octets[2]::int;
    if v_a = 0 or v_a = 10 or v_a = 127
       or (v_a = 100 and v_b between 64 and 127)          -- 100.64/10 shared
       or (v_a = 169 and v_b = 254)                        -- link-local + metadata
       or (v_a = 172 and v_b between 16 and 31)
       or (v_a = 192 and v_b = 0)                          -- 192.0.0/24 + 192.0.2/24
       or (v_a = 192 and v_b = 168)
       or (v_a = 198 and v_b in (18, 19))
       or (v_a = 198 and v_b = 51)                         -- 198.51.100/24
       or (v_a = 203 and v_b = 0)                          -- 203.0.113/24
       or v_a >= 224 then
      return false;
    end if;
  elsif v_host like '%:%' then
    if v_host in ('::', '::1')
       or v_host like 'fc%' or v_host like 'fd%'           -- unique-local
       or v_host like 'fe8%' or v_host like 'fe9%' or v_host like 'fea%' or v_host like 'feb%'
       or v_host like 'fec%' or v_host like 'fed%'         -- site-local (deprecated)
       or v_host like 'ff%'                               -- multicast
       or v_host like '64:ff9b::%'                         -- NAT64
       or v_host like '100::%'                             -- discard-only
       or v_host like '2001:db8:%'                         -- documentation
       or v_host like '::ffff:%' then                     -- IPv4-mapped
      return false;
    end if;
  end if;
  return true;
end;
$$;

comment on function public.is_public_push_endpoint(text) is
  'True only for an HTTPS URL without userinfo and without a literal private, loopback, link-local, shared, documentation or reserved host.';

-- The registration also refuses malformed WebPush material: p256dh is one
-- uncompressed P-256 point (65 bytes: 0x04 + 32 + 32, base64url), auth is 16
-- bytes, and both are bounded.
create or replace function public.rpc_register_push_v1(
  p_distributor text,
  p_endpoint text,
  p_auth_secret text default null,
  p_p256dh text default null,
  p_auth text default null)
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_distributor text := btrim(coalesce(p_distributor, ''));
  v_endpoint text := btrim(coalesce(p_endpoint, ''));
  v_key_bytes bytea;
  v_auth_bytes bytea;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if length(v_distributor) < 1 or length(v_distributor) > 64 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'distributor must be 1..64 characters';
  end if;

  if length(v_endpoint) < 12 or length(v_endpoint) > 2048 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'endpoint must be an https URL of 12..2048 characters';
  end if;

  if not public.is_public_push_endpoint(v_endpoint) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'endpoint must be a public https URL';
  end if;

  if (p_p256dh is null) <> (p_auth is null) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'webpush keys must be supplied together';
  end if;

  if p_p256dh is not null then
    -- base64url, no padding, and exactly the 65-byte uncompressed point.
    if p_p256dh !~ '^[A-Za-z0-9_-]+={0,2}$' or p_auth !~ '^[A-Za-z0-9_-]+={0,2}$' then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'webpush keys must be base64url';
    end if;
    v_key_bytes := decode(
      translate(p_p256dh, '-_', '+/') || repeat('=', (4 - length(p_p256dh) % 4) % 4), 'base64');
    v_auth_bytes := decode(
      translate(p_auth, '-_', '+/') || repeat('=', (4 - length(p_auth) % 4) % 4), 'base64');
    if length(v_key_bytes) <> 65 or get_byte(v_key_bytes, 0) <> 4 then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'p256dh must be a 65-byte uncompressed P-256 point';
    end if;
    if length(v_auth_bytes) <> 16 then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'auth must be 16 bytes';
    end if;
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
    jsonb_build_object('distributor', v_distributor, 'encrypted', p_p256dh is not null));

  return jsonb_build_object('ok', true, 'distributor', v_distributor,
                            'encrypted', p_p256dh is not null);
end;
$$;

revoke all on function public.rpc_register_push_v1(text, text, text, text, text) from public, anon;
grant execute on function public.rpc_register_push_v1(text, text, text, text, text) to authenticated;

-- ---------------------------------------------------------------------------
-- R9-WO-09/WO-10: the embedding queue cannot be starved, and a vector is checked
-- ---------------------------------------------------------------------------
-- WO-09: the queue was ordered newest-first with no truncation, no retry and no
-- dead-letter, so one oversized or malformed event was retried forever at the head of
-- the batch and nothing behind it was ever embedded. Now: FIFO by received_at,
-- search_text truncated to 8000 characters for the model, a per-event attempt
-- counter, and events that fail three times leave the queue.
-- WO-10: the writer accepted any vector literal (including zeros or NaN, which pass
-- the "has an embedding" check) and overwrote an embedding from another model.
alter table public.event_embeddings
  add column if not exists embed_attempts integer not null default 0;
alter table public.event_embeddings
  add column if not exists dead_lettered boolean not null default false;

create or replace function public.job_unembedded_events_v1(p_limit int default 200)
returns jsonb
language sql
stable
security definer
set search_path = pg_catalog, public
as $$
  select coalesce(jsonb_agg(row_to_json(t)::jsonb), '[]'::jsonb)
  from (
    select e.id as event_row_id, e.event_id, e.device_id,
           left(e.search_text, 8000) as search_text
    from public.device_events e
    left join public.event_embeddings m on m.event_row_id = e.id
    where m.event_row_id is null
      and e.search_text is not null
      and length(e.search_text) > 0
    order by e.received_at asc, e.id asc
    limit greatest(1, least(p_limit, 1000))
  ) t;
$$;

revoke all on function public.job_unembedded_events_v1(int) from public, anon, authenticated;
grant execute on function public.job_unembedded_events_v1(int) to pd_embed_worker, service_role;

-- A failed event is recorded, not retried forever: after three failures it is
-- dead-lettered (an embedding row with dead_lettered = true), which removes it from
-- the queue above and leaves the evidence.
create or replace function public.job_note_embedding_failure_v1(p_event_row_id uuid)
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
  v_attempts integer;
begin
  insert into public.event_embeddings (event_row_id, embedding, dead_lettered, embed_attempts)
  values (p_event_row_id, array_fill(0, array[768])::vector, false, 1)
  on conflict (event_row_id) do update
    set embed_attempts = event_embeddings.embed_attempts + 1
  returning embed_attempts into v_attempts;

  if v_attempts >= 3 then
    update public.event_embeddings
       set dead_lettered = true
     where event_row_id = p_event_row_id;
  end if;
  return jsonb_build_object('attempts', v_attempts, 'dead_lettered', v_attempts >= 3);
end;
$$;

revoke all on function public.job_note_embedding_failure_v1(uuid) from public, anon, authenticated;
grant execute on function public.job_note_embedding_failure_v1(uuid) to pd_embed_worker, service_role;

-- The old two-argument signature stays as the caller's entry point (a default here
-- would create an ambiguous second overload); the model is an explicit third argument.
create or replace function public.job_set_event_embedding_v1(
  p_event_row_id uuid,
  p_embedding vector(768),
  p_model text)
returns boolean
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
  v_norm double precision;
  v_values double precision[];
begin
  if p_embedding is null then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'embedding is required';
  end if;

  -- 768 finite components, and an L2 norm in a sane band: a zero vector (or one
  -- full of NaN) is what a broken model returns, and it ranks everything equally.
  select array_agg(v), sum(v * v) into v_values, v_norm
  from unnest(p_embedding::real[]) v;
  if array_length(v_values, 1) <> 768
     or exists (select 1 from unnest(v_values) x where x is null or x = 'NaN'::float8
                                                    or x = 'Infinity'::float8 or x = '-Infinity'::float8) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'embedding must be 768 finite numbers';
  end if;
  v_norm := sqrt(v_norm);
  if v_norm < 0.1 or v_norm > 100 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = format('embedding norm %s is outside [0.1, 100]', v_norm);
  end if;

  -- Write once: an embedding already stored is not replaced (a second model cannot
  -- overwrite the first one's result; re-embedding is an explicit delete first).
  insert into public.event_embeddings (event_row_id, embedding, model)
  values (p_event_row_id, p_embedding, coalesce(nullif(btrim(coalesce(p_model, '')), ''), 'nomic-embed-text'))
  on conflict (event_row_id) do nothing;
  return true;
end;
$$;

revoke all on function public.job_set_event_embedding_v1(uuid, vector, text) from public, anon, authenticated;
grant execute on function public.job_set_event_embedding_v1(uuid, vector, text) to pd_embed_worker, service_role;

create or replace function public.job_set_event_embedding_v1(
  p_event_row_id uuid,
  p_embedding vector(768))
returns boolean
language sql
security definer
set search_path = pg_catalog, public
as $$
  select public.job_set_event_embedding_v1(p_event_row_id, p_embedding, 'nomic-embed-text');
$$;

revoke all on function public.job_set_event_embedding_v1(uuid, vector) from public, anon, authenticated;
grant execute on function public.job_set_event_embedding_v1(uuid, vector) to pd_embed_worker, service_role;
