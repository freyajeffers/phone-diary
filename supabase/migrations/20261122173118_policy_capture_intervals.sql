-- policy_capture_intervals — the policy owns how often things are captured
--
-- Every interval in the client was a constant chosen by whoever wrote that file:
-- app opens every ten minutes, usage reseeded every ten minutes, sync every
-- fifteen. None of those are facts about the product; they are guesses about load,
-- and a parent had no way to trade detail for volume, or the other way round.
--
-- They live in `rules.capture` now, with clamps. A default is still a guess — the
-- difference is that it is a stated, changeable one.

-- ---------------------------------------------------------------------------
-- Reading them
-- ---------------------------------------------------------------------------
create or replace function public.policy_capture_interval(
  p_body jsonb, p_key text, p_default int, p_min int, p_max int)
returns int
language sql
immutable
as $$
  select greatest(
    p_min,
    least(
      coalesce((p_body #>> array['rules', 'capture', p_key])::int, p_default),
      p_max));
$$;

comment on function public.policy_capture_interval(jsonb, text, int, int, int) is
  'Clamped capture interval from a policy body. Unknown keys yield the default.';

-- ---------------------------------------------------------------------------
-- The whole capture block, as the device reads it
-- ---------------------------------------------------------------------------
create or replace function public.policy_capture_v1(p_body jsonb)
returns jsonb
language sql
immutable
as $$
  select jsonb_build_object(
    -- Screen text: how often a screen may be read. Ten seconds means "most
    -- screens a child pauses on", without recording every frame of a scroll.
    'screen_text_seconds', public.policy_capture_interval(p_body, 'screen_text_seconds', 10, 5, 600),
    -- App opens: frequent by default so "what did they do at 4pm" is answerable.
    'app_open_seconds', public.policy_capture_interval(p_body, 'app_open_seconds', 10, 1, 3600),
    -- Usage reseed: how often the guard re-reads the platform's own counters.
    'usage_reseed_seconds', public.policy_capture_interval(p_body, 'usage_reseed_seconds', 600, 60, 3600),
    -- Sync floors at 15 because WorkManager will not run a periodic job sooner.
    'sync_minutes', public.policy_capture_interval(p_body, 'sync_minutes', 15, 15, 240)
  );
$$;

revoke all on function public.policy_capture_v1(jsonb) from public, anon;
grant execute on function public.policy_capture_v1(jsonb) to authenticated;

-- ---------------------------------------------------------------------------
-- Screen text becomes a category the policy may require
-- ---------------------------------------------------------------------------
create or replace function public.policy_category_allowed(p_category text)
returns boolean
language sql
immutable
as $$
  select p_category in (
    'usage', 'screen', 'notifications', 'notification_text',
    'location', 'location_precise', 'screen_text'
  );
$$;

create or replace function public.event_type_allowed(p_type text)
returns boolean
language sql
immutable
as $$
  select p_type in (
    'APP_INSTALLED', 'APP_UNINSTALLED', 'APP_UPDATED',
    'APP_FOREGROUND_STARTED', 'APP_FOREGROUND_ENDED',
    'NOTIFICATION_POSTED', 'SCREEN_TEXT', 'SCREEN_ON', 'SCREEN_OFF',
    'UNLOCK', 'LOCK', 'LOCATION_SAMPLE', 'BOOT',
    'DEVICE_HEARTBEAT', 'HEARTBEAT_COMPLETED'
  );
$$;

-- ---------------------------------------------------------------------------
-- Consent, enforced at the table rather than inside one RPC
--
-- The ingest function already stripped notification text without consent. A
-- trigger does the same for every sensitive category and every write path —
-- including seeds and any future ingestor — so "the server enforces consent" is
-- true by construction rather than by remembering to copy a branch.
-- ---------------------------------------------------------------------------
create or replace function public.device_events_enforce_consent()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_granted boolean;
begin
  if new.consent_category is null
     or new.consent_category not in ('notification_text', 'screen_text') then
    return new;
  end if;

  -- The newest consent row wins; absence means not granted.
  select c.enabled into v_granted
  from public.permission_consents c
  where c.device_id = new.device_id
    and c.category = new.consent_category
  order by c.created_at desc
  limit 1;

  if coalesce(v_granted, false) then
    return new;
  end if;

  -- Without consent the metadata still arrives — that a screen was read, when,
  -- and in which app — but none of the text.
  new.payload := new.payload - 'text' - 'big_text';
  return new;
end;
$$;

drop trigger if exists device_events_consent on public.device_events;
create trigger device_events_consent
  before insert on public.device_events
  for each row execute function public.device_events_enforce_consent();

-- ---------------------------------------------------------------------------
-- Validation: an interval must be a number in range, not silently ignored
-- ---------------------------------------------------------------------------
create or replace function public.policy_capture_issues(p_body jsonb)
returns jsonb
language plpgsql
immutable
as $$
declare
  v_issues jsonb := '[]'::jsonb;
  v_key text;
  v_min int;
  v_max int;
  v_value jsonb;
  v_keys text[] := array['screen_text_seconds', 'app_open_seconds',
                         'usage_reseed_seconds', 'sync_minutes'];
begin
  foreach v_key in array v_keys loop
    v_value := p_body #> array['rules', 'capture', v_key];
    if v_value is null then
      continue;
    end if;

    v_min := case v_key when 'screen_text_seconds' then 5
                         when 'app_open_seconds' then 1
                         when 'usage_reseed_seconds' then 60
                         else 15 end;
    v_max := case v_key when 'screen_text_seconds' then 600
                         when 'app_open_seconds' then 3600
                         when 'usage_reseed_seconds' then 3600
                         else 240 end;

    if jsonb_typeof(v_value) <> 'number' then
      v_issues := v_issues || jsonb_build_object(
        'path', 'rules.capture.' || v_key, 'code', 'NOT_A_NUMBER', 'severity', 'error');
    elsif (v_value::text)::numeric < v_min or (v_value::text)::numeric > v_max then
      v_issues := v_issues || jsonb_build_object(
        'path', 'rules.capture.' || v_key, 'code', 'OUT_OF_RANGE',
        'severity', 'error', 'min', v_min, 'max', v_max);
    end if;
  end loop;

  return v_issues;
end;
$$;

-- Fold the capture issues into the one validator the portal and tests already use.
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

  return jsonb_build_object(
    'valid', not exists (
      select 1 from jsonb_array_elements(v_issues) i where i ->> 'severity' = 'error'),
    'issues', v_issues
  );
end;
$$;

revoke all on function public.rpc_validate_policy_v1(uuid, jsonb) from public, anon;
grant execute on function public.rpc_validate_policy_v1(uuid, jsonb) to authenticated;
