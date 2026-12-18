-- event buffer guardrails — the 500 MB envelope stops being a published number and
-- becomes an enforced one.
--
-- §13.20 states the ceiling as "2,000 buffered events per device / 72 h", and that figure
-- is what makes the measured ~27 devices at 500 MB true. Only the age half was enforced:
-- retention offloads by `retention_expires_at` and nothing counted rows. A phone whose
-- capture policy produced 200 events an hour held 33,600 rows by day seven — sixteen
-- times the modelled figure — and the measured ceiling was unreachable in practice.
--
-- Three limits, each bounded, each visible in a result rather than silent:
--
--   * per device, the newest 2,000 live events are kept; older ones are offloaded to
--     `archived_device_events` exactly as expiry does, so nothing is destroyed and every
--     read path (search, diary, digests, location) still sees them;
--   * per device, at most 2,000 events are accepted in a rolling hour, refused with
--     PT429 when a batch would exceed it — the client keeps the queue and retries, so a
--     runaway producer degrades its own latency instead of the household's storage;
--   * autovacuum thresholds on the four hot tables, so the space a delete frees is
--     actually returned instead of waiting for the 20% default that a 500 MB database
--     reaches far too late.
--
-- Never trimmed: events belonging to a blocked app (kept on purpose, §22.4), rows in
-- audit_log, active policies, signing keys, devices or users. There is no code path here
-- that can reach any of them.

-- ---------------------------------------------------------------------------
-- Autovacuum on the tables that grow with devices
--
-- The default vacuum_scale_factor of 0.2 means vacuum starts after 20% of a table is
-- dead. On `device_events` — the table the retention sweep empties twice an hour — that
-- is 400 dead rows before anything happens, and on a small free-tier database the
-- bloat is a large share of the budget the sweep was trying to protect.
-- ---------------------------------------------------------------------------
alter table public.device_events
  set (autovacuum_vacuum_scale_factor = 0.05, autovacuum_analyze_scale_factor = 0.05);
alter table public.event_embeddings
  set (autovacuum_vacuum_scale_factor = 0.05, autovacuum_analyze_scale_factor = 0.05);
alter table public.archived_device_events
  set (autovacuum_vacuum_scale_factor = 0.05, autovacuum_analyze_scale_factor = 0.05);
alter table public.commands
  set (autovacuum_vacuum_scale_factor = 0.05, autovacuum_analyze_scale_factor = 0.05);

comment on table public.device_events is
  'Append-only diagnostic buffer (per-device: 72 h and the newest 2,000 rows). Hash-chained per device; see verify_device_chain().';

-- ---------------------------------------------------------------------------
-- Row-count retention: the oldest events beyond the buffer size
--
-- A separate function from job_offload_expired_v1() rather than an extra branch in it:
-- that one answers "what is past its window", this one answers "what is over the
-- device's buffer", and conflating them would make the returned counts ambiguous at the
-- moment an operator is reading them to decide whether the database is in trouble.
-- ---------------------------------------------------------------------------
create or replace function public.job_offload_excess_v1(
  p_keep int default 2000,
  p_limit int default 5000
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_keep int := greatest(1, least(coalesce(p_keep, 2000), 50000));
  v_limit int := greatest(1, least(coalesce(p_limit, 5000), 50000));
  v_offloaded int := 0;
  v_over int := 0;
begin
  -- Blocked-app rows are excluded from the ranking as well as from the move. Counting
  -- them would mean a device with 5,000 deliberately-retained rows offloaded everything
  -- else and still sat over the limit; the buffer is a bound on ordinary capture, and
  -- §22.4's retained rows are the documented exception to it.
  with ranked as (
    select e.id,
           e.observed_at,
           row_number() over (
             partition by e.device_id
             order by e.observed_at desc, e.id desc) as rn
    from public.device_events e
    where not exists (
      select 1 from public.app_capture_blocks b
      where b.device_id = e.device_id
        and b.package_name = coalesce(e.payload ->> 'package_name', e.payload ->> 'package'))
  ), excess as (
    select r.id
    from ranked r
    where r.rn > v_keep
    order by r.observed_at
    limit v_limit
  ), moved as (
    insert into public.archived_device_events (
      id, family_id, device_id, event_id, event_type, schema_version, observed_at,
      recorded_at, received_at, timezone, status, source, consent_category,
      consent_version, policy_revision, payload, prev_hash, entry_hash,
      retention_expires_at, archived_at, embedding)
    select e.id, e.family_id, e.device_id, e.event_id, e.event_type, e.schema_version,
           e.observed_at, e.recorded_at, e.received_at, e.timezone, e.status, e.source,
           e.consent_category, e.consent_version, e.policy_revision, e.payload,
           e.prev_hash, e.entry_hash, e.retention_expires_at, now(), m.embedding
    from public.device_events e
    join excess x on x.id = e.id
    left join public.event_embeddings m on m.event_row_id = e.id
    on conflict (id) do nothing
    returning id
  )
  select count(*) into v_offloaded from moved;

  -- Same order as the expiry sweep: the vectors are in the archive rows now, so the
  -- source rows go with their parent rather than cascading first.
  delete from public.event_embeddings m
   where exists (select 1 from public.archived_device_events a where a.id = m.event_row_id);

  delete from public.device_events e
   where exists (select 1 from public.archived_device_events a where a.id = e.id);

  select count(*) into v_over
  from (
    select row_number() over (
             partition by e.device_id
             order by e.observed_at desc, e.id desc) as rn
    from public.device_events e
    where not exists (
      select 1 from public.app_capture_blocks b
      where b.device_id = e.device_id
        and b.package_name = coalesce(e.payload ->> 'package_name', e.payload ->> 'package'))
  ) r
  where r.rn > v_keep;

  return jsonb_build_object('offloaded', v_offloaded, 'still_over', v_over, 'keep', v_keep);
end;
$$;

revoke all on function public.job_offload_excess_v1(int, int) from public, anon, authenticated;
grant execute on function public.job_offload_excess_v1(int, int) to service_role;

-- ---------------------------------------------------------------------------
-- Retention, with the buffer bound applied after the expiry sweep
-- ---------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.job_retention_v1()
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'pg_temp'
AS $function$
declare
  v_events int := 0;
  v_trimmed int := 0;
  v_commands int := 0;
  v_sessions int := 0;
  v_invites int := 0;
  v_retained_blocked int := 0;
begin
  -- Expiry is an offload, not a delete: the row moves to archived_device_events and
  -- stays readable through the same search and diary. Events belonging to a blocked
  -- app are not even offloaded — they stay exactly where they are.
  v_events := coalesce((public.job_offload_expired_v1(50000)) ->> 'offloaded', '0')::int;

  -- The second window: age, then count. A phone inside its retention period that
  -- captured more than the modelled buffer is trimmed to the newest 2,000 rows, so the
  -- measured ceiling holds whether a household is quiet or busy.
  v_trimmed := coalesce((public.job_offload_excess_v1(2000, 50000)) ->> 'offloaded', '0')::int;

  select count(*) into v_retained_blocked
  from public.device_events e
  where e.retention_expires_at <= now()
    and exists (
      select 1 from public.app_capture_blocks b
      where b.device_id = e.device_id
        and b.package_name = coalesce(e.payload ->> 'package_name', e.payload ->> 'package'));

  -- Terminal commands are kept a week so the portal can show what happened;
  -- anything still queued or delivered is left alone for the expiry sweep.
  delete from public.commands
   where state in ('applied', 'rejected', 'cancelled', 'expired')
     and coalesce(applied_at, expires_at) < now() - interval '7 days';
  get diagnostics v_commands = row_count;

  -- Pairing codes are single-use and short-lived; a day past expiry is enough.
  delete from public.enrollment_sessions
   where expires_at < now() - interval '1 day';
  get diagnostics v_sessions = row_count;

  -- Invite tokens likewise, but longer: a parent may generate one in advance.
  delete from public.family_invites
   where expires_at < now() - interval '7 days';
  get diagnostics v_invites = row_count;

  return jsonb_build_object(
    'device_events_offloaded', v_events,
    'buffer_trimmed', v_trimmed,
    'retained_for_blocked_apps', v_retained_blocked,
    'commands', v_commands,
    'enrollment_sessions', v_sessions,
    'family_invites', v_invites);
end;
$function$;

-- ---------------------------------------------------------------------------
-- Ingest: the rolling hourly budget
--
-- Counted from `received_at`, not `observed_at`: a phone with a wrong clock can date
-- events anywhere it likes, and a flood guard that trusts the sender's timestamps is not
-- a guard. Refusing the whole batch rather than part of it keeps the client's rule
-- simple — the queue is retried, nothing is half-accepted, and the phone learns the
-- budget is spent instead of silently dropping its own history.
-- ---------------------------------------------------------------------------
create or replace function public.rpc_ingest_events_v1(p_batch jsonb)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_count int;
  v_accepted int;
  v_blocked int;
  v_recent int;
  v_hourly int;
  v_text_allowed boolean;
  v_location_allowed boolean;
  v_retention_days int;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if jsonb_typeof(p_batch) is distinct from 'array' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'batch must be an array';
  end if;

  v_count := jsonb_array_length(p_batch);
  if v_count = 0 then
    return jsonb_build_object('accepted', 0, 'rejected', 0, 'blocked', 0);
  end if;
  if v_count > 500 then
    raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE',
      detail = 'max 500 events per batch';
  end if;

  select family_id into v_family from public.devices where id = v_device;

  -- §19.4 flood quota. Configured rather than hard-coded so a test can prove the refusal
  -- with three rows instead of two thousand, and clamped so a bad setting cannot open the
  -- door or lock the phone out entirely.
  v_hourly := coalesce(nullif(current_setting('app.hourly_event_budget', true), '')::int, 2000);
  v_hourly := greatest(1, least(v_hourly, 100000));

  select count(*) into v_recent
  from public.device_events
  where device_id = v_device
    and received_at > now() - interval '1 hour';

  if v_recent + v_count > v_hourly then
    raise exception using errcode = 'PT429', message = 'RATE_LIMITED',
      detail = format(
        'hourly event budget of %s would be exceeded (%s already received this hour, %s in this batch)',
        v_hourly, v_recent, v_count);
  end if;

  select c.enabled into v_text_allowed
  from public.permission_consents c
  where c.device_id = v_device and c.category = 'notification_text'
  order by c.created_at desc limit 1;
  v_text_allowed := coalesce(v_text_allowed, false);

  select c.enabled into v_location_allowed
  from public.permission_consents c
  where c.device_id = v_device and c.category = 'location_precise'
  order by c.created_at desc limit 1;
  v_location_allowed := coalesce(v_location_allowed, false);

  v_retention_days := coalesce(
    (select default_days from public.retention_settings where device_id = v_device), 7);

  begin
    -- Counted separately: "rejected" means malformed, "blocked" means the parent
    -- asked for it, and conflating them would hide a working rule in a bug number.
  select count(*) into v_blocked
  from jsonb_to_recordset(p_batch) as x(payload jsonb)
  where exists (
    select 1 from public.app_capture_blocks b
    where b.device_id = v_device
      and b.package_name = coalesce(
            x.payload ->> 'package_name', x.payload ->> 'package'));

  with incoming as (
    select *
    from jsonb_to_recordset(p_batch) as x(
      event_id uuid,
      event_type text,
      schema_version int,
      observed_at timestamptz,
      recorded_at timestamptz,
      timezone text,
      status text,
      source text,
      consent_category text,
      consent_version int,
      policy_revision int,
      payload jsonb
    )
  ), sanitized as (
    select i.*,
           case
             when v_text_allowed or not (coalesce(i.payload, '{}'::jsonb) ? 'text')
               then coalesce(i.payload, '{}'::jsonb)
             else coalesce(i.payload, '{}'::jsonb) - 'text'
           end as p1
    from incoming i
  ), located as (
    select s.*,
           case
             when s.p1 ? 'latitude' and s.p1 ? 'longitude'
               then case
                      when v_location_allowed then
                        s.p1 || jsonb_build_object('precision', 'exact')
                      else
                        s.p1
                          || jsonb_build_object(
                               'latitude', round((s.p1 ->> 'latitude')::numeric, 2),
                               'longitude', round((s.p1 ->> 'longitude')::numeric, 2),
                               'precision', 'coarse')
                    end
             else s.p1
           end as final_payload
    from sanitized s
  ), valid as (
    select l.*,
           exists (
             select 1
             from public.app_capture_blocks b
             where b.device_id = v_device
               and b.package_name = coalesce(
                     l.final_payload ->> 'package_name',
                     l.final_payload ->> 'package')
           ) as is_blocked
    from located l
    where l.event_id is not null
      and l.event_type is not null
      and l.observed_at is not null
      and coalesce(l.schema_version, 1) between 1 and 3
      and l.observed_at > now() - interval '30 days'
      and l.observed_at < now() + interval '5 minutes'
  ), inserted as (
    insert into public.device_events (
      family_id, device_id, event_id, event_type, schema_version,
      observed_at, recorded_at, timezone, status, source,
      consent_category, consent_version, policy_revision, payload,
      retention_expires_at
    )
    select v_family, v_device, l.event_id, l.event_type, coalesce(l.schema_version, 1),
           l.observed_at, coalesce(l.recorded_at, l.observed_at), l.timezone,
           coalesce(l.status, 'observed'), coalesce(l.source, 'device'),
           l.consent_category, l.consent_version, l.policy_revision,
           l.final_payload,
           -- The parent's choice. A blocked app is dropped here rather than
           -- stored and filtered on read: content never written cannot leak
           -- through an export, a backup, or a support request.
           l.observed_at + make_interval(days => v_retention_days)
    from valid l
    where not l.is_blocked
    on conflict (device_id, event_id) do nothing
    returning 1
  )
  select count(*) into v_accepted from inserted;

  update public.devices set last_seen_at = now() where id = v_device;

  return jsonb_build_object(
    'accepted', v_accepted,
    'rejected', greatest(v_count - v_accepted - v_blocked, 0),
    'blocked', v_blocked,
    'notification_text_allowed', v_text_allowed,
    'location_precise_allowed', v_location_allowed,
    'retention_days', v_retention_days
  );
  exception when others then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'event batch contains an invalid typed field';
  end;
end;
$$;

revoke all on function public.rpc_ingest_events_v1(jsonb) from public, anon;
grant execute on function public.rpc_ingest_events_v1(jsonb) to authenticated;
