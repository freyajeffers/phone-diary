-- Weekday-weekend routines, overall daily cap, and shared app category budgets.
--
-- Extends the additive signed policy contract under `rules`:
--   * `rules.daily_cap_seconds` (integer 0..86400 or null)
--   * `rules.categories` (array of `{ category, daily_budget_seconds }`)
--   * `rules.schedules` (`bedtime` weekly schedule + `focus` named routines)
--
-- Existing `device_owner.bedtime` and `device_owner.focus_lock_task.schedule` remain valid
-- and continue to enforce the same 14-hour bedtime and 10-hour focus safety ceilings.

create or replace function public.policy_app_category_allowed(p_category text)
returns boolean
language sql
immutable
set search_path = pg_catalog, public, extensions
as $$
  select p_category = any (array[
    'games',
    'social',
    'video',
    'audio',
    'image',
    'news',
    'maps',
    'productivity',
    'other'
  ]::text[]);
$$;

-- Validates an array of `{ start, end }` clock windows for one day key:
--   * must be a JSON array with at most 4 entries
--   * each entry must have valid `HH:MM` start and end with `start <> end`
--   * each window's duration must not exceed `p_max_hours` (14h bedtime, 10h focus)
--   * windows within the same day must not overlap
create or replace function public.policy_window_list_issues(
  p_windows jsonb,
  p_path text,
  p_max_hours integer
)
returns jsonb
language plpgsql
immutable
set search_path = pg_catalog, public, extensions
as $function$
declare
  v_issues jsonb := '[]'::jsonb;
  v_clock constant text := '^([01][0-9]|2[0-3]):[0-5][0-9]$';
  v_len integer;
  v_idx integer;
  v_win jsonb;
  v_start text;
  v_end text;
  v_s1 integer;
  v_e1 integer;
  v_s2 integer;
  v_e2 integer;
  v_j integer;
  v_other jsonb;
  v_overlaps boolean := false;
begin
  if p_windows is null or p_windows = 'null'::jsonb then
    return v_issues;
  end if;

  if jsonb_typeof(p_windows) <> 'array' then
    return jsonb_build_array(jsonb_build_object(
      'path', p_path, 'code', 'NOT_ARRAY', 'severity', 'error'));
  end if;

  v_len := jsonb_array_length(p_windows);
  if v_len > 4 then
    v_issues := v_issues || jsonb_build_object(
      'path', p_path, 'code', 'TOO_MANY_WINDOWS', 'severity', 'error', 'max_items', 4);
  end if;

  for v_idx in 0 .. greatest(v_len - 1, -1) loop
    v_win := p_windows -> v_idx;
    if jsonb_typeof(v_win) <> 'object'
       or jsonb_typeof(v_win -> 'start') <> 'string'
       or jsonb_typeof(v_win -> 'end') <> 'string'
       or (v_win ->> 'start') !~ v_clock
       or (v_win ->> 'end') !~ v_clock
       or (v_win ->> 'start') = (v_win ->> 'end') then
      v_issues := v_issues || jsonb_build_object(
        'path', p_path || '[' || v_idx || ']', 'code', 'INVALID_WINDOW', 'severity', 'error');
    elsif public.policy_window_minutes(v_win ->> 'start', v_win ->> 'end') > p_max_hours * 60 then
      v_issues := v_issues || jsonb_build_object(
        'path', p_path || '[' || v_idx || ']', 'code', 'WINDOW_TOO_LONG',
        'severity', 'error', 'max_hours', p_max_hours);
    end if;
  end loop;

  -- Pairwise overlap check on valid windows within the same day.
  if v_len > 1 and jsonb_array_length(v_issues) = 0 then
    for v_idx in 0 .. v_len - 2 loop
      v_win := p_windows -> v_idx;
      v_start := v_win ->> 'start';
      v_end := v_win ->> 'end';
      v_s1 := (extract(epoch from v_start::time) / 60)::integer;
      v_e1 := (extract(epoch from v_end::time) / 60)::integer;
      for v_j in (v_idx + 1) .. (v_len - 1) loop
        v_other := p_windows -> v_j;
        v_s2 := (extract(epoch from (v_other ->> 'start')::time) / 60)::integer;
        v_e2 := (extract(epoch from (v_other ->> 'end')::time) / 60)::integer;
        -- Compare intervals on [0, 1440), splitting any overnight window into [start, 1440) U [0, end).
        if (
          (v_s1 < v_e1 and v_s2 < v_e2 and v_s1 < v_e2 and v_s2 < v_e1)
          or (v_s1 > v_e1 and v_s2 < v_e2 and (v_s2 < v_e1 or v_e2 > v_s1))
          or (v_s1 < v_e1 and v_s2 > v_e2 and (v_s1 < v_e2 or v_e1 > v_s2))
          or (v_s1 > v_e1 and v_s2 > v_e2)
        ) then
          v_overlaps := true;
          exit;
        end if;
      end loop;
      if v_overlaps then
        exit;
      end if;
    end loop;

    if v_overlaps then
      v_issues := v_issues || jsonb_build_object(
        'path', p_path, 'code', 'OVERLAPPING_WINDOWS', 'severity', 'error');
    end if;
  end if;

  return v_issues;
end;
$function$;

-- Validates `rules.daily_cap_seconds`, `rules.categories`, and `rules.schedules`.
create or replace function public.policy_routines_and_caps_issues(p_body jsonb)
returns jsonb
language plpgsql
immutable
set search_path = pg_catalog, public, extensions
as $function$
declare
  v_issues jsonb := '[]'::jsonb;
  v_rules jsonb := p_body -> 'rules';
  v_cap jsonb;
  v_cap_num numeric;
  v_categories jsonb;
  v_cat_item jsonb;
  v_cat_idx integer;
  v_seen_cats text[] := array[]::text[];
  v_cat_name text;
  v_cat_budget numeric;
  v_schedules jsonb;
  v_bedtime jsonb;
  v_focus jsonb;
  v_routine jsonb;
  v_r_idx integer;
  v_day_key text;
  v_day_keys constant text[] := array['weekdays', 'weekends', 'mon', 'tue', 'wed', 'thu', 'fri', 'sat', 'sun'];
  v_pkg_pattern constant text := '^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$';
begin
  if v_rules is null or jsonb_typeof(v_rules) <> 'object' then
    return v_issues;
  end if;

  -- 1. Overall daily screen time cap: integer 0..86400 or null.
  v_cap := v_rules -> 'daily_cap_seconds';
  if v_cap is not null and v_cap <> 'null'::jsonb then
    if jsonb_typeof(v_cap) <> 'number' then
      v_issues := v_issues || jsonb_build_object(
        'path', 'rules.daily_cap_seconds', 'code', 'DAILY_CAP_RANGE', 'severity', 'error');
    else
      v_cap_num := (v_cap #>> '{}')::numeric;
      if v_cap_num <> trunc(v_cap_num) or v_cap_num < 0 or v_cap_num > 86400 then
        v_issues := v_issues || jsonb_build_object(
          'path', 'rules.daily_cap_seconds', 'code', 'DAILY_CAP_RANGE', 'severity', 'error');
      end if;
    end if;
  end if;

  -- 2. Shared app category budgets.
  v_categories := v_rules -> 'categories';
  if v_categories is not null and v_categories <> 'null'::jsonb then
    if jsonb_typeof(v_categories) <> 'array' then
      v_issues := v_issues || jsonb_build_object(
        'path', 'rules.categories', 'code', 'NOT_ARRAY', 'severity', 'error');
    else
      for v_cat_idx in 0 .. greatest(jsonb_array_length(v_categories) - 1, -1) loop
        v_cat_item := v_categories -> v_cat_idx;
        if jsonb_typeof(v_cat_item) <> 'object' then
          v_issues := v_issues || jsonb_build_object(
            'path', 'rules.categories[' || v_cat_idx || ']', 'code', 'NOT_OBJECT', 'severity', 'error');
          continue;
        end if;
        v_cat_name := v_cat_item ->> 'category';
        if v_cat_name is null or not public.policy_app_category_allowed(v_cat_name) then
          v_issues := v_issues || jsonb_build_object(
            'path', 'rules.categories[' || v_cat_idx || '].category',
            'code', 'UNKNOWN_APP_CATEGORY', 'severity', 'error');
        elsif v_cat_name = any (v_seen_cats) then
          v_issues := v_issues || jsonb_build_object(
            'path', 'rules.categories[' || v_cat_idx || '].category',
            'code', 'DUPLICATE_CATEGORY', 'severity', 'error');
        else
          v_seen_cats := array_append(v_seen_cats, v_cat_name);
        end if;

        if v_cat_item -> 'daily_budget_seconds' is null
           or jsonb_typeof(v_cat_item -> 'daily_budget_seconds') <> 'number' then
          v_issues := v_issues || jsonb_build_object(
            'path', 'rules.categories[' || v_cat_idx || '].daily_budget_seconds',
            'code', 'BUDGET_RANGE', 'severity', 'error');
        else
          v_cat_budget := (v_cat_item ->> 'daily_budget_seconds')::numeric;
          if v_cat_budget <> trunc(v_cat_budget) or v_cat_budget < 0 or v_cat_budget > 86400 then
            v_issues := v_issues || jsonb_build_object(
              'path', 'rules.categories[' || v_cat_idx || '].daily_budget_seconds',
              'code', 'BUDGET_RANGE', 'severity', 'error');
          end if;
        end if;
      end loop;
    end if;
  end if;

  -- 3. Weekday-weekend and per-day routines under `rules.schedules`.
  v_schedules := v_rules -> 'schedules';
  if v_schedules is not null and v_schedules <> 'null'::jsonb then
    if jsonb_typeof(v_schedules) <> 'object' then
      v_issues := v_issues || jsonb_build_object(
        'path', 'rules.schedules', 'code', 'NOT_OBJECT', 'severity', 'error');
      return v_issues;
    end if;

    -- 3a. Bedtime weekly schedule (14h max per window).
    v_bedtime := v_schedules -> 'bedtime';
    if v_bedtime is not null and v_bedtime <> 'null'::jsonb then
      if jsonb_typeof(v_bedtime) <> 'object' then
        v_issues := v_issues || jsonb_build_object(
          'path', 'rules.schedules.bedtime', 'code', 'NOT_OBJECT', 'severity', 'error');
      else
        for v_day_key in select jsonb_object_keys(v_bedtime) loop
          if not (v_day_key = any (v_day_keys)) then
            v_issues := v_issues || jsonb_build_object(
              'path', 'rules.schedules.bedtime.' || v_day_key,
              'code', 'UNKNOWN_DAY_KEY', 'severity', 'error');
          else
            v_issues := v_issues || public.policy_window_list_issues(
              v_bedtime -> v_day_key,
              'rules.schedules.bedtime.' || v_day_key,
              14
            );
          end if;
        end loop;
      end if;
    end if;

    -- 3b. Named Focus routines (10h max per window).
    v_focus := v_schedules -> 'focus';
    if v_focus is not null and v_focus <> 'null'::jsonb then
      if jsonb_typeof(v_focus) <> 'array' then
        v_issues := v_issues || jsonb_build_object(
          'path', 'rules.schedules.focus', 'code', 'NOT_ARRAY', 'severity', 'error');
      else
        if jsonb_array_length(v_focus) > 8 then
          v_issues := v_issues || jsonb_build_object(
            'path', 'rules.schedules.focus', 'code', 'TOO_MANY_ROUTINES',
            'severity', 'error', 'max_items', 8);
        end if;

        for v_r_idx in 0 .. greatest(jsonb_array_length(v_focus) - 1, -1) loop
          v_routine := v_focus -> v_r_idx;
          if jsonb_typeof(v_routine) <> 'object' then
            v_issues := v_issues || jsonb_build_object(
              'path', 'rules.schedules.focus[' || v_r_idx || ']',
              'code', 'NOT_OBJECT', 'severity', 'error');
            continue;
          end if;

          if v_routine -> 'name' is null
             or jsonb_typeof(v_routine -> 'name') <> 'string'
             or length(btrim(v_routine ->> 'name')) = 0
             or length(v_routine ->> 'name') > 48 then
            v_issues := v_issues || jsonb_build_object(
              'path', 'rules.schedules.focus[' || v_r_idx || '].name',
              'code', 'INVALID_ROUTINE_NAME', 'severity', 'error');
          end if;

          if v_routine -> 'enabled' is not null
             and jsonb_typeof(v_routine -> 'enabled') <> 'boolean' then
            v_issues := v_issues || jsonb_build_object(
              'path', 'rules.schedules.focus[' || v_r_idx || '].enabled',
              'code', 'NOT_BOOLEAN', 'severity', 'error');
          end if;

          if v_routine -> 'allow_packages' is not null then
            if jsonb_typeof(v_routine -> 'allow_packages') <> 'array' then
              v_issues := v_issues || jsonb_build_object(
                'path', 'rules.schedules.focus[' || v_r_idx || '].allow_packages',
                'code', 'NOT_ARRAY', 'severity', 'error');
            elsif exists (
              select 1 from jsonb_array_elements_text(v_routine -> 'allow_packages') p
              where p !~ v_pkg_pattern
            ) then
              v_issues := v_issues || jsonb_build_object(
                'path', 'rules.schedules.focus[' || v_r_idx || '].allow_packages',
                'code', 'INVALID_PACKAGE', 'severity', 'error');
            end if;
          end if;

          for v_day_key in select jsonb_object_keys(v_routine) loop
            if v_day_key in ('name', 'enabled', 'allow_packages') then
              continue;
            elsif not (v_day_key = any (v_day_keys)) then
              v_issues := v_issues || jsonb_build_object(
                'path', 'rules.schedules.focus[' || v_r_idx || '].' || v_day_key,
                'code', 'UNKNOWN_DAY_KEY', 'severity', 'error');
            else
              v_issues := v_issues || public.policy_window_list_issues(
                v_routine -> v_day_key,
                'rules.schedules.focus[' || v_r_idx || '].' || v_day_key,
                10
              );
            end if;
          end loop;
        end loop;
      end if;
    end if;
  end if;

  return v_issues;
end;
$function$;

-- Extend `policy_schedule_span_issues` so callers testing it directly see duration-ceiling
-- violations for both legacy `device_owner` windows and new `rules.schedules` windows.
create or replace function public.policy_schedule_span_issues(p_body jsonb)
returns jsonb
language plpgsql
immutable
set search_path = pg_catalog, public, extensions
as $function$
declare
  v_issues jsonb := '[]'::jsonb;
  v_clock constant text := '^([01][0-9]|2[0-3]):[0-5][0-9]$';
  v_bedtime jsonb := p_body #> '{device_owner,bedtime}';
  v_focus jsonb := p_body #> '{device_owner,focus_lock_task,schedule}';
  v_sched_bedtime jsonb := p_body #> '{rules,schedules,bedtime}';
  v_sched_focus jsonb := p_body #> '{rules,schedules,focus}';
  v_day_key text;
  v_win jsonb;
  v_idx integer;
  v_r_idx integer;
  v_routine jsonb;
  v_day_keys constant text[] := array['weekdays', 'weekends', 'mon', 'tue', 'wed', 'thu', 'fri', 'sat', 'sun'];
begin
  if v_bedtime is not null
     and jsonb_typeof(v_bedtime) = 'object'
     and jsonb_typeof(v_bedtime -> 'start') = 'string'
     and jsonb_typeof(v_bedtime -> 'end') = 'string'
     and v_bedtime ->> 'start' ~ v_clock
     and v_bedtime ->> 'end' ~ v_clock
     and v_bedtime ->> 'start' <> v_bedtime ->> 'end'
     and public.policy_window_minutes(v_bedtime ->> 'start', v_bedtime ->> 'end') > 14 * 60 then
    v_issues := v_issues || jsonb_build_object(
      'path', 'device_owner.bedtime', 'code', 'WINDOW_TOO_LONG',
      'severity', 'error', 'max_hours', 14);
  end if;

  if v_focus is not null
     and jsonb_typeof(v_focus) = 'object'
     and jsonb_typeof(v_focus -> 'start') = 'string'
     and jsonb_typeof(v_focus -> 'end') = 'string'
     and v_focus ->> 'start' ~ v_clock
     and v_focus ->> 'end' ~ v_clock
     and v_focus ->> 'start' <> v_focus ->> 'end'
     and public.policy_window_minutes(v_focus ->> 'start', v_focus ->> 'end') > 10 * 60 then
    v_issues := v_issues || jsonb_build_object(
      'path', 'device_owner.focus_lock_task.schedule', 'code', 'WINDOW_TOO_LONG',
      'severity', 'error', 'max_hours', 10);
  end if;

  if v_sched_bedtime is not null and jsonb_typeof(v_sched_bedtime) = 'object' then
    foreach v_day_key in array v_day_keys loop
      if jsonb_typeof(v_sched_bedtime -> v_day_key) = 'array' then
        for v_idx in 0 .. greatest(jsonb_array_length(v_sched_bedtime -> v_day_key) - 1, -1) loop
          v_win := (v_sched_bedtime -> v_day_key) -> v_idx;
          if jsonb_typeof(v_win) = 'object'
             and jsonb_typeof(v_win -> 'start') = 'string'
             and jsonb_typeof(v_win -> 'end') = 'string'
             and v_win ->> 'start' ~ v_clock
             and v_win ->> 'end' ~ v_clock
             and v_win ->> 'start' <> v_win ->> 'end'
             and public.policy_window_minutes(v_win ->> 'start', v_win ->> 'end') > 14 * 60 then
            v_issues := v_issues || jsonb_build_object(
              'path', 'rules.schedules.bedtime.' || v_day_key || '[' || v_idx || ']',
              'code', 'WINDOW_TOO_LONG', 'severity', 'error', 'max_hours', 14);
          end if;
        end loop;
      end if;
    end loop;
  end if;

  if v_sched_focus is not null and jsonb_typeof(v_sched_focus) = 'array' then
    for v_r_idx in 0 .. greatest(jsonb_array_length(v_sched_focus) - 1, -1) loop
      v_routine := v_sched_focus -> v_r_idx;
      if jsonb_typeof(v_routine) <> 'object' then
        continue;
      end if;
      foreach v_day_key in array v_day_keys loop
        if jsonb_typeof(v_routine -> v_day_key) = 'array' then
          for v_idx in 0 .. greatest(jsonb_array_length(v_routine -> v_day_key) - 1, -1) loop
            v_win := (v_routine -> v_day_key) -> v_idx;
            if jsonb_typeof(v_win) = 'object'
               and jsonb_typeof(v_win -> 'start') = 'string'
               and jsonb_typeof(v_win -> 'end') = 'string'
               and v_win ->> 'start' ~ v_clock
               and v_win ->> 'end' ~ v_clock
               and v_win ->> 'start' <> v_win ->> 'end'
               and public.policy_window_minutes(v_win ->> 'start', v_win ->> 'end') > 10 * 60 then
              v_issues := v_issues || jsonb_build_object(
                'path', 'rules.schedules.focus[' || v_r_idx || '].' || v_day_key || '[' || v_idx || ']',
                'code', 'WINDOW_TOO_LONG', 'severity', 'error', 'max_hours', 10);
            end if;
          end loop;
        end if;
      end loop;
    end loop;
  end if;

  return v_issues;
end;
$function$;

-- Rebuild `rpc_validate_policy_v1` from its latest definition (20261209231500) so no prior
-- checks are lost, adding `policy_routines_and_caps_issues(p_body)`.
create or replace function public.rpc_validate_policy_v1(p_device uuid, p_body jsonb)
returns jsonb
language plpgsql
stable
security definer
set search_path = pg_catalog, public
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
  v_issues := v_issues || public.policy_device_owner_schedule_issues(v_normalized);
  v_issues := v_issues || public.policy_routines_and_caps_issues(p_body);
  -- Legacy `device_owner` bedtime/focus duration ceilings (kept separate from `rules.schedules`
  -- so each violation is reported once).
  v_issues := v_issues || public.policy_schedule_span_issues(
    jsonb_build_object('device_owner', p_body -> 'device_owner')
  );

  return jsonb_build_object(
    'valid', not exists (
      select 1 from jsonb_array_elements(v_issues) i where i ->> 'severity' = 'error'),
    'issues', v_issues
  );
end;
$$;

revoke all on function public.rpc_validate_policy_v1(uuid, jsonb) from public, anon;
grant execute on function public.rpc_validate_policy_v1(uuid, jsonb) to authenticated;
