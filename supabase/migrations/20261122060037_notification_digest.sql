-- notification_digest — one row per notification, not one row per update
--
-- A messaging app updates a single notification as messages arrive. The event
-- stream keeps every update (it is append-only, and that history is the point),
-- but a parent reading a diary should see one entry per conversation with the
-- latest content and how many times it changed.
--
-- Grouping is by the device's `notification_key`, with the platform's group key
-- carried through so a parent can see that three conversations belong to the
-- same app-level group.

create or replace function public.rpc_notification_digest_v1(
  p_device uuid,
  p_limit integer default 100
)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  if p_limit is null or p_limit < 1 or p_limit > 500 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'limit must be between 1 and 500';
  end if;

  return coalesce((
    select jsonb_agg(entry order by entry ->> 'latest_at' desc)
    from (
      select jsonb_build_object(
               'notification_key', coalesce(e.payload ->> 'notification_key', e.event_id::text),
               'package', e.payload ->> 'package',
               'group_key', e.payload ->> 'group_key',
               'category', e.payload ->> 'category',
               'latest_at', max(e.observed_at),
               'updates', count(*),
               -- The newest payload wins; the earlier ones stay in the event
               -- stream for anyone who needs the history.
               'latest', (array_agg(e.payload order by e.observed_at desc))[1]
             ) as entry
      from public.device_events e
      where e.device_id = p_device
        and e.event_type = 'NOTIFICATION_POSTED'
      group by coalesce(e.payload ->> 'notification_key', e.event_id::text),
               e.payload ->> 'package',
               e.payload ->> 'group_key',
               e.payload ->> 'category'
      order by max(e.observed_at) desc
      limit p_limit
    ) grouped
  ), '[]'::jsonb);
end;
$$;

revoke all on function public.rpc_notification_digest_v1(uuid, integer) from public, anon;
grant execute on function public.rpc_notification_digest_v1(uuid, integer) to authenticated;
