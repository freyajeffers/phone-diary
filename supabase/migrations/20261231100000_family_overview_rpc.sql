-- Composite family overview RPC (rpc_family_overview_v1).
--
-- Collapses family deletion status, Release 0.3 overview, non-revoked devices,
-- pending time requests, latest guard events, device usage (delegated to
-- rpc_device_usage_v1), day usage buckets, installed apps, and capabilities into
-- a single authenticated round-trip.
--
-- Class D location reads (rpc_home_status_v1, rpc_latest_location_v1) remain
-- outside this function so location audit logging and graceful homeNotice
-- degradation stay isolated from ordinary household reads.

begin;

create or replace function public.rpc_family_overview_v1(p_family uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path = pg_catalog, public
as $$
declare
  v_role text;
  v_has_devices boolean;
  v_deletion jsonb;
  v_release jsonb;
  v_devices jsonb := '[]'::jsonb;
  v_dev record;
  v_usage jsonb;
  v_local_day date;
  v_usage_rows jsonb;
  v_pending_asks jsonb;
  v_guard_event jsonb;
  v_apps jsonb;
  v_capabilities jsonb;
begin
  v_role := public.require_family_role(p_family, array['owner', 'parent', 'viewer']);

  select exists (
    select 1
    from public.devices d
    where d.family_id = p_family
      and d.enrollment_state <> 'revoked'
  ) into v_has_devices;

  if v_has_devices then
    perform public.require_family_role(p_family, array['owner', 'parent']);
  end if;

  v_deletion := public.rpc_family_deletion_status_v1(p_family);
  v_release := public.rpc_release03_overview_v1(p_family);

  for v_dev in
    select
      d.id,
      d.nickname,
      d.nickname_set_by,
      d.model,
      d.platform,
      d.timezone,
      d.enrollment_state,
      d.policy_state,
      d.last_seen_at,
      d.last_policy_revision,
      d.app_version,
      d.created_at
    from public.devices d
    where d.family_id = p_family
      and d.enrollment_state <> 'revoked'
    order by d.created_at asc
  loop
    v_usage := public.rpc_device_usage_v1(v_dev.id);
    v_local_day := nullif(v_usage ->> 'local_day', '')::date;

    if v_local_day is not null then
      select coalesce(
        jsonb_agg(
          jsonb_build_object(
            'package_name', u.package_name,
            'category', u.category,
            'foreground_seconds', u.foreground_seconds,
            'completeness', u.completeness
          )
        ),
        '[]'::jsonb
      )
      into v_usage_rows
      from public.usage_buckets u
      where u.device_id = v_dev.id
        and u.local_date = v_local_day;
    else
      v_usage_rows := '[]'::jsonb;
    end if;

    select coalesce(
      jsonb_agg(
        jsonb_build_object(
          'id', r.id,
          'package_name', r.package_name,
          'minutes_requested', r.minutes_requested,
          'note', r.note,
          'created_at', r.created_at
        )
        order by r.created_at asc
      ),
      '[]'::jsonb
    )
    into v_pending_asks
    from public.time_requests r
    where r.device_id = v_dev.id
      and r.state = 'pending';

    v_guard_event := public.rpc_latest_guard_event_v1(v_dev.id);
    v_apps := public.rpc_device_apps_v1(v_dev.id);

    select coalesce(
      jsonb_agg(
        jsonb_build_object(
          'capability', c.capability,
          'state', c.state,
          'checked_at', c.checked_at,
          'payload', c.payload
        )
      ),
      '[]'::jsonb
    )
    into v_capabilities
    from public.device_capabilities c
    where c.device_id = v_dev.id;

    v_devices := v_devices || jsonb_build_array(
      jsonb_build_object(
        'id', v_dev.id,
        'nickname', v_dev.nickname,
        'nickname_set_by', v_dev.nickname_set_by,
        'model', v_dev.model,
        'platform', v_dev.platform,
        'timezone', v_dev.timezone,
        'enrollment_state', v_dev.enrollment_state,
        'policy_state', v_dev.policy_state,
        'last_seen_at', v_dev.last_seen_at,
        'last_policy_revision', v_dev.last_policy_revision,
        'app_version', v_dev.app_version,
        'created_at', v_dev.created_at,
        'pending_time_requests', v_pending_asks,
        'latest_guard_event', v_guard_event,
        'usage', v_usage,
        'usage_rows', v_usage_rows,
        'apps', v_apps,
        'capabilities', v_capabilities
      )
    );
  end loop;

  return jsonb_build_object(
    'deletion', v_deletion,
    'release', v_release,
    'devices', v_devices
  );
end;
$$;

revoke all on function public.rpc_family_overview_v1(uuid) from public, anon;
grant execute on function public.rpc_family_overview_v1(uuid) to authenticated;

commit;
