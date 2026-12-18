begin;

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
     or p_offset is null or p_offset < 0 or p_offset > 1000000 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'limit must be between 1 and 500 and offset must be between 0 and 1000000';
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
  'Owner/parent-only, audited paginated call-log metadata. Raw phone numbers are redacted; peer hashes are returned when supplied. Offset is bounded at 1000000.';

commit;
