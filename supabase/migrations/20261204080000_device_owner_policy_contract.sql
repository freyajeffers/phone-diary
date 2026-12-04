-- Normalize the two accepted policy locations before Device Owner validation.
-- The Android parser and portal accept both device_owner and rules.device_owner;
-- server-side shape and installed-inventory checks must enforce the same contract.
begin;

create or replace function public.policy_device_owner_body(p_body jsonb)
returns jsonb
language plpgsql
immutable
as $$
declare
  v_nested jsonb := p_body #> '{rules,device_owner}';
begin
  if jsonb_typeof(p_body -> 'device_owner') = 'object' then
    return p_body;
  end if;
  if jsonb_typeof(v_nested) = 'object' then
    return p_body || jsonb_build_object('device_owner', v_nested);
  end if;
  return p_body;
end;
$$;

revoke all on function public.policy_device_owner_body(jsonb) from public, anon;
grant execute on function public.policy_device_owner_body(jsonb) to authenticated;

create or replace function public.policy_device_owner_package_issues(
  p_device uuid,
  p_body jsonb
)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_owner jsonb := public.policy_device_owner_body(p_body) -> 'device_owner';
  v_packages text[];
  v_inventory_count integer;
begin
  if v_owner is null or jsonb_typeof(v_owner) <> 'object' then
    return '[]'::jsonb;
  end if;

  select coalesce(array_agg(distinct package_name), '{}'::text[])
    into v_packages
  from (
    select jsonb_array_elements_text(
      case when jsonb_typeof(v_owner #> '{system_apps,hidden}') = 'array'
           then v_owner #> '{system_apps,hidden}' else '[]'::jsonb end
    ) as package_name
    union
    select jsonb_array_elements_text(
      case when jsonb_typeof(v_owner #> '{system_apps,hide}') = 'array'
           then v_owner #> '{system_apps,hide}' else '[]'::jsonb end
    ) as package_name
    union
    select jsonb_array_elements_text(
      case when jsonb_typeof(v_owner #> '{system_apps,allow}') = 'array'
           then v_owner #> '{system_apps,allow}' else '[]'::jsonb end
    ) as package_name
    union
    select jsonb_array_elements_text(
      case when jsonb_typeof(v_owner #> '{focus_lock_task,packages}') = 'array'
           then v_owner #> '{focus_lock_task,packages}' else '[]'::jsonb end
    ) as package_name
    union
    select jsonb_array_elements_text(
      case when jsonb_typeof(v_owner #> '{focus_lock_task,allow_packages}') = 'array'
           then v_owner #> '{focus_lock_task,allow_packages}' else '[]'::jsonb end
    ) as package_name
    union
    select v_owner #>> '{always_on_vpn,package}'
    where jsonb_typeof(v_owner #> '{always_on_vpn,package}') = 'string'
    union
    select jsonb_array_elements_text(
      case when jsonb_typeof(v_owner #> '{always_on_vpn,allowlist}') = 'array'
           then v_owner #> '{always_on_vpn,allowlist}' else '[]'::jsonb end
    ) as package_name
    union
    select jsonb_array_elements_text(
      case when jsonb_typeof(v_owner #> '{always_on_vpn,exempt}') = 'array'
           then v_owner #> '{always_on_vpn,exempt}' else '[]'::jsonb end
    ) as package_name
  ) configured
  where nullif(btrim(package_name), '') is not null;

  if cardinality(v_packages) = 0 then
    return '[]'::jsonb;
  end if;

  select count(*)
    into v_inventory_count
  from public.device_apps
  where device_id = p_device
    and removed_at is null;

  if v_inventory_count = 0 then
    return jsonb_build_array(jsonb_build_object(
      'path', 'device_owner.packages',
      'code', 'INVENTORY_UNAVAILABLE',
      'severity', 'error',
      'count', cardinality(v_packages),
      'detail', 'the phone must report its installed apps before managed packages can be selected'
    ));
  end if;

  return coalesce((
    select jsonb_agg(jsonb_build_object(
      'path', 'device_owner.packages',
      'code', 'PACKAGE_NOT_INSTALLED',
      'severity', 'error',
      'package', package_name
    ) order by package_name)
    from unnest(v_packages) as configured(package_name)
    where not exists (
      select 1
      from public.device_apps a
      where a.device_id = p_device
        and a.removed_at is null
        and a.package_name = configured.package_name
    )
  ), '[]'::jsonb);
end;
$$;

revoke all on function public.policy_device_owner_package_issues(uuid, jsonb)
  from public, anon, authenticated;

create or replace function public.rpc_validate_policy_v1(p_device uuid, p_body jsonb)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_issues jsonb := '[]'::jsonb;
  v_bad_budget int;
  v_bad_category int;
  v_required jsonb;
  v_pause_scope text;
  v_normalized jsonb;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  if jsonb_typeof(p_body -> 'rules') is distinct from 'object' then
    v_issues := v_issues || jsonb_build_object(
      'path', 'rules', 'code', 'MISSING', 'severity', 'error');
  end if;

  if jsonb_typeof(p_body #> '{rules,apps}') is distinct from 'array' then
    v_issues := v_issues || jsonb_build_object(
      'path', 'rules.apps', 'code', 'MISSING', 'severity', 'error');
  end if;

  select count(*) into v_bad_budget
  from jsonb_array_elements(coalesce(p_body #> '{rules,apps}', '[]'::jsonb)) a
  where coalesce((a ->> 'daily_budget_seconds')::int, -1) not between 0 and 86400;

  if v_bad_budget > 0 then
    v_issues := v_issues || jsonb_build_object(
      'path', 'rules.apps[].daily_budget_seconds', 'code', 'BUDGET_RANGE',
      'severity', 'error', 'count', v_bad_budget);
  end if;

  if not exists (
    select 1 from jsonb_array_elements(coalesce(p_body #> '{rules,exceptions}', '[]'::jsonb)) e
    where e ->> 'kind' = 'emergency_calling'
  ) then
    v_issues := v_issues || jsonb_build_object(
      'path', 'rules.exceptions', 'code', 'EMERGENCY_REQUIRED', 'severity', 'error');
  end if;

  v_required := p_body #> '{rules,collection,required}';
  if v_required is not null then
    if jsonb_typeof(v_required) is distinct from 'array' then
      v_issues := v_issues || jsonb_build_object(
        'path', 'rules.collection.required', 'code', 'NOT_ARRAY', 'severity', 'error');
    else
      select count(*) into v_bad_category
      from jsonb_array_elements_text(v_required) c
      where not public.policy_category_allowed(c);
      if v_bad_category > 0 then
        v_issues := v_issues || jsonb_build_object(
          'path', 'rules.collection.required', 'code', 'UNKNOWN_CATEGORY',
          'severity', 'error', 'count', v_bad_category);
      end if;
    end if;
  end if;

  v_pause_scope := p_body #>> '{rules,pause,scope}';
  if v_pause_scope is not null and not public.policy_pause_scope_allowed(v_pause_scope) then
    v_issues := v_issues || jsonb_build_object(
      'path', 'rules.pause.scope', 'code', 'UNKNOWN_PAUSE_SCOPE', 'severity', 'error');
  end if;

  v_normalized := public.policy_device_owner_body(p_body);
  v_issues := v_issues || public.policy_capture_issues(p_body);
  v_issues := v_issues || public.policy_device_owner_issues(v_normalized);
  v_issues := v_issues || public.policy_device_owner_package_issues(p_device, v_normalized);

  return jsonb_build_object(
    'valid', not exists (
      select 1 from jsonb_array_elements(v_issues) i where i ->> 'severity' = 'error'),
    'issues', v_issues
  );
end;
$$;

revoke all on function public.rpc_validate_policy_v1(uuid, jsonb) from public, anon;
grant execute on function public.rpc_validate_policy_v1(uuid, jsonb) to authenticated;

commit;
