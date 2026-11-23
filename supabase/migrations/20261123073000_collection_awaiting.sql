-- §23.5 "Everything required is being collected" was a claim about consent, not about
-- delivery. A phone that had agreed to screen capture and never sent a screen event got
-- that sentence, and its timeline was empty — indistinguishable from a quiet day. These
-- categories are now reported separately as `awaiting`: required, consented, and silent
-- for a day.

CREATE OR REPLACE FUNCTION public.device_collection_gaps(p_device uuid)
 RETURNS jsonb
 LANGUAGE plpgsql
 STABLE SECURITY DEFINER
 SET search_path TO 'public', 'pg_temp'
AS $function$
declare
  v_family uuid;
  v_required jsonb;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select pr.body #> '{rules,collection,required}'
    into v_required
  from public.policy_revisions pr
  where pr.device_id = p_device
  order by pr.revision desc
  limit 1;

  v_required := coalesce(v_required, '[]'::jsonb);

  return jsonb_build_object(
    'required', v_required,
    'unsatisfied', coalesce((
      select jsonb_agg(category)
      from (
        select value as category
        from jsonb_array_elements_text(v_required) value
        where not exists (
          select 1 from public.permission_consents c
          where c.device_id = p_device
            and c.category =
              case when value = 'notifications' then 'notification_text' else value end
            and c.enabled
            and c.created_at = (
              select max(c2.created_at) from public.permission_consents c2
              where c2.device_id = p_device
                and c2.category = c.category
            )
        )
      ) missing
    ), '[]'::jsonb),
    -- Required, consented, and still nothing has arrived. "Everything required is
    -- being collected" was asserted from consent flags alone, so a phone whose screen
    -- receiver never fires produced a reassuring sentence and an empty timeline — the
    -- parent reads that as a quiet evening rather than a broken permission.
    'awaiting', coalesce((
      select jsonb_agg(category order by category)
      from (
        select value as category
        from jsonb_array_elements_text(v_required) value
        where not exists (
          select 1
          from public.device_events e
          where e.device_id = p_device
            and e.observed_at >= now() - interval '24 hours'
            and case value
                  when 'screen' then e.event_type in ('SCREEN_ON', 'SCREEN_OFF', 'UNLOCK', 'LOCK')
                  when 'notifications' then e.event_type = 'NOTIFICATION_POSTED'
                  when 'notification_text' then e.event_type = 'NOTIFICATION_POSTED'
                  when 'screen_text' then e.event_type = 'SCREEN_TEXT'
                  when 'location' then e.event_type = 'LOCATION_SAMPLE'
                  when 'location_precise' then e.event_type = 'LOCATION_SAMPLE'
                  when 'usage' then false
                  else e.consent_category = value
                end
        )
        and (
          value <> 'usage' or not exists (
            select 1 from public.usage_buckets u
            where u.device_id = p_device and u.local_date >= current_date - 1
          )
        )
        and exists (
          select 1
          from public.permission_consents c
          where c.device_id = p_device
            and c.category = case when value = 'notifications' then 'notification_text' else value end
            and c.enabled
        )
      ) waiting
    ), '[]'::jsonb)
  );
end;
$function$;

grant execute on function public.device_collection_gaps(uuid) to authenticated;
