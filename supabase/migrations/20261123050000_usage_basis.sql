-- §23.5 Numbers that state their basis.
--
-- The portal said "20h 7m today" about a phone paired a minute earlier. The figure came
-- from the platform's counters, which is deliberate (0.2.0 seeds them so a child cannot
-- spend the morning's allowance afterwards) — so the number is right and the *sentence*
-- was wrong. On the first day there is no "today" that the phone can honestly report:
-- it can only report what happened while it existed.
--
-- This returns the figure with the basis it was measured on, so no page has to guess:
--   since_pairing — the device is less than 24h old; the window starts when it paired
--   today         — otherwise, the local day
-- The portal renders the basis; the number is never shown bare.

create or replace function public.rpc_device_usage_v1(p_device uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_family uuid;
  v_tz text;
  v_paired timestamptz;
  v_basis text;
  v_start timestamptz;
  v_day date;
  v_seconds bigint;
begin
  select d.family_id, coalesce(nullif(d.timezone, ''), 'UTC'), d.created_at
    into v_family, v_tz, v_paired
  from public.devices d
  where d.id = p_device;

  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  perform public.require_family_role(v_family, array['owner', 'parent']);

  if now() - v_paired < interval '24 hours' then
    v_basis := 'since_pairing';
    v_start := v_paired;
  else
    v_basis := 'today';
    v_start := date_trunc('day', now() at time zone v_tz) at time zone v_tz;
  end if;

  v_day := (v_start at time zone v_tz)::date;

  select coalesce(sum(u.foreground_seconds), 0)
    into v_seconds
  from public.usage_buckets u
  where u.device_id = p_device
    and u.local_date = v_day;

  return jsonb_build_object(
    'seconds', v_seconds,
    'basis', v_basis,
    'window_start', v_start,
    'local_day', v_day,
    'timezone', v_tz,
    'paired_at', v_paired);
end;
$function$;

comment on function public.rpc_device_usage_v1(uuid) is
  'Foreground usage with the basis it was measured on: since_pairing while the device is '
  'under a day old, otherwise today. A number without its basis is how "20h 7m today" '
  'happened on a phone that had existed for a minute.';

grant execute on function public.rpc_device_usage_v1(uuid) to authenticated;
