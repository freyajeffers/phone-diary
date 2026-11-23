-- §23.5 follow-up: a day cannot contain more than a day.
--
-- The family page showed "1d 0h reported" for a phone set up 39 minutes earlier. The
-- rows were real: Waydroid's usage statistics report each package's foreground time
-- independently, so five packages summed to ~25 hours inside one day. On a real phone
-- the same arithmetic error appears whenever counts overlap, and it produces a number a
-- parent can disprove with a clock — the fastest way to lose their trust in every other
-- number on the page.
--
-- The figure is now capped at the time the window has actually contained, with
-- `clamped` carrying the fact so the page can say what it did instead of presenting an
-- upper bound as a measurement. Capping is not inventing data: it is refusing to print
-- a total that is impossible by definition.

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
  v_ceiling bigint;
  v_clamped boolean := false;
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

  v_ceiling := greatest(0, extract(epoch from (now() - v_start)))::bigint;
  if v_seconds > v_ceiling then
    v_clamped := true;
    v_seconds := v_ceiling;
  end if;

  return jsonb_build_object(
    'seconds', v_seconds,
    'basis', v_basis,
    'window_start', v_start,
    'local_day', v_day,
    'timezone', v_tz,
    'paired_at', v_paired,
    'ceiling_seconds', v_ceiling,
    'clamped', v_clamped);
end;
$function$;

comment on function public.rpc_device_usage_v1(uuid) is
  'Usage for the current window with its basis. Capped at the seconds the window has '
  'contained, with clamped=true, because overlapping device counters can sum to more '
  'than a day and an impossible total costs more trust than a conservative one.';
