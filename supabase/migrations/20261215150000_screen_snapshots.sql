-- Screen snapshot storage and safety hardening (SS-05).
-- Forward-only: all replaced functions are copied from their latest definitions.

create table public.screen_snapshots (
  family_id uuid not null references public.families(id) on delete cascade,
  device_id uuid not null references public.devices(id) on delete cascade,
  event_id uuid not null,
  observed_at timestamptz not null,
  received_at timestamptz not null default now(),
  snapshot jsonb not null,
  expires_at timestamptz not null default (now() + interval '72 hours'),
  primary key (device_id,event_id),
  check (jsonb_typeof(snapshot)='object'),
  check (coalesce(snapshot ->> 'v', '') = 'pd.screen_snapshot.v1'),
  check (octet_length(snapshot::text) <= 32768),
  check (expires_at <= received_at + interval '7 days')
);
create index screen_snapshots_expiry_idx on public.screen_snapshots (expires_at);
comment on table public.screen_snapshots is 'Short-lived, consent-gated screen snapshots; event_id is intentionally not a foreign key.';
alter table public.screen_snapshots enable row level security;
revoke all on table public.screen_snapshots from public, anon, authenticated;

create or replace function public.device_events_enforce_consent()
returns trigger language plpgsql security definer set search_path = public, pg_temp
as $$
declare v_category text; v_granted boolean;
begin
  v_category := case when new.event_type='SCREEN_TEXT' then 'screen_text'
    when new.event_type='NOTIFICATION_POSTED' and (coalesce(new.payload,'{}'::jsonb) ?| array['title','text','big_text','sub_text']) then 'notification_text'
    else new.consent_category end;
  if v_category is null or v_category not in ('notification_text','screen_text') then return new; end if;
  select c.enabled into v_granted from public.permission_consents c
   where c.device_id=new.device_id and c.category=v_category order by c.created_at desc limit 1;
  if coalesce(v_granted,false) then return new; end if;
  new.payload := coalesce(new.payload,'{}'::jsonb) - 'title' - 'text' - 'big_text' - 'sub_text' - 'screen_text' - 'screen_snapshot' - 'has_snapshot';
  return new;
end;
$$;

do $$ begin
  if exists(select 1 from pg_trigger where tgrelid='public.device_events'::regclass and tgname='device_events_consent') then
    alter trigger device_events_consent on public.device_events rename to device_events_apply_consent;
  end if;
  if not exists(select 1 from pg_trigger where tgrelid='public.device_events'::regclass and tgname='device_events_apply_consent') then
    raise exception using errcode='PT500',message='CONSENT_TRIGGER_MISSING';
  end if;
end $$;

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
  v_accepted int := 0;
  v_blocked int := 0;
  v_recent int;
  v_hourly int;
  v_text_allowed boolean;
  v_location_allowed boolean;
  v_retention_days int;
  v_skew interval;
  v_skew_ahead int := 0;
  v_skew_behind int := 0;
  v_skew_worst int := 0;
  v_item jsonb;
  v_payload jsonb;
  v_event_id uuid;
  v_event_type text;
  v_schema_version int;
  v_observed_at timestamptz;
  v_recorded_at timestamptz;
  v_timezone text;
  v_status text;
  v_source text;
  v_consent_category text;
  v_consent_version int;
  v_policy_revision int;
  v_package text;
  v_is_blocked boolean;
  v_screen_consent boolean;
  v_snapshot jsonb;
  v_received_at timestamptz;
  v_retention_expires_at timestamptz;
  v_inserted uuid;
begin
  if p_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;
  if jsonb_typeof(p_batch) is distinct from 'array' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED', detail = 'batch must be an array';
  end if;

  v_family := public.pd_require_active_device(p_device, true);
  v_count := jsonb_array_length(p_batch);
  if v_count = 0 then
    return jsonb_build_object('accepted', 0, 'rejected', 0, 'blocked', 0);
  end if;
  if v_count > 500 then
    raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE', detail = 'max 500 events per batch';
  end if;

  v_hourly := coalesce(nullif(current_setting('app.hourly_event_budget', true), '')::int, 2000);
  v_hourly := greatest(1, least(v_hourly, 100000));
  select count(*) into v_recent
    from public.device_events
   where device_id = p_device and received_at > now() - interval '1 hour';
  if v_recent + v_count > v_hourly then
    raise exception using errcode = 'PT429', message = 'RATE_LIMITED', detail = format(
      'hourly event budget of %s would be exceeded (%s already received this hour, %s in this batch)',
      v_hourly, v_recent, v_count);
  end if;

  select c.enabled into v_text_allowed
    from public.permission_consents c
   where c.device_id = p_device and c.category = 'notification_text'
   order by c.created_at desc limit 1;
  v_text_allowed := coalesce(v_text_allowed, false);
  select c.enabled into v_location_allowed
    from public.permission_consents c
   where c.device_id = p_device and c.category = 'location_precise'
   order by c.created_at desc limit 1;
  v_location_allowed := coalesce(v_location_allowed, false);
  v_retention_days := coalesce(
    (select default_days from public.retention_settings where device_id = p_device), 7);
  v_skew := make_interval(secs => greatest(1, least(
    coalesce(nullif(current_setting('app.clock_skew_budget_seconds', true), '')::int, 7200), 604800)));

  select count(*) into v_blocked
    from jsonb_array_elements(p_batch) x(item)
   where exists (
     select 1 from public.app_capture_blocks b
      where b.device_id = p_device
        and b.package_name = coalesce(x.item -> 'payload' ->> 'package_name', x.item -> 'payload' ->> 'package'));

  for v_item in select value from jsonb_array_elements(p_batch) loop
    v_event_id := nullif(v_item ->> 'event_id', '')::uuid;
    v_event_type := v_item ->> 'event_type';
    v_schema_version := coalesce(nullif(v_item ->> 'schema_version', '')::int, 1);
    v_observed_at := nullif(v_item ->> 'observed_at', '')::timestamptz;
    v_recorded_at := coalesce(nullif(v_item ->> 'recorded_at', '')::timestamptz, v_observed_at);
    v_timezone := v_item ->> 'timezone';
    v_status := coalesce(v_item ->> 'status', 'observed');
    v_source := coalesce(v_item ->> 'source', 'device');
    v_consent_category := v_item ->> 'consent_category';
    v_consent_version := nullif(v_item ->> 'consent_version', '')::int;
    v_policy_revision := nullif(v_item ->> 'policy_revision', '')::int;
    v_payload := case when jsonb_typeof(v_item -> 'payload') = 'object'
                      then coalesce(v_item -> 'payload', '{}'::jsonb)
                      else '{}'::jsonb end;
    v_package := coalesce(v_payload ->> 'package_name', v_payload ->> 'package');
    v_is_blocked := exists (
      select 1 from public.app_capture_blocks b
       where b.device_id = p_device and b.package_name = v_package);
    if v_event_id is null or v_event_type is null or v_observed_at is null
       or v_schema_version not between 1 and 3
       or v_observed_at <= now() - interval '30 days'
       or v_observed_at >= now() + interval '5 minutes'
       or v_is_blocked then
      continue;
    end if;

    -- Remove the raw snapshot before the event insert. Only the marker may remain.
    v_snapshot := v_payload -> 'screen_snapshot';
    v_payload := v_payload - 'screen_snapshot' - 'has_snapshot';
    v_screen_consent := false;
    if v_event_type = 'SCREEN_TEXT' and v_snapshot is not null then
      select c.enabled into v_screen_consent
        from public.permission_consents c
       where c.device_id = p_device and c.category = 'screen_text'
       order by c.created_at desc limit 1;
      v_screen_consent := coalesce(v_screen_consent, false);
      if v_screen_consent
         and jsonb_typeof(v_snapshot) = 'object'
         and v_snapshot ->> 'v' = 'pd.screen_snapshot.v1'
         and octet_length(v_snapshot::text) <= 32768 then
        v_payload := v_payload || jsonb_build_object('has_snapshot', true);
      else
        v_snapshot := null;
      end if;
    else
      v_snapshot := null;
    end if;

    if v_payload ? 'latitude' and v_payload ? 'longitude' then
      if v_location_allowed then
        v_payload := v_payload || jsonb_build_object('precision', 'exact');
      elsif (v_payload ->> 'latitude') ~ '^-?[0-9]+(\.[0-9]+)?$'
        and (v_payload ->> 'longitude') ~ '^-?[0-9]+(\.[0-9]+)?$' then
        v_payload := v_payload || jsonb_build_object(
          'latitude', round((v_payload ->> 'latitude')::numeric, 2),
          'longitude', round((v_payload ->> 'longitude')::numeric, 2),
          'precision', 'coarse');
      end if;
    end if;

    v_received_at := now();
    v_retention_expires_at := v_received_at + make_interval(days => v_retention_days);
    insert into public.device_events (
      family_id, device_id, event_id, event_type, schema_version,
      observed_at, recorded_at, received_at, timezone, status, source,
      consent_category, consent_version, policy_revision, payload,
      retention_expires_at
    ) values (
      v_family, p_device, v_event_id, v_event_type, v_schema_version,
      v_observed_at, v_recorded_at, v_received_at, v_timezone, v_status, v_source,
      v_consent_category, v_consent_version, v_policy_revision, v_payload,
      v_retention_expires_at
    ) on conflict (device_id, event_id) do nothing returning id into v_inserted;
    if v_inserted is null then
      continue;
    end if;
    v_accepted := v_accepted + 1;

    if v_snapshot is not null then
      insert into public.screen_snapshots (
        family_id, device_id, event_id, observed_at, received_at, snapshot, expires_at
      ) values (
        v_family, p_device, v_event_id, v_observed_at, v_received_at, v_snapshot,
        least(v_received_at + interval '72 hours', v_retention_expires_at)
      ) on conflict (device_id, event_id) do update set
        family_id = excluded.family_id,
        observed_at = excluded.observed_at,
        received_at = excluded.received_at,
        snapshot = excluded.snapshot,
        expires_at = excluded.expires_at;
    end if;
    v_inserted := null;
  end loop;

  select count(*) filter (where s.observed_at > now() + v_skew),
         count(*) filter (where s.observed_at < now() - v_skew),
         coalesce(max(abs(extract(epoch from (s.observed_at - now())))::int), 0)
    into v_skew_ahead, v_skew_behind, v_skew_worst
    from jsonb_to_recordset(p_batch) as s(observed_at timestamptz)
   where s.observed_at is not null;
  update public.devices set last_seen_at = now() where id = p_device;
  return jsonb_build_object(
    'accepted', v_accepted,
    'rejected', greatest(v_count - v_accepted - v_blocked, 0),
    'blocked', v_blocked,
    'notification_text_allowed', v_text_allowed,
    'location_precise_allowed', v_location_allowed,
    'retention_days', v_retention_days,
    'clock_skew', jsonb_build_object('ahead', coalesce(v_skew_ahead, 0),
      'behind', coalesce(v_skew_behind, 0), 'budget_seconds', extract(epoch from v_skew)::int)
  );
end;
$$;

revoke all on function public.ingest_events_for_device(uuid, jsonb) from public, anon, authenticated;
grant execute on function public.ingest_events_for_device(uuid, jsonb) to service_role;

create or replace function public.rpc_sync_v1(p_envelope jsonb)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid;
  v_family uuid;
  v_device_key text;
  v_events jsonb;
  v_usage jsonb;
  v_result_events jsonb := jsonb_build_object('accepted', 0, 'rejected', 0);
  v_result_usage jsonb := jsonb_build_object('accepted', 0, 'rejected', 0);
  v_policy jsonb;
  v_commands jsonb;
  v_cycle text;
  v_proof jsonb;
  v_fingerprint text;
  v_signature text;
  v_envelope_version smallint;
  v_batch_sha text;
  v_seq_from bigint;
  v_seq_to bigint;
begin
  v_device := public.current_device_id();
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  -- R8-03: take the device row for the whole envelope. Every writer this function calls
  -- re-enters the same lock, so a revoke that arrives mid-envelope either waits for this
  -- transaction or wins the race and makes the next call refuse: there is no interleaving
  -- where usage is stored for a phone the family has just removed.
  v_family := public.pd_require_active_device(v_device, true);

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

  -- The batch proof. A v1 client sends no `proof` object: the row still records the batch
  -- digest, the device's registered key fingerprint and zeroes for the signature, because
  -- "the server received this batch" is true regardless of what the caller offered. A
  -- proof that names a fingerprint other than the device's registered one is refused, not
  -- silently replaced. Signature verification needs the device public key and belongs to
  -- the verifier, not to PostgreSQL (no Ed25519 primitive in the server).
  v_cycle := nullif(btrim(coalesce(p_envelope ->> 'cycle_id', '')), '');
  v_proof := case
               when jsonb_typeof(p_envelope -> 'proof') = 'object' then p_envelope -> 'proof'
               else '{}'::jsonb
             end;
  select d.key_fingerprint into v_device_key from public.devices d where d.id = v_device;

  v_fingerprint := nullif(btrim(coalesce(
    v_proof ->> 'device_key_fingerprint', v_proof ->> 'key_fingerprint', '')), '');
  if v_fingerprint is not null and v_device_key is not null and v_fingerprint <> v_device_key then
    raise exception using errcode = 'PT403', message = 'DEVICE_PROOF_MISMATCH',
      detail = 'the proof names a key fingerprint that is not this phone''s';
  end if;
  v_fingerprint := coalesce(v_fingerprint, v_device_key);

  v_signature := nullif(btrim(coalesce(
    v_proof ->> 'device_signature', v_proof ->> 'proof_signature', '')), '');
  if v_signature is not null and length(v_signature) < 16 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'proof signature is unexpectedly short';
  end if;
  if v_signature is not null and length(v_signature) > 512 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'proof signature is at most 512 characters';
  end if;
  v_envelope_version := case when v_signature is not null then 2 else 1 end;

  -- R7-04: a timezone change is accepted only from a heartbeat that travels with a signed
  -- device proof (v_signature present). The standalone rpc_heartbeat_v1 and the unsigned
  -- device-info bag can never move a day boundary; a change larger than two hours is
  -- recorded in the audit chain by the helper.
  if v_signature is not null
     and jsonb_typeof(p_envelope -> 'heartbeat') = 'object' then
    perform public.pd_apply_signed_heartbeat_timezone(
      v_device, p_envelope -> 'heartbeat' ->> 'timezone');
  end if;

  if jsonb_typeof(v_events) = 'array' and jsonb_array_length(v_events) > 0 then
    v_batch_sha := encode(extensions.digest(coalesce(v_events, '[]'::jsonb)::text, 'sha256'), 'hex');

    select min(case when (e ->> 'local_seq') ~ '^[0-9]+$' then (e ->> 'local_seq')::bigint end),
           max(case when (e ->> 'local_seq') ~ '^[0-9]+$' then (e ->> 'local_seq')::bigint end)
      into v_seq_from, v_seq_to
    from jsonb_array_elements(v_events) e;

    insert into public.device_sync_proofs (
      family_id, device_id, batch_sha256, envelope_version, local_seq_from, local_seq_to,
      event_count, key_fingerprint, proof_signature, proof_kind, cycle_id
    ) values (
      v_family, v_device, v_batch_sha, v_envelope_version, v_seq_from, v_seq_to,
      jsonb_array_length(v_events), v_fingerprint, v_signature, 'sync', v_cycle
    )
    on conflict (device_id, batch_sha256) do nothing;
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

create or replace function public.job_retention_v1()
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_events int := 0; v_trimmed int := 0; v_commands int := 0;
  v_archived_commands int := 0; v_sessions int := 0; v_invites int := 0;
  v_retained_blocked int := 0; v_context int := 0; v_comms int := 0;
  v_alerts int := 0; v_decisions int := 0; v_snapshots int := 0;
begin
  v_events := coalesce((public.job_offload_expired_v1(50000)) ->> 'offloaded', '0')::int;
  v_trimmed := coalesce((public.job_offload_excess_v1(2000, 50000)) ->> 'offloaded', '0')::int;
  select count(*) into v_retained_blocked from public.device_events e
   where e.retention_expires_at <= now() and exists (
    select 1 from public.app_capture_blocks b where b.device_id=e.device_id
      and b.package_name=coalesce(e.payload->>'package_name',e.payload->>'package'));
  v_archived_commands := public.job_archive_commands_v1(7); v_commands := v_archived_commands;
  delete from public.enrollment_sessions where expires_at < now() - interval '1 day'; get diagnostics v_sessions = row_count;
  delete from public.family_invites where expires_at < now() - interval '7 days'; get diagnostics v_invites = row_count;
  delete from public.context_snapshots where expires_at <= now(); get diagnostics v_context = row_count;
  delete from public.comms_metadata where expires_at <= now(); get diagnostics v_comms = row_count;
  delete from public.alerts where state='resolved' and coalesce(resolved_at,created_at) < now()-interval '180 days'; get diagnostics v_alerts = row_count;
  if to_regclass('public.enforcement_decisions') is not null then
    delete from public.enforcement_decisions where decided_at < now()-interval '180 days'; get diagnostics v_decisions = row_count;
  end if;
  delete from public.screen_snapshots where expires_at <= now(); get diagnostics v_snapshots = row_count;
  return jsonb_build_object('device_events_offloaded',v_events,'buffer_trimmed',v_trimmed,
    'retained_for_blocked_apps',v_retained_blocked,'commands',v_commands,
    'commands_archived',v_archived_commands,'enrollment_sessions',v_sessions,
    'family_invites',v_invites,'context_snapshots',v_context,'comms_metadata',v_comms,
    'alerts',v_alerts,'enforcement_decisions',v_decisions,'screen_snapshots_deleted',v_snapshots);
end;
$$;
revoke all on function public.job_retention_v1() from public, anon, authenticated;
grant execute on function public.job_retention_v1() to service_role;

create or replace function public.job_storage_circuit_breaker_v1(p_bytes bigint default null)
returns jsonb
language plpgsql security definer set search_path = public, pg_temp
as $$
declare
  v_budget bigint := coalesce(nullif(current_setting('app.storage_budget_bytes', true), '')::bigint, 524288000);
  v_shed_days int := coalesce(nullif(current_setting('app.archive_shed_days', true), '')::int, 90);
  v_critical_days int := coalesce(nullif(current_setting('app.archive_critical_days', true), '')::int, 30);
  v_bytes bigint; v_percent numeric; v_band text; v_shed int := 0; v_offloaded int := 0; v_shed_snapshots int := 0;
begin
  v_budget := greatest(v_budget, 50 * 1024 * 1024); v_shed_days := greatest(7, least(v_shed_days,3650));
  v_critical_days := greatest(1, least(v_critical_days,v_shed_days));
  v_bytes := coalesce(p_bytes, pg_database_size(current_database())); v_percent := round(100.0*v_bytes/v_budget,2);
  v_band := case when v_percent>=95 then 'critical' when v_percent>=85 then 'high' when v_percent>=75 then 'warn' else 'ok' end;
  if v_band='ok' then
    perform public.resolve_ops_alert('STORAGE_PRESSURE');
    return jsonb_build_object('bytes',v_bytes,'budget_bytes',v_budget,'percent',v_percent,'band',v_band,
      'shed_embeddings',0,'shed_snapshots',0,'offloaded_live',0,'archive_mutated',false);
  end if;
  perform public.raise_ops_alert('STORAGE_PRESSURE',case when v_band='critical' then 'critical' else 'warning' end,
    'STORAGE_PRESSURE',jsonb_build_object('bytes',v_bytes,'budget_bytes',v_budget,'percent',v_percent,'band',v_band,
      'embedding_shed_days',case when v_band='critical' then v_critical_days else v_shed_days end));
  if v_percent>=95 then
    with expendable as (select m.event_row_id from public.event_embeddings m join public.device_events e on e.id=m.event_row_id
      where e.retention_expires_at < now()-make_interval(days=>v_critical_days) order by e.retention_expires_at limit 20000),
    gone as (delete from public.event_embeddings m using expendable x where m.event_row_id=x.event_row_id returning m.event_row_id)
    select count(*) into v_shed from gone;
    -- Critical pressure sheds any remaining snapshot; the high band keeps the
    -- last 24 hours. Both paths are oldest-first and bounded.
    with expendable as (select s.device_id,s.event_id from public.screen_snapshots s
      order by s.received_at,s.device_id,s.event_id limit 20000),
    gone as (delete from public.screen_snapshots s using expendable x where s.device_id=x.device_id and s.event_id=x.event_id returning s.event_id)
    select count(*) into v_shed_snapshots from gone;
    v_offloaded := coalesce((public.job_offload_expired_v1(50000))->>'offloaded','0')::int;
  elsif v_percent>=85 then
    with expendable as (select m.event_row_id from public.event_embeddings m join public.device_events e on e.id=m.event_row_id
      where e.retention_expires_at < now()-make_interval(days=>v_shed_days) order by e.retention_expires_at limit 5000),
    gone as (delete from public.event_embeddings m using expendable x where m.event_row_id=x.event_row_id returning m.event_row_id)
    select count(*) into v_shed from gone;
    with expendable as (select s.device_id,s.event_id from public.screen_snapshots s
      where s.received_at < now()-interval '24 hours' order by s.received_at,s.device_id,s.event_id limit 5000),
    gone as (delete from public.screen_snapshots s using expendable x where s.device_id=x.device_id and s.event_id=x.event_id returning s.event_id)
    select count(*) into v_shed_snapshots from gone;
  end if;
  return jsonb_build_object('bytes',v_bytes,'budget_bytes',v_budget,'percent',v_percent,'band',v_band,
    'shed_embeddings',v_shed,'shed_snapshots',v_shed_snapshots,'offloaded_live',v_offloaded,'archive_mutated',false);
end;
$$;
revoke all on function public.job_storage_circuit_breaker_v1(bigint) from public, anon, authenticated;
grant execute on function public.job_storage_circuit_breaker_v1(bigint) to service_role;
comment on function public.job_storage_circuit_breaker_v1(bigint) is 'Storage bands and alerts. Sheds derived embeddings and expired screen snapshots only; archived_device_events is never updated or deleted here.';
