-- device_app_quarantine — an app that arrived without asking, waiting for a parent
--
-- Phase 19's quarantine: a managed phone suspends a newly installed app and tells the
-- portal it is waiting, rather than either letting it run unsupervised or blocking it
-- silently. The inventory row is the right place for that state because it is a fact
-- about an installed app ("this one is suspended pending approval"), it is replaced on
-- every report, and the parent page that approves it is already reading this table.
--
-- Additive: the column defaults to NULL, every existing row reads as "not quarantined",
-- and every caller that does not send the flag keeps working unchanged.
--
-- `rpc_report_apps_v1` is reproduced from 20261209200000 — its newest definition, which
-- records a device-signed proof for every row — with one column added. Copying an older
-- body here would have silently reopened the R7-02 hole that migration closed.
begin;

alter table public.device_apps
  add column if not exists quarantined_at timestamptz;

comment on column public.device_apps.quarantined_at is
  'When the phone suspended this app pending a parent''s approval; NULL when it is not quarantined.';

-- ---------------------------------------------------------------------------
-- Reporting: the phone says which rows are suspended pending approval
-- ---------------------------------------------------------------------------
create or replace function public.rpc_report_apps_v1(p_apps jsonb)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid;
  v_family uuid;
  v_count int;
  v_present int;
  v_removed int;
  v_proof uuid;
  v_item jsonb;
begin
  v_device := public.current_device_id();
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if jsonb_typeof(p_apps) is distinct from 'array' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'apps must be an array';
  end if;

  v_count := jsonb_array_length(p_apps);
  -- 600 is generous for a phone with a large system image, and small enough that
  -- a wrong payload cannot fill the free tier.
  if v_count > 600 then
    raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE',
      detail = 'max 600 apps per report';
  end if;

  for v_item in select value from jsonb_array_elements(p_apps) loop
    if jsonb_typeof(v_item) is distinct from 'object'
       or coalesce(jsonb_typeof(v_item -> 'is_system'), 'null') not in ('boolean', 'null')
       or coalesce(jsonb_typeof(v_item -> 'quarantined'), 'null') not in ('boolean', 'null') then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'app boolean fields must be JSON booleans';
    end if;
  end loop;

  -- R7-02: an inventory is device-signed evidence, not a table anyone may edit. The batch
  -- becomes a `device_sync_proofs` row first, and every row written below carries that
  -- proof id.
  v_family := public.pd_require_active_device(v_device, true);
  v_proof := public.pd_record_device_batch_proof(v_family, v_device, p_apps);

  with incoming as (
    select distinct on (package)
      left(package, 200) as package_name,
      left(coalesce(nullif(label, ''), package), 120) as label,
      left(coalesce(version_name, ''), 60) as version_name,
      coalesce(is_system, false) as is_system,
      -- Absent means "not quarantined": an older client that has never heard of the
      -- column must not leave rows stuck in a waiting state it cannot clear.
      coalesce(quarantined, false) as quarantined
    from jsonb_to_recordset(p_apps) as x(
      package text, label text, version_name text, is_system boolean, quarantined boolean)
    where coalesce(package, '') <> ''
    order by package
  )
  insert into public.device_apps as a
    (device_id, package_name, label, version_name, is_system, quarantined_at,
     first_seen_at, last_seen_at, removed_at, sync_proof_id)
  select
    v_device, package_name, label, version_name, is_system,
    case when quarantined then now() else null end,
    now(), now(), null, v_proof
  from incoming
  on conflict (device_id, package_name) do update
    set label = excluded.label,
        version_name = excluded.version_name,
        is_system = excluded.is_system,
        -- The timestamp marks the suspension, not this report: a phone that keeps
        -- reporting the same waiting app must not keep resetting how long the parent
        -- has been ignoring it.
        quarantined_at = case
          when excluded.quarantined_at is null then null
          else coalesce(a.quarantined_at, excluded.quarantined_at)
        end,
        last_seen_at = now(),
        sync_proof_id = excluded.sync_proof_id,
        -- An app that came back keeps its first_seen_at: reinstalling is not a
        -- new app, and losing the original date would let a reinstall erase the
        -- fact that it was removed.
        removed_at = null;

  select count(*) into v_present
  from public.device_apps
  where device_id = v_device and removed_at is null;

  with gone as (
    update public.device_apps a
       set removed_at = now(),
           sync_proof_id = v_proof
     where a.device_id = v_device
       and a.removed_at is null
       and not exists (
         select 1 from jsonb_to_recordset(p_apps) as x(package text)
         where left(x.package, 200) = a.package_name)
    returning 1
  )
  select count(*) into v_removed from gone;

  return jsonb_build_object('installed', v_present, 'removed', v_removed,
                            'sync_proof_id', v_proof);
end;
$$;

revoke all on function public.rpc_report_apps_v1(jsonb) from public, anon;
grant execute on function public.rpc_report_apps_v1(jsonb) to authenticated;

-- ---------------------------------------------------------------------------
-- Reading: the portal needs to say which apps are waiting
-- ---------------------------------------------------------------------------
create or replace function public.rpc_device_apps_v1(p_device uuid)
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

  return coalesce((
    select jsonb_agg(
             jsonb_build_object(
               'package', a.package_name,
               'label', a.label,
               'is_system', a.is_system,
               -- The word rather than the timestamp: the page only ever asks "is this
               -- waiting?", and a date the client has to interpret is a second clock.
               'quarantined', a.quarantined_at is not null,
               'removed', a.removed_at is not null)
             order by a.is_system, lower(coalesce(a.label, a.package_name)))
    from public.device_apps a
    where a.device_id = p_device
  ), '[]'::jsonb);
end;
$$;

revoke all on function public.rpc_device_apps_v1(uuid) from public, anon;
grant execute on function public.rpc_device_apps_v1(uuid) to authenticated;

commit;
