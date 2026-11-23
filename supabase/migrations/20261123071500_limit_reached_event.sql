-- §23.4/§23.18: a limit that fires must be visible to both people it concerns.
--
-- Until now the child saw "Time's up for Browser" and the parent saw nothing at all: no
-- event was written when a limit blocked an app, so the diary showed a gap and the
-- family page could not say a limit had ever been enforced. A monitoring product whose
-- enforcement is invisible is half a product: the child thinks it is a glitch, and the
-- parent cannot tell a working limit from a phone that stopped syncing.
--
-- Both functions are rebuilt from their live definitions rather than retyped: a
-- hand-copied body once silently dropped a normalisation added by a later migration.

CREATE OR REPLACE FUNCTION public.event_type_allowed(p_type text)
 RETURNS boolean
 LANGUAGE sql
 IMMUTABLE
AS $function$
  select p_type in (
    'APP_INSTALLED', 'APP_UNINSTALLED', 'APP_UPDATED',
    'APP_FOREGROUND_STARTED', 'APP_FOREGROUND_ENDED',
    'NOTIFICATION_POSTED', 'SCREEN_TEXT', 'SCREEN_ON', 'SCREEN_OFF',
    'UNLOCK', 'LOCK', 'LOCATION_SAMPLE', 'BOOT',
    'DEVICE_HEARTBEAT', 'HEARTBEAT_COMPLETED',
    'LIMIT_REACHED'
  );
$function$;

CREATE OR REPLACE FUNCTION public.rpc_activity_v1(p_device uuid, p_limit integer DEFAULT 100)
 RETURNS jsonb
 LANGUAGE plpgsql
 STABLE SECURITY DEFINER
 SET search_path TO 'public', 'pg_temp'
AS $function$
declare
  v_family uuid;
  v_result jsonb;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select coalesce(jsonb_agg(row_to_json(t)::jsonb order by t.observed_at desc), '[]'::jsonb)
    into v_result
  from (
    select e.event_type,
           coalesce(e.payload ->> 'package_name', e.payload ->> 'package') as package,
           e.payload ->> 'label' as label,
           e.payload ->> 'title' as title,
           e.payload ->> 'precision' as precision,
           (e.payload ->> 'duration_seconds')::int as duration_seconds,
           left(coalesce(e.payload ->> 'screen_text', e.payload ->> 'text', ''), 2048) as text,
           (e.payload ->> 'truncated')::boolean as truncated,
           e.observed_at
    from public.device_events e
    where e.device_id = p_device
      and e.event_type in (
        'APP_FOREGROUND_STARTED', 'APP_FOREGROUND_ENDED',
        'APP_INSTALLED', 'APP_UNINSTALLED', 'APP_UPDATED',
        'NOTIFICATION_POSTED', 'SCREEN_TEXT',
        'SCREEN_ON', 'SCREEN_OFF', 'UNLOCK', 'LOCK', 'BOOT',
           'LIMIT_REACHED')
    order by e.observed_at desc
    limit greatest(1, least(p_limit, 500))
  ) t;

  return v_result;
end;
$function$;
