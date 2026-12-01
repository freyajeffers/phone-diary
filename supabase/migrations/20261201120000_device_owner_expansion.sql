-- device_owner_expansion — validated controls for Device Owner Phases 1-4.
--
-- This migration is additive. Ordinary policies remain valid and unknown policy keys remain
-- inert on older devices; managed controls are accepted only when their complete shape is safe.

create or replace function public.policy_device_owner_issues(p_body jsonb)
returns jsonb
language plpgsql
immutable
as $$
declare
  v_owner jsonb := p_body -> 'device_owner';
  v_issues jsonb := '[]'::jsonb;
  v_value jsonb;
  v_item text;
  v_pattern constant text := '^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$';
begin
  if v_owner is null then
    return v_issues;
  end if;
  if jsonb_typeof(v_owner) <> 'object' then
    return jsonb_build_array(jsonb_build_object(
      'path', 'device_owner', 'code', 'NOT_OBJECT', 'severity', 'error'));
  end if;

  v_value := v_owner -> 'auto_update';
  if v_value is not null and jsonb_typeof(v_value) <> 'boolean' then
    v_issues := v_issues || jsonb_build_object(
      'path', 'device_owner.auto_update', 'code', 'NOT_BOOLEAN', 'severity', 'error');
  end if;

  v_value := v_owner -> 'hardening_profile';
  if v_value is not null and (jsonb_typeof(v_value) <> 'string'
      or v_value #>> '{}' not in ('dev', 'standard', 'strict')) then
    v_issues := v_issues || jsonb_build_object(
      'path', 'device_owner.hardening_profile', 'code', 'UNKNOWN_PROFILE', 'severity', 'error');
  end if;

  foreach v_item in array array['lock_debugging', 'lock_factory_reset'] loop
    v_value := v_owner -> v_item;
    if v_value is not null and jsonb_typeof(v_value) <> 'boolean' then
      v_issues := v_issues || jsonb_build_object(
        'path', 'device_owner.' || v_item, 'code', 'NOT_BOOLEAN', 'severity', 'error');
    end if;
  end loop;

  v_value := v_owner -> 'enforcement_mode';
  if v_value is not null and (jsonb_typeof(v_value) <> 'string'
      or v_value #>> '{}' not in ('overlay', 'suspend')) then
    v_issues := v_issues || jsonb_build_object(
      'path', 'device_owner.enforcement_mode', 'code', 'UNKNOWN_ENFORCEMENT_MODE', 'severity', 'error');
  end if;

  v_value := v_owner -> 'private_dns_host';
  if v_value is not null and v_value <> 'null'::jsonb then
    if jsonb_typeof(v_value) <> 'string'
       or length(v_value #>> '{}') not between 1 and 253
       or v_value #>> '{}' ~ '[[:space:]/:]'
       or v_value #>> '{}' ~ '^[0-9]+(\.[0-9]+){3}$'
       or v_value #>> '{}' !~ '^[A-Za-z0-9][A-Za-z0-9-]*(\.[A-Za-z0-9][A-Za-z0-9-]*)+$'
       or v_value #>> '{}' ~ '(^|\.)-'
       or v_value #>> '{}' ~ '-(\.|$)' then
      v_issues := v_issues || jsonb_build_object(
        'path', 'device_owner.private_dns_host', 'code', 'INVALID_HOSTNAME', 'severity', 'error');
    end if;
  end if;

  v_value := v_owner -> 'system_apps';
  if v_value is not null then
    if jsonb_typeof(v_value) <> 'object' then
      v_issues := v_issues || jsonb_build_object(
        'path', 'device_owner.system_apps', 'code', 'NOT_OBJECT', 'severity', 'error');
    else
      if v_value -> 'restore' is not null and jsonb_typeof(v_value -> 'restore') <> 'boolean' then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.system_apps.restore', 'code', 'NOT_BOOLEAN', 'severity', 'error');
      end if;
      if v_value -> 'hidden' is not null and jsonb_typeof(v_value -> 'hidden') <> 'array' then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.system_apps.hidden', 'code', 'NOT_ARRAY', 'severity', 'error');
      elsif v_value -> 'hidden' is not null then
        if exists (
          select 1 from jsonb_array_elements_text(v_value -> 'hidden') p
          where p !~ v_pattern
        ) then
          v_issues := v_issues || jsonb_build_object(
            'path', 'device_owner.system_apps.hidden', 'code', 'INVALID_PACKAGE', 'severity', 'error');
        end if;
      end if;
    end if;
  end if;

  v_value := v_owner -> 'focus_lock_task';
  if v_value is not null then
    if jsonb_typeof(v_value) = 'boolean' then
      null;
    elsif jsonb_typeof(v_value) = 'object' then
      if v_value -> 'enabled' is not null and jsonb_typeof(v_value -> 'enabled') <> 'boolean' then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.focus_lock_task.enabled', 'code', 'NOT_BOOLEAN', 'severity', 'error');
      end if;
      if v_value -> 'packages' is not null and jsonb_typeof(v_value -> 'packages') <> 'array' then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.focus_lock_task.packages', 'code', 'NOT_ARRAY', 'severity', 'error');
      elsif v_value -> 'packages' is not null and exists (
        select 1 from jsonb_array_elements_text(v_value -> 'packages') p where p !~ v_pattern
      ) then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.focus_lock_task.packages', 'code', 'INVALID_PACKAGE', 'severity', 'error');
      end if;
    else
      v_issues := v_issues || jsonb_build_object(
        'path', 'device_owner.focus_lock_task', 'code', 'NOT_BOOLEAN_OR_OBJECT', 'severity', 'error');
    end if;
  end if;

  v_value := v_owner -> 'always_on_vpn';
  if v_value is not null and v_value <> 'null'::jsonb then
    if jsonb_typeof(v_value) <> 'object' then
      v_issues := v_issues || jsonb_build_object(
        'path', 'device_owner.always_on_vpn', 'code', 'NOT_OBJECT', 'severity', 'error');
    else
      if v_value -> 'package' is null or jsonb_typeof(v_value -> 'package') <> 'string'
         or v_value ->> 'package' !~ v_pattern then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.always_on_vpn.package', 'code', 'INVALID_PACKAGE', 'severity', 'error');
      end if;
      if v_value -> 'lockdown' is not null and jsonb_typeof(v_value -> 'lockdown') <> 'boolean' then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.always_on_vpn.lockdown', 'code', 'NOT_BOOLEAN', 'severity', 'error');
      end if;
      if v_value -> 'allowlist' is not null and jsonb_typeof(v_value -> 'allowlist') <> 'array' then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.always_on_vpn.allowlist', 'code', 'NOT_ARRAY', 'severity', 'error');
      elsif v_value -> 'allowlist' is not null and exists (
        select 1 from jsonb_array_elements_text(v_value -> 'allowlist') p where p !~ v_pattern
      ) then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.always_on_vpn.allowlist', 'code', 'INVALID_PACKAGE', 'severity', 'error');
      end if;
    end if;
  end if;

  v_value := v_owner -> 'frp_account_ids';
  if v_value is not null then
    if jsonb_typeof(v_value) <> 'array' then
      v_issues := v_issues || jsonb_build_object(
        'path', 'device_owner.frp_account_ids', 'code', 'NOT_ARRAY', 'severity', 'error');
    elsif jsonb_array_length(v_value) > 10 or exists (
      select 1 from jsonb_array_elements_text(v_value) account_id
      where account_id !~ '^[^@[:space:]]+@[^@[:space:]]+\.[^@[:space:]]+$'
    ) then
      v_issues := v_issues || jsonb_build_object(
        'path', 'device_owner.frp_account_ids', 'code', 'INVALID_ACCOUNT_ID', 'severity', 'error');
    end if;
  end if;

  return v_issues;
end;
$$;

revoke all on function public.policy_device_owner_issues(jsonb) from public, anon;
grant execute on function public.policy_device_owner_issues(jsonb) to authenticated;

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

  v_issues := v_issues || public.policy_capture_issues(p_body);
  v_issues := v_issues || public.policy_device_owner_issues(p_body);

  return jsonb_build_object(
    'valid', not exists (
      select 1 from jsonb_array_elements(v_issues) i where i ->> 'severity' = 'error'),
    'issues', v_issues
  );
end;
$$;

revoke all on function public.rpc_validate_policy_v1(uuid, jsonb) from public, anon;
grant execute on function public.rpc_validate_policy_v1(uuid, jsonb) to authenticated;

-- The two lifecycle commands are still ordinary queued commands, but their payload must carry
-- the signed authorization consumed by the device. The device refuses missing or mismatched
-- authorization even if an older server accidentally queues one.
alter table public.commands drop constraint if exists commands_kind_check;
alter table public.commands add constraint commands_kind_check check (
  kind in ('pause', 'resume', 'bonus_time', 'data_request', 'deletion', 'policy_refresh',
           'reset_device', 'check_update', 'unenroll_device_owner', 'CHECK_UPDATE', 'UNENROLL_DEVICE_OWNER')
);

create or replace function public.rpc_issue_command_v1(
  p_device uuid,
  p_kind text,
  p_payload jsonb default '{}'::jsonb,
  p_ttl_seconds integer default 3600
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_user uuid;
  v_id uuid;
  v_expires timestamptz;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  v_user := public.ensure_user();
  perform public.require_family_role(v_family, array['owner', 'parent']);

  if p_kind not in ('pause', 'resume', 'bonus_time', 'data_request', 'deletion', 'policy_refresh',
                    'reset_device', 'check_update', 'unenroll_device_owner', 'CHECK_UPDATE', 'UNENROLL_DEVICE_OWNER') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED', detail = 'unknown command kind';
  end if;
  if p_kind in ('unenroll_device_owner', 'UNENROLL_DEVICE_OWNER')
     and (jsonb_typeof(coalesce(p_payload, '{}'::jsonb) -> 'authorization') <> 'object') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unenroll requires a signed authorization object';
  end if;
  if p_ttl_seconds not between 60 and 86400 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'ttl must be between 60 and 86400 seconds';
  end if;

  v_expires := now() + make_interval(secs => p_ttl_seconds);
  insert into public.commands (family_id, device_id, kind, payload, issued_by, expires_at)
  values (v_family, p_device, p_kind, coalesce(p_payload, '{}'::jsonb), v_user, v_expires)
  returning id into v_id;

  perform public.append_audit(
    v_family, 'user', v_user, 'ISSUE_COMMAND', 'device', p_device,
    jsonb_build_object('command_id', v_id, 'kind', p_kind, 'expires_at', v_expires));
  return jsonb_build_object('command_id', v_id, 'expires_at', v_expires, 'state', 'queued');
end;
$$;

revoke all on function public.rpc_issue_command_v1(uuid, text, jsonb, integer) from public, anon;
grant execute on function public.rpc_issue_command_v1(uuid, text, jsonb, integer) to authenticated;
