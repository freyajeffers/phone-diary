-- §22.12 item 4 — export custody, the child's half.
--
-- The decision was "both": the parent's copy already exists at
-- /f/:family/devices/:device/export, and the child is entitled to the same file about
-- themselves. That is not a courtesy — a diary kept on someone without their own copy
-- is surveillance with a receipt.
--
-- Authorised as the *device*, not as a family member: `current_device_id()` resolves
-- from the caller's own device row, so this function can only ever return the phone's
-- own events. There is no parameter that widens it, which is the point.

create or replace function public.rpc_export_device_events_v1(
  p_from timestamptz default now() - interval '7 days',
  p_to timestamptz default now(),
  p_limit integer default 5000)
returns jsonb
language plpgsql
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_device uuid := public.current_device_id();
  v_rows jsonb;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'this export is for the phone itself; a parent uses /f/…/export';
  end if;

  if p_to <= p_from then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'the window ends before it starts';
  end if;

  -- A cap rather than pagination: the child's copy is a file they keep, not a data
  -- feed, and an unbounded read is how a free-tier database dies.
  if p_limit not between 1 and 10000 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'limit must be between 1 and 10000';
  end if;

  select coalesce(jsonb_agg(row_to_json(t) order by t.observed_at), '[]'::jsonb)
    into v_rows
  from (
    select e.event_id,
           e.event_type,
           e.observed_at,
           e.recorded_at,
           e.status,
           e.consent_category,
           e.payload ->> 'package_name' as package,
           e.payload ->> 'label' as label,
           e.payload ->> 'title' as title,
           -- Screen text and notification text are the same thing to the person
           -- reading the file; event_type is what distinguishes them.
           coalesce(e.payload ->> 'text', e.payload ->> 'screen_text') as text,
           e.payload ->> 'latitude' as latitude,
           e.payload ->> 'longitude' as longitude,
           e.payload ->> 'precision' as precision
    from public.device_events e
    where e.device_id = v_device
      and e.observed_at >= p_from
      and e.observed_at < p_to
    order by e.observed_at
    limit p_limit
  ) t;

  return jsonb_build_object(
    'device_id', v_device,
    'from', p_from,
    'to', p_to,
    'limit', p_limit,
    'count', jsonb_array_length(v_rows),
    'rows', v_rows);
end;
$function$;

comment on function public.rpc_export_device_events_v1(timestamptz, timestamptz, integer) is
  'The phone''s own events, for the child''s copy of their diary. Scoped by '
  'current_device_id(): a parent token gets PT403 rather than another family''s rows.';

grant execute on function public.rpc_export_device_events_v1(timestamptz, timestamptz, integer)
  to authenticated;
