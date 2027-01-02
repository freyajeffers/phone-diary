-- On-device local VPN DNS domain & category filtering policy validation,
-- DOMAIN_BLOCKED event vocabulary, and website unblock requests.
--
-- Additive migration:
--   1. Adds `public.policy_web_filter_issues(jsonb)` and wires it into
--      `public.rpc_validate_policy_v1(uuid, jsonb)` (keeping every existing
--      validator check intact).
--   2. Adds `'DOMAIN_BLOCKED'` to `public.event_type_allowed(text)`.
--   3. Extends `public.time_requests` with `request_kind` and `target_domain`,
--      adds `'website_unblock'` to `commands_kind_check`, adds
--      `public.rpc_request_website_unblock_v1(text, text)`, and updates
--      `public.rpc_resolve_time_request_v1(uuid, boolean, integer)` to resolve
--      website unblock requests by queueing a `'website_unblock'` command.

begin;

-- ---------------------------------------------------------------------------
-- 1. Policy validation for `web_filter` (rules.web_filter / device_owner.web_filter)
-- ---------------------------------------------------------------------------
create or replace function public.policy_web_filter_block_issues(
  p_prefix text,
  p_filter jsonb
)
returns jsonb
language plpgsql
immutable
set search_path = pg_catalog, public
as $$
declare
  v_issues jsonb := '[]'::jsonb;
  v_key text;
  v_list jsonb;
  v_list_name text;
  v_domain_re constant text :=
    '^(?=.{1,253}$)(?![0-9]{1,3}(\.[0-9]{1,3}){3}$)(?!.*[\s/:])(?!.*\.\.)(?![.-])(?!.*[.-]$)([A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?\.)+[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?$';
begin
  if p_filter is null then
    return v_issues;
  end if;

  if jsonb_typeof(p_filter) <> 'object' then
    return jsonb_build_array(jsonb_build_object(
      'path', p_prefix, 'code', 'NOT_OBJECT', 'severity', 'error'));
  end if;

  for v_key in select jsonb_object_keys(p_filter) loop
    if v_key not in ('enabled', 'categories', 'allow_domains', 'block_domains') then
      v_issues := v_issues || jsonb_build_object(
        'path', p_prefix || '.' || v_key, 'code', 'UNKNOWN_FIELD', 'severity', 'error');
    end if;
  end loop;

  if p_filter -> 'enabled' is not null and jsonb_typeof(p_filter -> 'enabled') <> 'boolean' then
    v_issues := v_issues || jsonb_build_object(
      'path', p_prefix || '.enabled', 'code', 'NOT_BOOLEAN', 'severity', 'error');
  end if;

  if p_filter -> 'categories' is not null then
    if jsonb_typeof(p_filter -> 'categories') <> 'array' then
      v_issues := v_issues || jsonb_build_object(
        'path', p_prefix || '.categories', 'code', 'NOT_ARRAY', 'severity', 'error');
    elsif exists (
      select 1
      from jsonb_array_elements(p_filter -> 'categories') elem
      where jsonb_typeof(elem) <> 'string'
         or (elem #>> '{}') not in (
           'adult', 'gambling', 'malware', 'violence',
           'drugs', 'social_media', 'gaming', 'streaming'
         )
    ) then
      v_issues := v_issues || jsonb_build_object(
        'path', p_prefix || '.categories', 'code', 'UNKNOWN_WEB_FILTER_CATEGORY', 'severity', 'error');
    end if;
  end if;

  foreach v_list_name in array array['allow_domains', 'block_domains'] loop
    v_list := p_filter -> v_list_name;
    if v_list is not null then
      if jsonb_typeof(v_list) <> 'array' then
        v_issues := v_issues || jsonb_build_object(
          'path', p_prefix || '.' || v_list_name, 'code', 'NOT_ARRAY', 'severity', 'error');
      else
        if jsonb_array_length(v_list) > 200 then
          v_issues := v_issues || jsonb_build_object(
            'path', p_prefix || '.' || v_list_name, 'code', 'TOO_MANY_DOMAINS', 'severity', 'error');
        end if;
        if exists (
          select 1
          from jsonb_array_elements(v_list) elem
          where jsonb_typeof(elem) <> 'string'
             or (elem #>> '{}') !~ v_domain_re
        ) then
          v_issues := v_issues || jsonb_build_object(
            'path', p_prefix || '.' || v_list_name, 'code', 'INVALID_DOMAIN', 'severity', 'error');
        end if;
      end if;
    end if;
  end loop;

  return v_issues;
end;
$$;

revoke all on function public.policy_web_filter_block_issues(text, jsonb)
  from public, anon, authenticated;

create or replace function public.policy_web_filter_issues(p_body jsonb)
returns jsonb
language plpgsql
immutable
set search_path = pg_catalog, public
as $$
declare
  v_issues jsonb := '[]'::jsonb;
begin
  if p_body is null or jsonb_typeof(p_body) <> 'object' then
    return v_issues;
  end if;

  v_issues := v_issues || public.policy_web_filter_block_issues(
    'rules.web_filter', p_body #> '{rules,web_filter}');
  v_issues := v_issues || public.policy_web_filter_block_issues(
    'device_owner.web_filter', p_body #> '{device_owner,web_filter}');
  v_issues := v_issues || public.policy_web_filter_block_issues(
    'rules.device_owner.web_filter', p_body #> '{rules,device_owner,web_filter}');

  return v_issues;
end;
$$;

revoke all on function public.policy_web_filter_issues(jsonb)
  from public, anon, authenticated;

-- Rebuilt from 20261209231500_s0_2a2_merge_integration_reverts.sql with
-- `policy_web_filter_issues(p_body)` appended.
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
  v_issues := v_issues || public.policy_web_filter_issues(p_body);
  v_issues := v_issues || public.policy_device_owner_issues(v_normalized);
  v_issues := v_issues || public.policy_device_owner_package_issues(p_device, v_normalized);
  v_issues := v_issues || public.policy_device_owner_schedule_issues(v_normalized);
  v_issues := v_issues || public.policy_schedule_span_issues(p_body);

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
-- 2. Event vocabulary: accept DOMAIN_BLOCKED from the local DNS VPN filter
-- ---------------------------------------------------------------------------
create or replace function public.event_type_allowed(p_type text)
returns boolean
language sql
immutable
set search_path = pg_catalog, public
as $$
  select p_type in (
    'APP_INSTALLED', 'APP_UNINSTALLED', 'APP_UPDATED',
    'APP_FOREGROUND_STARTED', 'APP_FOREGROUND_ENDED',
    'NOTIFICATION_POSTED', 'SCREEN_TEXT', 'SCREEN_ON', 'SCREEN_OFF',
    'UNLOCK', 'LOCK', 'LOCATION_SAMPLE', 'BOOT',
    'DEVICE_HEARTBEAT', 'HEARTBEAT_COMPLETED', 'LIMIT_REACHED',
    'GUARD_ENABLED', 'GUARD_DISABLED',
    'SMS_METADATA', 'SMS_MESSAGE', 'SMS_TEXT', 'CALL_LOG',
    'VOICE_CHECK_IN', 'CAMERA_CHECK_IN', 'QUEUE_OVERFLOW', 'QUEUE_QUARANTINED',
    'EMERGENCY_STOP_COLLECTION', 'ADMIN_ACTIVATED',
    'ADMIN_DEACTIVATE_REQUESTED', 'ADMIN_DEACTIVATED',
    'COLLECTION_RESUMED', 'REMOTE_LOCK_EXECUTED', 'REMOTE_WIPE_SCHEDULED',
    'REMOTE_WIPE_EXECUTED', 'REMOTE_WIPE_CANCELLED',
    'FILE_INVENTORY', 'FILE_ACTIVITY',
    'COLLECTION_ACCESS_REVOKED', 'CELLULAR_USAGE', 'POLICY_AUTO_ROLLBACK',
    'USER_CHECK_IN_PHOTO', 'USER_VOICE_NOTE',
    'DOMAIN_BLOCKED'
  );
$$;

comment on function public.event_type_allowed(text) is
  'The closed event vocabulary accepted by device_events_known_type, including DOMAIN_BLOCKED from the local DNS web filter.';

-- ---------------------------------------------------------------------------
-- 3. Website unblock requests on `time_requests` and `'website_unblock'` command
-- ---------------------------------------------------------------------------
alter table public.time_requests
  add column if not exists request_kind text not null default 'app_time'
    check (request_kind in ('app_time', 'website_unblock')),
  add column if not exists target_domain text
    check (target_domain is null or length(target_domain) between 1 and 253);

alter table public.commands drop constraint if exists commands_kind_check;
alter table public.commands add constraint commands_kind_check check (
  kind in ('pause', 'resume', 'bonus_time', 'data_request', 'deletion', 'policy_refresh',
           'reset_device', 'check_update', 'unenroll_device_owner', 'CHECK_UPDATE',
           'UNENROLL_DEVICE_OWNER', 'day_override',
           'emergency_stop_collection', 'resume_collection', 'remote_lock', 'remote_wipe',
           'website_unblock')
);

create or replace function public.rpc_request_website_unblock_v1(
  p_domain text,
  p_note text default null
)
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_domain text;
  v_key text;
  v_id uuid;
  v_domain_re constant text :=
    '^(?=.{1,253}$)(?![0-9]{1,3}(\.[0-9]{1,3}){3}$)(?!.*[\s/:])(?!.*\.\.)(?![.-])(?!.*[.-]$)([A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?\.)+[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?$';
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  v_domain := lower(trim(both '.' from btrim(coalesce(p_domain, ''))));
  if v_domain = '' or v_domain !~ v_domain_re then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'a valid domain name is required';
  end if;

  select family_id into v_family from public.devices where id = v_device;
  if v_family is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  v_key := 'web:' || left(v_domain, 196);

  if exists (
    select 1 from public.time_requests
    where device_id = v_device
      and package_name = v_key
      and state = 'pending'
  ) then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'a request for this website is already waiting for an answer';
  end if;

  insert into public.time_requests (
    family_id, device_id, package_name, minutes_requested, note,
    request_kind, target_domain
  )
  values (
    v_family, v_device, v_key, 5,
    nullif(left(btrim(coalesce(p_note, '')), 200), ''),
    'website_unblock', v_domain
  )
  returning id into v_id;

  perform public.append_audit(
    v_family, 'device', v_device, 'REQUEST_WEBSITE_UNBLOCK', 'request', v_id,
    jsonb_build_object('domain', v_domain));

  return jsonb_build_object('request_id', v_id, 'state', 'pending', 'domain', v_domain);
end;
$$;

revoke all on function public.rpc_request_website_unblock_v1(text, text) from public, anon;
grant execute on function public.rpc_request_website_unblock_v1(text, text) to authenticated;

-- Rebuilt from 20261223180001_b1_sql_round9_export_time_push_embed.sql to also
-- resolve `request_kind = 'website_unblock'` by queueing a `'website_unblock'`
-- command without consuming bonus-time minute budgets.
create or replace function public.rpc_resolve_time_request_v1(
  p_request uuid,
  p_approve boolean,
  p_minutes integer default null)
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
  v_user uuid;
  v_request public.time_requests;
  v_state text;
  v_minutes integer;
  v_command uuid;
  v_expires timestamptz;
  v_granted_24h integer;
  v_granted_caregiver integer;
  v_last_denied timestamptz;
begin
  select * into v_request from public.time_requests where id = p_request for update;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  v_user := public.ensure_user();
  perform public.require_family_role(v_request.family_id, array['owner', 'parent']);

  select d.enrollment_state into v_state
  from public.devices d
  where d.id = v_request.device_id;
  if v_state <> 'active' then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'device is not active';
  end if;

  if v_request.state <> 'pending' then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'already ' || v_request.state;
  end if;

  if v_request.created_at < now() - interval '24 hours' then
    update public.time_requests
       set state = 'expired', resolved_at = now()
     where id = p_request;
    raise exception using errcode = 'PT410', message = 'EXPIRED',
      detail = 'this request is more than a day old';
  end if;

  if not p_approve then
    update public.time_requests
       set state = 'denied', resolved_at = now(), resolved_by = v_user
     where id = p_request;

    perform public.append_audit(
      v_request.family_id, 'user', v_user,
      case when v_request.request_kind = 'website_unblock'
           then 'DENY_WEBSITE_UNBLOCK_REQUEST'
           else 'DENY_TIME_REQUEST' end,
      'request', p_request,
      case when v_request.request_kind = 'website_unblock'
           then jsonb_build_object('domain', v_request.target_domain)
           else '{}'::jsonb end);

    return jsonb_build_object('state', 'denied');
  end if;

  if v_request.request_kind = 'website_unblock' then
    v_expires := now() + interval '24 hours';

    insert into public.commands (family_id, device_id, kind, payload, issued_by, expires_at)
    values (
      v_request.family_id,
      v_request.device_id,
      'website_unblock',
      jsonb_build_object(
        'domain', v_request.target_domain,
        'request_id', v_request.id),
      v_user,
      v_expires)
    returning id into v_command;

    update public.time_requests
       set state = 'approved', resolved_at = now(), resolved_by = v_user,
           granted_command_id = v_command
     where id = p_request;

    perform public.append_audit(
      v_request.family_id, 'user', v_user, 'APPROVE_WEBSITE_UNBLOCK_REQUEST', 'request', p_request,
      jsonb_build_object('domain', v_request.target_domain, 'command_id', v_command));

    return jsonb_build_object(
      'state', 'approved', 'command_id', v_command, 'domain', v_request.target_domain);
  end if;

  v_minutes := coalesce(p_minutes, v_request.minutes_requested);
  if v_minutes not between 5 and 120 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'granted minutes must be between 5 and 120';
  end if;

  select coalesce(sum((c.payload ->> 'minutes')::int), 0) into v_granted_24h
  from public.commands c
  where c.device_id = v_request.device_id
    and c.kind = 'bonus_time'
    and c.issued_at > now() - interval '24 hours';
  if v_granted_24h + v_minutes > 240 then
    raise exception using errcode = 'PT429', message = 'RATE_LIMITED',
      detail = 'this phone already has ' || v_granted_24h || ' bonus minutes in the last day (cap 240)';
  end if;

  select coalesce(sum((c.payload ->> 'minutes')::int), 0) into v_granted_caregiver
  from public.commands c
  where c.issued_by = v_user
    and c.kind = 'bonus_time'
    and c.issued_at > now() - interval '24 hours';
  if v_granted_caregiver + v_minutes > 60 then
    raise exception using errcode = 'PT429', message = 'RATE_LIMITED',
      detail = 'you have granted ' || v_granted_caregiver || ' minutes in the last day (cap 60)';
  end if;

  select max(resolved_at) into v_last_denied
  from public.time_requests
  where device_id = v_request.device_id and state = 'denied';
  if v_last_denied is not null and v_last_denied > now() - interval '15 minutes' then
    raise exception using errcode = 'PT429', message = 'RATE_LIMITED',
      detail = 'a request from this phone was just denied; wait 15 minutes';
  end if;

  v_expires := now() + interval '24 hours';

  insert into public.commands (family_id, device_id, kind, payload, issued_by, expires_at)
  values (
    v_request.family_id,
    v_request.device_id,
    'bonus_time',
    jsonb_build_object(
      'package', v_request.package_name,
      'minutes', v_minutes,
      'request_id', v_request.id),
    v_user,
    v_expires)
  returning id into v_command;

  update public.time_requests
     set state = 'approved', resolved_at = now(), resolved_by = v_user,
         granted_command_id = v_command
   where id = p_request;

  perform public.append_audit(
    v_request.family_id, 'user', v_user, 'APPROVE_TIME_REQUEST', 'request', p_request,
    jsonb_build_object('minutes', v_minutes, 'command_id', v_command));

  return jsonb_build_object('state', 'approved', 'command_id', v_command, 'minutes', v_minutes);
end;
$$;

revoke all on function public.rpc_resolve_time_request_v1(uuid, boolean, integer) from public, anon;
grant execute on function public.rpc_resolve_time_request_v1(uuid, boolean, integer) to authenticated;

commit;
