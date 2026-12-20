-- 20261215150000 — Screen snapshots with consent-aware ingest.
--
-- The snapshot is a derived, short-lived object. The event remains the durable
-- audit record; its payload carries only the server-produced has_snapshot marker.
-- Raw snapshot bytes are never retained in device_events.

create table public.screen_snapshots (
  family_id uuid not null references public.families(id) on delete cascade,
  device_id uuid not null references public.devices(id) on delete cascade,
  event_id uuid not null,
  observed_at timestamptz not null,
  received_at timestamptz not null default now(),
  snapshot jsonb not null,
  expires_at timestamptz not null default (now() + interval '72 hours'),
  primary key (device_id, event_id),
  constraint screen_snapshots_object check (jsonb_typeof(snapshot) = 'object'),
  constraint screen_snapshots_version check (snapshot ->> 'v' = 'pd.screen_snapshot.v1'),
  constraint screen_snapshots_size check (octet_length(snapshot::text) <= 32768),
  constraint screen_snapshots_expiry check (expires_at <= received_at + interval '7 days')
);

create index screen_snapshots_expiry_idx on public.screen_snapshots (expires_at);

alter table public.screen_snapshots enable row level security;
revoke all on public.screen_snapshots from public, anon, authenticated;

-- consent_payload_redaction — keep the deployed trigger history intact
--
-- The original trigger predated the screen_text payload key and only knew the
-- notification text/big_text fields. This forward-only replacement protects all
-- sensitive fields emitted by current and legacy producers on every insert path.

create or replace function public.device_events_enforce_consent()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_category text;
  v_granted boolean;
begin
  -- Infer the sensitive category from the event itself when an older client omits
  -- consent_category, and override a misleading metadata-only label when text
  -- keys are present. The gate must not depend on a client-supplied string.
  v_category := case
    when new.event_type = 'SCREEN_TEXT' then 'screen_text'
    when new.event_type = 'NOTIFICATION_POSTED'
      and (coalesce(new.payload, '{}'::jsonb) ?| array['title', 'text', 'big_text', 'sub_text'])
      then 'notification_text'
    else new.consent_category
  end;

  if v_category is null
     or v_category not in ('notification_text', 'screen_text') then
    return new;
  end if;

  -- The newest consent row wins; absence means not granted.
  select c.enabled into v_granted
  from public.permission_consents c
  where c.device_id = new.device_id
    and c.category = v_category
  order by c.created_at desc
  limit 1;

  if coalesce(v_granted, false) then
    return new;
  end if;

  -- Without consent the metadata still arrives — that a screen was read, when,
  -- and in which app — but none of the text. Keep every producer's sensitive
  -- field name here so direct inserts and future ingestors cannot bypass the gate.
  new.payload := new.payload - 'title' - 'text' - 'big_text' - 'sub_text' - 'screen_text' - 'screen_snapshot' - 'has_snapshot';
  return new;
end;
$$;

create or replace function public.ingest_events_for_device(
  p_device uuid,
  p_batch jsonb
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_count int;
  v_accepted int;
  v_blocked int;
  v_recent int;
  v_hourly int;
  v_text_allowed boolean;
  v_screen_text_allowed boolean;
  v_location_allowed boolean;
  v_retention_days int;
  v_skew interval;
  v_skew_ahead int := 0;
  v_skew_behind int := 0;
  v_skew_worst int := 0;
  v_received_at timestamptz := now();
begin
  if p_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if jsonb_typeof(p_batch) is distinct from 'array' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'batch must be an array';
  end if;

  -- R8-03: the device is locked for the duration of the batch and must be active. The
  -- lock (not the read) is what orders this insert against a concurrent revoke, and it is
  -- taken before the block list and consent rows are consulted so the answer cannot be a
  -- snapshot of a phone that was already gone. It is also taken before the empty-batch
  -- early return: a revoked phone must not be able to ask a question and get an answer.
  v_family := public.pd_require_active_device(p_device, true);

  v_count := jsonb_array_length(p_batch);
  if v_count = 0 then
    return jsonb_build_object('accepted', 0, 'rejected', 0, 'blocked', 0);
  end if;
  if v_count > 500 then
    raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE',
      detail = 'max 500 events per batch';
  end if;

  -- §19.4 flood quota. Configured rather than hard-coded so a test can prove the refusal
  -- with three rows instead of two thousand, and clamped so a bad setting cannot open the
  -- door or lock the phone out entirely.
  v_hourly := coalesce(nullif(current_setting('app.hourly_event_budget', true), '')::int, 2000);
  v_hourly := greatest(1, least(v_hourly, 100000));

  select count(*) into v_recent
  from public.device_events
  where device_id = p_device
    and received_at > now() - interval '1 hour';

  if v_recent + v_count > v_hourly then
    raise exception using errcode = 'PT429', message = 'RATE_LIMITED',
      detail = format(
        'hourly event budget of %s would be exceeded (%s already received this hour, %s in this batch)',
        v_hourly, v_recent, v_count);
  end if;

  select c.enabled into v_text_allowed
  from public.permission_consents c
  where c.device_id = p_device and c.category = 'notification_text'
  order by c.created_at desc limit 1;
  v_text_allowed := coalesce(v_text_allowed, false);

  select c.enabled into v_screen_text_allowed
  from public.permission_consents c
  where c.device_id = p_device and c.category = 'screen_text'
  order by c.created_at desc limit 1;
  v_screen_text_allowed := coalesce(v_screen_text_allowed, false);

  select c.enabled into v_location_allowed
  from public.permission_consents c
  where c.device_id = p_device and c.category = 'location_precise'
  order by c.created_at desc limit 1;
  v_location_allowed := coalesce(v_location_allowed, false);

  v_retention_days := coalesce(
    (select default_days from public.retention_settings where device_id = p_device), 7);

  -- How far a client clock may drift before the batch's answer says so (R6-07). Configurable
  -- so a test can prove the report with a one-second budget, and floored so a phone whose NTP
  -- is a moment late does not look like one whose clock is wrong.
  v_skew := make_interval(secs => greatest(1, least(
    coalesce(nullif(current_setting('app.clock_skew_budget_seconds', true), '')::int, 7200),
    604800)));

  -- Counted separately: "rejected" means malformed, "blocked" means the parent
  -- asked for it, and conflating them would hide a working rule in a bug number.
  select count(*) into v_blocked
  from jsonb_to_recordset(p_batch) as x(payload jsonb)
  where exists (
    select 1 from public.app_capture_blocks b
    where b.device_id = p_device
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
             where b.device_id = p_device
               and b.package_name = coalesce(
                     l.final_payload ->> 'package_name',
                     l.final_payload ->> 'package')
           ) as is_blocked,
           (l.event_type = 'SCREEN_TEXT'
            and l.final_payload ? 'screen_snapshot'
            and v_screen_text_allowed
            and jsonb_typeof(l.final_payload -> 'screen_snapshot') = 'object'
            and l.final_payload -> 'screen_snapshot' ->> 'v' = 'pd.screen_snapshot.v1'
            and octet_length((l.final_payload -> 'screen_snapshot')::text) <= 32768) as snapshot_ok
    from located l
    where l.event_id is not null
      and l.event_type is not null
      and l.observed_at is not null
      and coalesce(l.schema_version, 1) between 1 and 3
      and l.observed_at > now() - interval '30 days'
      and l.observed_at < now() + interval '5 minutes'
  ), prepared as (
    select v.*,
           case when v.snapshot_ok and not v.is_blocked
             then (v.final_payload - 'screen_snapshot' - 'has_snapshot')
                    || jsonb_build_object('has_snapshot', true)
             else v.final_payload - 'screen_snapshot' - 'has_snapshot'
           end as event_payload
    from valid v
  ), snapshot_upserts as (
    insert into public.screen_snapshots (
      family_id, device_id, event_id, observed_at, received_at, snapshot, expires_at
    )
    select v_family, p_device, l.event_id, l.observed_at, v_received_at,
           l.final_payload -> 'screen_snapshot',
           least(v_received_at + interval '72 hours',
                 v_received_at + make_interval(days => v_retention_days))
    from prepared l
    where l.snapshot_ok and not l.is_blocked
    on conflict (device_id, event_id) do update
      set family_id = excluded.family_id,
          observed_at = excluded.observed_at,
          received_at = excluded.received_at,
          snapshot = excluded.snapshot,
          expires_at = excluded.expires_at
    returning 1
  ), inserted as (
    insert into public.device_events (
      family_id, device_id, event_id, event_type, schema_version,
      observed_at, recorded_at, timezone, status, source,
      consent_category, consent_version, policy_revision, payload,
      retention_expires_at
    )
    select v_family, p_device, l.event_id, l.event_type, coalesce(l.schema_version, 1),
           l.observed_at, coalesce(l.recorded_at, l.observed_at), l.timezone,
           coalesce(l.status, 'observed'), coalesce(l.source, 'device'),
           l.consent_category, l.consent_version, l.policy_revision,
           l.event_payload,
           -- The parent's choice, anchored to the SERVER's clock (R6-07). It used to be
           -- `observed_at + days`, which let a phone that reports a window closing tomorrow
           -- delete its own history today: retention_expires_at was the one field a client
           -- could set to erase evidence. A blocked app is still dropped here rather than
           -- stored and filtered on read: content never written cannot leak through an
           -- export, a backup, or a support request.
           v_received_at + make_interval(days => v_retention_days)
    from prepared l
    where not l.is_blocked
    on conflict (device_id, event_id) do nothing
    returning 1
  )
  select count(*) into v_accepted from inserted;

  -- Clock skew (R6-07), counted from the batch that was just offered.
  --
  -- No row is written for this, deliberately. A batch that is hours old is what a phone back
  -- from a dead battery looks like, and a receipt per such batch would manufacture a diary
  -- entry that describes the phone rather than the child — the one place this product refuses
  -- to invent data. The counts travel back in the answer, where the phone and the portal's
  -- sync state can act on them, and the durable control is the retention anchor above: a wrong
  -- clock can no longer shorten how long a row is kept. Telling a backlog apart from a clock
  -- that is simply wrong needs the phone's monotonic `elapsedRealtime` and boot counter, which
  -- is the half of R6-07 that lives on the device.
  with skewed as (
    select count(*) filter (where s.observed_at > now() + v_skew) as ahead,
           count(*) filter (where s.observed_at < now() - v_skew) as behind,
           coalesce(max(abs(extract(epoch from (s.observed_at - now())))::int), 0) as worst
    from jsonb_to_recordset(p_batch) as s(observed_at timestamptz)
    where s.observed_at is not null
  )
  select ahead, behind, worst into v_skew_ahead, v_skew_behind, v_skew_worst
  from skewed;

  update public.devices set last_seen_at = now() where id = p_device;

  return jsonb_build_object(
    'accepted', v_accepted,
    'rejected', greatest(v_count - v_accepted - v_blocked, 0),
    'blocked', v_blocked,
    'notification_text_allowed', v_text_allowed,
    'location_precise_allowed', v_location_allowed,
    'retention_days', v_retention_days,
    'clock_skew', jsonb_build_object(
      'ahead', coalesce(v_skew_ahead, 0),
      'behind', coalesce(v_skew_behind, 0),
      'budget_seconds', extract(epoch from v_skew)::int)
  );
end;
$$;

-- Device ingestion is device-only through the RPC; table access remains closed.
revoke all on function public.ingest_events_for_device(uuid, jsonb)
  from public, anon, authenticated;

-- Rebuild the live retention job, preserving device-event/archive behavior while
-- sweeping the short-lived snapshot side table. This body is based on the complete
-- 20261209220000 definition rather than an older retention implementation.
create or replace function public.job_retention_v1()
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_events int := 0;
  v_trimmed int := 0;
  v_commands int := 0;
  v_archived_commands int := 0;
  v_sessions int := 0;
  v_invites int := 0;
  v_retained_blocked int := 0;
  v_context int := 0;
  v_comms int := 0;
  v_alerts int := 0;
  v_decisions int := 0;
  v_screen_snapshots int := 0;
begin
  v_events := coalesce((public.job_offload_expired_v1(50000)) ->> 'offloaded', '0')::int;
  v_trimmed := coalesce((public.job_offload_excess_v1(2000, 50000)) ->> 'offloaded', '0')::int;

  select count(*) into v_retained_blocked
  from public.device_events e
  where e.retention_expires_at <= now()
    and exists (
      select 1 from public.app_capture_blocks b
      where b.device_id = e.device_id
        and b.package_name = coalesce(e.payload ->> 'package_name', e.payload ->> 'package'));

  v_archived_commands := public.job_archive_commands_v1(7);
  v_commands := v_archived_commands;

  delete from public.enrollment_sessions
   where expires_at < now() - interval '1 day';
  get diagnostics v_sessions = row_count;

  delete from public.family_invites
   where expires_at < now() - interval '7 days';
  get diagnostics v_invites = row_count;

  delete from public.context_snapshots
   where expires_at <= now();
  get diagnostics v_context = row_count;

  delete from public.comms_metadata
   where expires_at <= now();
  get diagnostics v_comms = row_count;

  delete from public.alerts
   where state = 'resolved'
     and coalesce(resolved_at, created_at) < now() - interval '180 days';
  get diagnostics v_alerts = row_count;

  if to_regclass('public.enforcement_decisions') is not null then
    delete from public.enforcement_decisions
     where decided_at < now() - interval '180 days';
    get diagnostics v_decisions = row_count;
  end if;

  -- Snapshots are derived, short-lived data. Unlike event/archive retention this is
  -- a true delete, and the primary key makes concurrent/replayed sweeps idempotent.
  delete from public.screen_snapshots
   where expires_at <= now();
  get diagnostics v_screen_snapshots = row_count;

  return jsonb_build_object(
    'device_events_offloaded', v_events,
    'buffer_trimmed', v_trimmed,
    'retained_for_blocked_apps', v_retained_blocked,
    'commands', v_commands,
    'commands_archived', v_archived_commands,
    'enrollment_sessions', v_sessions,
    'family_invites', v_invites,
    'context_snapshots', v_context,
    'comms_metadata', v_comms,
    'alerts', v_alerts,
    'enforcement_decisions', v_decisions,
    'screen_snapshots_deleted', v_screen_snapshots);
end;
$$;

revoke all on function public.job_retention_v1() from public, anon, authenticated;
grant execute on function public.job_retention_v1() to service_role;

-- Rebuild the current storage breaker (20261209210000:481). Existing embedding
-- shedding, alerts, archive protection, offload, thresholds and return fields are
-- retained; snapshots are an additional derived-data pressure valve.
create or replace function public.job_storage_circuit_breaker_v1(p_bytes bigint default null)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_budget bigint := coalesce(nullif(current_setting('app.storage_budget_bytes', true), '')::bigint, 524288000);
  v_shed_days int := coalesce(nullif(current_setting('app.archive_shed_days', true), '')::int, 90);
  v_critical_days int := coalesce(nullif(current_setting('app.archive_critical_days', true), '')::int, 30);
  v_bytes bigint;
  v_percent numeric;
  v_band text;
  v_shed int := 0;
  v_shed_snapshots int := 0;
  v_offloaded int := 0;
begin
  v_budget := greatest(v_budget, 50 * 1024 * 1024);
  v_shed_days := greatest(7, least(v_shed_days, 3650));
  v_critical_days := greatest(1, least(v_critical_days, v_shed_days));

  v_bytes := coalesce(p_bytes, pg_database_size(current_database()));
  v_percent := round(100.0 * v_bytes / v_budget, 2);
  v_band := case
              when v_percent >= 95 then 'critical'
              when v_percent >= 85 then 'high'
              when v_percent >= 75 then 'warn'
              else 'ok'
            end;

  if v_band = 'ok' then
    perform public.resolve_ops_alert('STORAGE_PRESSURE');
    return jsonb_build_object(
      'bytes', v_bytes, 'budget_bytes', v_budget, 'percent', v_percent, 'band', v_band,
      'shed_embeddings', 0, 'offloaded_live', 0, 'archive_mutated', false,
      'shed_snapshots', 0);
  end if;

  perform public.raise_ops_alert(
    'STORAGE_PRESSURE',
    case when v_band = 'critical' then 'critical' else 'warning' end,
    'STORAGE_PRESSURE',
    jsonb_build_object(
      'bytes', v_bytes,
      'budget_bytes', v_budget,
      'percent', v_percent,
      'band', v_band,
      'embedding_shed_days', case when v_band = 'critical' then v_critical_days else v_shed_days end));

  if v_percent >= 85 then
    with expendable as (
      select m.event_row_id
      from public.event_embeddings m
      join public.device_events e on e.id = m.event_row_id
      where e.retention_expires_at < now() - make_interval(days => v_shed_days)
      order by e.retention_expires_at, m.event_row_id
      limit 5000
    ), gone as (
      delete from public.event_embeddings m
       using expendable x
       where m.event_row_id = x.event_row_id
      returning m.event_row_id
    )
    select count(*) into v_shed from gone;
  end if;

  -- High pressure sheds only snapshots older than 24 hours. Critical pressure
  -- sheds any remaining snapshot, but both paths are oldest-first and bounded.
  if v_percent >= 95 then
    with expendable as (
      select s.device_id, s.event_id
      from public.screen_snapshots s
      order by s.received_at, s.device_id, s.event_id
      limit 20000
    ), gone as (
      delete from public.screen_snapshots s
       using expendable x
       where s.device_id = x.device_id
         and s.event_id = x.event_id
      returning s.event_id
    )
    select count(*) into v_shed_snapshots from gone;
  elsif v_percent >= 85 then
    with expendable as (
      select s.device_id, s.event_id
      from public.screen_snapshots s
      where s.received_at < now() - interval '24 hours'
      order by s.received_at, s.device_id, s.event_id
      limit 5000
    ), gone as (
      delete from public.screen_snapshots s
       using expendable x
       where s.device_id = x.device_id
         and s.event_id = x.event_id
      returning s.event_id
    )
    select count(*) into v_shed_snapshots from gone;
  end if;

  if v_percent >= 95 then
    with expendable as (
      select m.event_row_id
      from public.event_embeddings m
      join public.device_events e on e.id = m.event_row_id
      where e.retention_expires_at < now() - make_interval(days => v_critical_days)
      order by e.retention_expires_at, m.event_row_id
      limit 20000
    ), gone as (
      delete from public.event_embeddings m
       using expendable x
       where m.event_row_id = x.event_row_id
      returning m.event_row_id
    )
    select count(*) into v_shed from gone;

    v_offloaded := coalesce((public.job_offload_expired_v1(50000)) ->> 'offloaded', '0')::int;
  end if;

  return jsonb_build_object(
    'bytes', v_bytes,
    'budget_bytes', v_budget,
    'percent', v_percent,
    'band', v_band,
    'shed_embeddings', v_shed,
    'offloaded_live', v_offloaded,
    'archive_mutated', false,
    'shed_snapshots', v_shed_snapshots);
end;
$$;

revoke all on function public.job_storage_circuit_breaker_v1(bigint) from public, anon, authenticated;
grant execute on function public.job_storage_circuit_breaker_v1(bigint) to service_role;

comment on function public.job_storage_circuit_breaker_v1(bigint) is
  'Storage bands and alerts. Sheds only derived event_embeddings and screen_snapshots; archived_device_events is never updated or deleted here.';
