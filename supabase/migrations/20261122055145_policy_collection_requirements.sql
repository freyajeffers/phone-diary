-- policy_collection_requirements — a policy can say what it needs collected
--
-- A limit is only enforceable if the data behind it exists: a daily budget
-- means nothing if usage is not being collected, and a notification rule means
-- nothing without the listener. So a policy may declare the categories it
-- requires, and the portal can then show where the device falls short instead
-- of displaying a limit nobody is measuring.
--
-- Declaring a requirement is not the same as granting consent. The policy says
-- what the family needs; `permission_consents` records what the device's user
-- actually agreed to and what the platform actually allows. A requirement the
-- user declines is a visible gap, not a silent override.

create or replace function public.policy_category_allowed(p_category text)
returns boolean
language sql
immutable
as $$
  select p_category in ('usage', 'screen', 'notifications', 'notification_text', 'location');
$$;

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

  -- Emergency calling must always be reachable (§13.7)
  if not exists (
    select 1 from jsonb_array_elements(coalesce(p_body #> '{rules,exceptions}', '[]'::jsonb)) e
    where e ->> 'kind' = 'emergency_calling'
  ) then
    v_issues := v_issues || jsonb_build_object(
      'path', 'rules.exceptions', 'code', 'EMERGENCY_REQUIRED', 'severity', 'error');
  end if;

  -- Collection requirements are optional, but an unknown category is an error:
  -- a silently ignored requirement would look satisfied while collecting
  -- nothing.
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

  return jsonb_build_object(
    'valid', not exists (
      select 1 from jsonb_array_elements(v_issues) i where i ->> 'severity' = 'error'),
    'issues', v_issues
  );
end;
$$;

revoke all on function public.rpc_validate_policy_v1(uuid, jsonb) from public, anon;
grant execute on function public.rpc_validate_policy_v1(uuid, jsonb) to authenticated;

-- ---------------------------------------------------------------------------
-- What a device is missing: required by policy, not collected or not consented
-- ---------------------------------------------------------------------------
create or replace function public.device_collection_gaps(p_device uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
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
    ), '[]'::jsonb)
  );
end;
$$;

revoke all on function public.device_collection_gaps(uuid) from public, anon;
grant execute on function public.device_collection_gaps(uuid) to authenticated;
