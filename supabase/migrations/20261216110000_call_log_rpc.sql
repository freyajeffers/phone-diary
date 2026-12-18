-- KB-CALL-01 — closed call-log capability and audited parent read.
--
-- Call-log rows remain in the append-only device event buffer. The parent-facing
-- function is the only API read path: it derives the family from the device,
-- enforces owner/parent membership, and records a Class-D read before returning
-- the bounded page. Raw phone numbers are never returned; a peer hash or an
-- explicit redacted peer is exposed through the stable `number` response key.
begin;

-- `pd_audit_sensitive_read` is deliberately closed over categories. Keep the
-- existing categories and add calls rather than replacing the reader contract.
create or replace function public.pd_sensitive_read_categories()
returns text[]
language sql
immutable
set search_path = public, pg_temp
as $$
  select array['diary', 'export', 'audit', 'location', 'calls']::text[];
$$;

revoke all on function public.pd_sensitive_read_categories() from public, anon, authenticated;

-- Preserve the complete current capability contract while adding call_log.
create or replace function public.rpc_report_capabilities_v1(p_capabilities jsonb)
returns jsonb
language plpgsql
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_device uuid := public.current_device_id();
  v_item jsonb;
  v_name text;
  v_state text;
  v_count integer := 0;
  v_known constant text[] := array[
    'location', 'location_precise', 'location_background',
    'usage_access', 'notification_access', 'accessibility', 'envelope_v2',
    'call_log'
  ];
  v_states constant text[] := array[
    'granted', 'denied', 'limited', 'unavailable', 'not_requested', 'policy_restricted'
  ];
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if p_capabilities is null or jsonb_typeof(p_capabilities) <> 'array' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'capabilities must be an array';
  end if;

  for v_item in select * from jsonb_array_elements(p_capabilities) loop
    v_name := v_item ->> 'capability';
    v_state := v_item ->> 'state';

    if v_name is null or not (v_name = any (v_known)) then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('unknown capability: %s', coalesce(v_name, '(null)'));
    end if;

    if v_state is null or not (v_state = any (v_states)) then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('unknown state for %s: %s', v_name, coalesce(v_state, '(null)'));
    end if;

    insert into public.device_capabilities as c (device_id, capability, state, checked_at)
    values (v_device, v_name, v_state, now())
    on conflict (device_id, capability) do update
      set state = excluded.state, checked_at = excluded.checked_at;

    v_count := v_count + 1;
  end loop;

  return jsonb_build_object('reported', v_count);
end;
$function$;

comment on function public.rpc_report_capabilities_v1(jsonb) is
  'Capabilities the device reports as grants: location, location_precise, '
  'location_background, usage_access, notification_access, accessibility, envelope_v2, call_log. '
  'Device ownership travels in devices.info instead.';
grant execute on function public.rpc_report_capabilities_v1(jsonb) to authenticated;

create or replace function public.rpc_call_log_v1(
  p_device uuid,
  p_limit integer default 50,
  p_offset integer default 0
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $function$
declare
  v_family uuid;
  v_result jsonb;
  v_total integer;
begin
  if p_limit is null or p_limit < 1 or p_limit > 500
     or p_offset is null or p_offset < 0 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'limit must be between 1 and 500 and offset must be non-negative';
  end if;

  select d.family_id into v_family
  from public.devices d
  where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select count(*)::integer into v_total
  from public.device_events e
  where e.device_id = p_device
    and e.event_type = 'CALL_LOG'
    and coalesce(e.payload ->> 'call_type', e.payload ->> 'direction')
      in ('incoming', 'outgoing', 'missed', 'rejected');

  select coalesce(jsonb_agg(row_to_json(page)::jsonb order by page.observed_at desc, page.id desc), '[]'::jsonb)
    into v_result
  from (
    select e.id,
           e.observed_at,
           coalesce(e.payload ->> 'call_type', e.payload ->> 'direction') as call_type,
           coalesce(
             e.payload ->> 'redacted_peer',
             e.payload ->> 'peer',
             e.payload ->> 'peer_hash',
             case when e.payload ? 'number' then '[redacted]' else null end
           ) as number,
           case
             when e.payload ->> 'duration_seconds' ~ '^[0-9]{1,10}$'
               then case
                 when (e.payload ->> 'duration_seconds')::bigint <= 2147483647
                   then (e.payload ->> 'duration_seconds')::integer
                 else null
               end
             else null
           end as duration_seconds
    from public.device_events e
    where e.device_id = p_device
      and e.event_type = 'CALL_LOG'
      and coalesce(e.payload ->> 'call_type', e.payload ->> 'direction')
        in ('incoming', 'outgoing', 'missed', 'rejected')
    order by e.observed_at desc, e.id desc
    limit p_limit offset p_offset
  ) page;

  perform public.pd_audit_sensitive_read(v_family, p_device, 'calls', v_total, null);
  return jsonb_build_object('results', v_result, 'total', v_total);
end;
$function$;

revoke all on function public.rpc_call_log_v1(uuid, integer, integer) from public, anon;
grant execute on function public.rpc_call_log_v1(uuid, integer, integer) to authenticated;

comment on function public.rpc_call_log_v1(uuid, integer, integer) is
  'Owner/parent-only, audited paginated call-log metadata. Raw phone numbers are redacted; peer hashes are returned when supplied.';

commit;
