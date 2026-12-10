-- S0-1 Stage 2 — the allowlists the phone is judged by, the reads that must leave a mark,
-- and the roles that get no say in either.
--
-- Three prior P0s, one theme: every door either names who may open it or is closed.
--
-- §1 `R10-04` — the allowlists were refusing real traffic. Two of them are broken today,
--    not merely narrow:
--      * `event_type_allowed()` has no `ADMIN_DEACTIVATE_REQUESTED` / `ADMIN_DEACTIVATED`,
--        which `UserSpaceAdmin` has been recording since the non-Device-Owner tier shipped.
--        `device_events_known_type` is a `BEFORE INSERT` trigger, so the receipt a parent
--        needs — "she switched the admin permission off" — was refused by the server and
--        lost at the phone's retry limit.
--      * `policy_category_allowed()` has no `'comms'`, and `rpc_record_consent_v1` refuses
--        the `'comms'` consent row that `rpc_report_comms_metadata_v1` demands. Two gates,
--        both closed, so comms metadata could never be collected in any household: the
--        policy could not ask for it and the child could not consent to it.
--    The ten event types and the four comms categories land together because a policy that
--    can require `call_log` while the server drops the event is worse than one that cannot.
--
-- §2 `R10-ADV8-03` (was PARTIAL: the audited writers existed, the doors did not) — a
--    direct `SELECT` on the five Class D tables let any family member read the diary, the
--    archive, the context snapshots and the call metadata *around* the audit chain. The
--    portal logged those reads itself, which made the chain a record of what the portal
--    chose to confess. The grant goes, and the content readers become `SECURITY DEFINER`
--    functions that append the entry and return the rows in one transaction — a caller
--    cannot read and then fail to record, because there is no moment between the two in
--    which it could. That includes the four readers that already existed (§2b): closing the
--    tables while `rpc_search_events_v1` or `rpc_latest_location_v1` still handed out the
--    same rows would have made the revoke cosmetic.
--
-- §3 `R10-A6-06` — the push flush held a service-role key in Vault and posted it from
--    `pg_net`, so the database was one `vault.decrypted_secrets` read away from the key
--    that bypasses every policy in it. The flush moves to the host, the secret goes, the
--    two background workers become `NOBYPASSRLS` roles that can call exactly their own job
--    functions, and `backup_reader` stops being a blanket read of every schema.
--
-- Rebuilt rather than retyped: `rpc_record_consent_v1`, `rpc_validate_policy_v1`,
-- `rpc_search_events_v2` and `rpc_home_status_v1` are copied from their newest live
-- definitions in this chain (20261203173000, 20261204080000, 20261123200000,
-- 20261123130000). Hand-copying an older body once silently reverted a guard; every body
-- below is the latest one plus the change this file is for.
begin;

-- ---------------------------------------------------------------------------
-- §1 R10-04 — the categories a policy may require, and the consent that matches
-- ---------------------------------------------------------------------------
-- One list, two readers. `policy_category_allowed()` decides what a policy body may put in
-- `rules.collection.required`; `rpc_record_consent_v1` decides what a child may consent to.
-- They are deliberately the same predicate: a category the policy can require but nobody
-- can consent to is a collection gap that can never close, and the reverse is a consent
-- record for a collection nothing is allowed to ask for. `63c` asserts the two sets are
-- equal so the next category cannot be added to only one of them.
--
-- `comms` is the family's word for "call and message metadata"; the three underneath it
-- (`sms_metadata`, `sms_text`, `call_log`) are the narrower requirements a policy can also
-- name on its own. None of them is a channel for message bodies: `comms_metadata` has no
-- column that could hold one.
create or replace function public.policy_category_allowed(p_category text)
returns boolean
language sql
immutable
as $$
  select p_category in (
    'usage', 'screen', 'notifications', 'notification_text',
    'location', 'location_precise', 'screen_text',
    'sms_metadata', 'sms_text', 'call_log',
    'comms'
  );
$$;

-- The ten event types. Six arrive from features already shipped; the four guard receipts
-- (`queue_overflow`, `queue_quarantined`, `admin_deactivate_requested`,
-- `admin_deactivated` in the app's spelling) are the ones a phone writes when something
-- went wrong that a parent has to be able to see.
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
    'DEVICE_HEARTBEAT', 'HEARTBEAT_COMPLETED',
    'LIMIT_REACHED',
    -- The switch that makes limits work, and the one a child can turn off.
    'GUARD_ENABLED', 'GUARD_DISABLED',
    -- Comms metadata and its consent, as events rather than rows.
    'SMS_METADATA', 'SMS_TEXT', 'CALL_LOG',
    -- A parent asking, in the child's own voice, that the phone speak for them.
    'VOICE_CHECK_IN', 'CAMERA_CHECK_IN',
    -- Queue health: the high-signal lane overflowing, and an entry set aside rather than
    -- silently dropped (R6-01/R12-A1-05).
    'QUEUE_OVERFLOW', 'QUEUE_QUARANTINED',
    -- The collection stop a parent can pull, and the device-admin tier's receipts.
    'EMERGENCY_STOP_COLLECTION',
    'ADMIN_DEACTIVATE_REQUESTED', 'ADMIN_DEACTIVATED'
  );
$$;

comment on function public.event_type_allowed(text) is
  'The closed event vocabulary. device_events_known_type refuses anything absent here, so this is also the list of events the server will store.';

-- Consent follows the allowlist exactly (see the note above); the capability each category
-- depends on does not change. `comms` and the three comms categories have no Android
-- capability row: the runtime permission (call log, SMS) is attested by the device in
-- `rpc_report_comms_metadata_v1`, which is the only place the server can ask for it.
create or replace function public.rpc_record_consent_v1(
  p_category text,
  p_enabled boolean,
  p_disclosure_version integer default 1,
  p_source text default 'settings',
  p_native_state text default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $function$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_id uuid;
  v_category text := btrim(p_category);
  v_capability text;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if p_category is null or length(v_category) between 1 and 64 is not true then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'category required';
  end if;

  if not public.policy_category_allowed(v_category) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unsupported consent category';
  end if;

  if p_source not in ('onboarding', 'settings', 'server_policy') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'source must be onboarding, settings, or server_policy';
  end if;

  if p_enabled is distinct from true then
    raise exception using errcode = 'PT409', message = 'CONSENT_REVOCATION_NOT_ALLOWED',
      detail = 'consent is enable-only; report lost Android access as a capability gap';
  end if;

  v_capability := case v_category
    when 'usage' then 'usage_access'
    when 'screen' then 'accessibility'
    when 'screen_text' then 'accessibility'
    when 'notifications' then 'notification_access'
    when 'notification_text' then 'notification_access'
    when 'location' then 'location'
    when 'location_precise' then 'location_precise'
    else null
  end;

  if v_capability is not null and not exists (
    select 1
    from public.device_capabilities c
    where c.device_id = v_device
      and c.capability = v_capability
      and c.state = 'granted'
      and c.checked_at >= now() - interval '24 hours'
  ) then
    raise exception using errcode = 'PT409', message = 'PERMISSION_REQUIRED',
      detail = format('consent cannot be enabled before %s is granted', v_capability);
  end if;

  select family_id into v_family from public.devices where id = v_device;

  insert into public.permission_consents (
    family_id, device_id, category, disclosure_version, enabled, source, native_state,
    granted_at, created_at
  ) values (
    v_family, v_device, v_category, p_disclosure_version, true, p_source,
    p_native_state, clock_timestamp(), clock_timestamp()
  )
  returning id into v_id;

  perform public.append_audit(
    v_family, 'device', v_device,
    'CONSENT_GRANTED',
    'device', v_device,
    jsonb_build_object('category', v_category, 'disclosure_version', p_disclosure_version));

  return jsonb_build_object('consent_id', v_id, 'category', v_category, 'enabled', true);
end;
$function$;

grant execute on function public.rpc_record_consent_v1(text, boolean, integer, text, text)
  to authenticated;

-- ---------------------------------------------------------------------------
-- §1 (cont.) R10-04 — a bedtime is a bedtime, not a window with no end
-- ---------------------------------------------------------------------------
-- `policy_device_owner_issues()` already rejects a malformed window: both clocks must
-- parse and start ≠ end. What it never asked is how long the window is. A bedtime of
-- 00:00–23:00 is a well-formed 23-hour window, and so is a focus lock that never ends —
-- both were accepted, and both are the phone offline for a day rather than a bedtime.
--
-- Fourteen hours for sleep and ten for focus are the ceilings §5.2 of the threat model set.
-- A separate function rather than another branch in `policy_device_owner_issues()`: that
-- body is four hundred lines of shape checks over a normalised document, and extending it
-- in place is how the last regression happened. This one reads the raw body's two windows
-- and nothing else.
create or replace function public.policy_schedule_span_issues(p_body jsonb)
returns jsonb
language plpgsql
immutable
as $function$
declare
  v_issues jsonb := '[]'::jsonb;
  v_clock constant text := '^([01][0-9]|2[0-3]):[0-5][0-9]$';
  v_bedtime jsonb := p_body #> '{device_owner,bedtime}';
  v_focus jsonb := p_body #> '{device_owner,focus_lock_task,schedule}';
begin
  -- Malformed windows are `policy_device_owner_issues()`'s finding, not this one's:
  -- repeating it here would put two errors on one mistake and the portal would print both.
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

  return v_issues;
end;
$function$;

-- Minutes from `start` forward to `end`, wrapping midnight. 22:00 → 07:00 is nine hours,
-- not minus fifteen. A window that ends where it starts is zero, which the callers above
-- have already refused as malformed.
create or replace function public.policy_window_minutes(p_start text, p_end text)
returns integer
language sql
immutable
as $$
  select ((extract(epoch from (p_end::time - p_start::time)) / 60)::int % 1440 + 1440) % 1440;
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
  -- The clock spans are read from the body rather than the normalised document because
  -- normalisation fills defaults in; a window nobody wrote must not be invented here.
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
-- §2 R10-ADV8-03 — one writer for the mark, so no reader can skip it
-- ---------------------------------------------------------------------------
-- `rpc_log_sensitive_read_v1` already built its detail from a closed category list and two
-- bounded integers. It is split in two here: the entry writer (`pd_audit_sensitive_read`)
-- becomes an internal function the readers call inside their own transaction, and the RPC
-- keeps its exact signature and reply for the one caller that still logs separately (the
-- audit page itself, which is not reading content).
--
-- `location` joins the list because §2 makes `rpc_home_status_v1` audited: "where is she
-- right now" is the most sensitive read this product performs, and it was the only Class D
-- read that left no trace anywhere.
create or replace function public.pd_sensitive_read_categories()
returns text[]
language sql
immutable
set search_path = public, pg_temp
as $$
  select array['diary', 'export', 'audit', 'location']::text[];
$$;

revoke all on function public.pd_sensitive_read_categories() from public, anon, authenticated;

create or replace function public.pd_audit_sensitive_read(
  p_family uuid,
  p_device uuid,
  p_category text,
  p_rows integer,
  p_window_days integer default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_detail jsonb;
  v_entry text;
begin
  if p_category is null or not (p_category = any (public.pd_sensitive_read_categories())) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unknown sensitive-read category';
  end if;

  -- Bounded because this number is stored verbatim: an unbounded one is a place a caller
  -- could put a value that is not a row count at all.
  if p_rows is null or p_rows < 0 or p_rows > 1000000 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'row count must be between 0 and 1000000';
  end if;

  if p_window_days is not null and (p_window_days < 1 or p_window_days > 365) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'window must be between 1 and 365 days';
  end if;

  -- Owner and parent may read. `require_family_role` raises PT404 for a non-member, so this
  -- cannot be used to learn whether a family exists.
  perform public.require_family_role(p_family, array['owner', 'parent']);

  if p_device is not null
     and not exists (
       select 1 from public.devices d
       where d.id = p_device and d.family_id = p_family
     ) then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND',
      detail = 'device is not in this family';
  end if;

  v_detail := jsonb_build_object('category', p_category, 'rows', p_rows);
  if p_window_days is not null then
    v_detail := v_detail || jsonb_build_object('window_days', p_window_days);
  end if;

  v_entry := public.append_audit(
    p_family, 'user', auth.uid(), 'READ_SENSITIVE_DATA', 'device', p_device, v_detail);

  return jsonb_build_object('entry', v_entry, 'detail', v_detail);
end;
$$;

-- Not granted to any API role: the readers call it as the owner. A parent reaching it
-- directly could write an entry for a read that did not happen, which would make the chain
-- a claim rather than evidence.
revoke all on function public.pd_audit_sensitive_read(uuid, uuid, text, integer, integer)
  from public, anon, authenticated;

create or replace function public.rpc_log_sensitive_read_v1(
  p_family uuid,
  p_device uuid,
  p_category text,
  p_rows integer,
  p_window_days integer default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_result jsonb;
begin
  v_result := public.pd_audit_sensitive_read(p_family, p_device, p_category, p_rows, p_window_days);
  return jsonb_build_object('logged', true) || v_result;
end;
$$;

revoke all on function public.rpc_log_sensitive_read_v1(uuid, uuid, text, integer, integer)
  from public, anon;
grant execute on function public.rpc_log_sensitive_read_v1(uuid, uuid, text, integer, integer)
  to authenticated;

-- The diary, now a read that records itself. Same rows, same grouping, same 500-row
-- ceiling; the difference is that the entry is appended before the entries are returned and
-- inside the caller's transaction. `rpc_notification_digest_v1` follows it as an alias so a
-- background caller keeps its name and inherits the audit rather than keeping a way around
-- it.
create or replace function public.rpc_read_diary_v1(
  p_device uuid,
  p_limit integer default 100
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_entries jsonb;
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

  select coalesce(jsonb_agg(entry order by entry ->> 'latest_at' desc), '[]'::jsonb)
    into v_entries
  from (
    select jsonb_build_object(
             'notification_key', coalesce(e.payload ->> 'notification_key', e.event_id::text),
             'package', e.payload ->> 'package',
             'group_key', e.payload ->> 'group_key',
             'category', e.payload ->> 'category',
             'latest_at', max(e.observed_at),
             'updates', count(*),
             -- The newest payload wins; the earlier ones stay in the event stream for
             -- anyone who needs the history.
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
  ) grouped;

  perform public.pd_audit_sensitive_read(
    v_family, p_device, 'diary', jsonb_array_length(v_entries), null);

  return v_entries;
end;
$$;

revoke all on function public.rpc_read_diary_v1(uuid, integer) from public, anon;
grant execute on function public.rpc_read_diary_v1(uuid, integer) to authenticated;

create or replace function public.rpc_notification_digest_v1(
  p_device uuid,
  p_limit integer default 100
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $$
begin
  -- Definer so a background caller with no JWT keeps working, and delegating so there is
  -- still exactly one implementation of the diary read and one place the entry is written.
  return public.rpc_read_diary_v1(p_device, p_limit);
end;
$$;

revoke all on function public.rpc_notification_digest_v1(uuid, integer) from public, anon, authenticated;
grant execute on function public.rpc_notification_digest_v1(uuid, integer) to service_role;

comment on function public.rpc_notification_digest_v1(uuid, integer) is
  'Alias of rpc_read_diary_v1 for background callers. Kept audited: it delegates, so there is no unaudited diary read in the database.';

-- The export a parent downloads: every event, in one call, recorded before it is returned.
-- The old path paged the table 1,000 rows at a time from the portal and logged the read
-- afterwards, so a 50-page export could be taken with no entry at all if the last page
-- failed.
create or replace function public.rpc_read_export_v1(p_device uuid)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_rows jsonb;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  -- The same 50,000-row ceiling the paging loop used, and the same columns: an export is a
  -- file a parent already holds, and a reader that silently dropped the tail would produce a
  -- manifest for a shorter diary than the one on the phone.
  select coalesce(jsonb_agg(jsonb_build_object(
           'event_id', e.event_id,
           'event_type', e.event_type,
           'observed_at', e.observed_at,
           'recorded_at', e.recorded_at,
           'status', e.status,
           'consent_category', e.consent_category,
           'payload', e.payload) order by e.observed_at asc, e.id asc), '[]'::jsonb)
    into v_rows
  from (
    select e.id, e.event_id, e.event_type, e.observed_at, e.recorded_at, e.status,
           e.consent_category, e.payload
    from public.device_events e
    where e.device_id = p_device
    order by e.observed_at asc, e.id asc
    limit 50000
  ) e;

  perform public.pd_audit_sensitive_read(v_family, p_device, 'export', jsonb_array_length(v_rows), null);

  return v_rows;
end;
$$;

revoke all on function public.rpc_read_export_v1(uuid) from public, anon;
grant execute on function public.rpc_read_export_v1(uuid) to authenticated;

-- Search, with the entry appended before the results are handed back. Rebuilt from
-- 20261123200000 (the halfvec body); the only change is the wrapper and the audit.
create or replace function public.rpc_search_events_v2(
  p_device uuid,
  p_query text default null,
  p_package text default null,
  p_type text default null,
  p_from timestamptz default null,
  p_to timestamptz default null,
  p_limit integer default 50,
  p_offset integer default 0,
  p_negate text[] default '{}',
  p_channel text default null,
  p_has_text boolean default null,
  p_mode text default 'all',
  p_embedding vector default null
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $function$
declare
  v_family uuid;
  v_tsq tsquery;
  v_neg_tsq tsquery;
  v_terms text[] := '{}';
  v_neg_terms text[] := '{}';
  v_term text;
  v_joiner text;
  v_mode text := coalesce(p_mode, 'all');
  v_fuzzy text;
  v_semantic boolean := false;
  v_hybrid boolean := false;
  v_result jsonb;
  v_total integer;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  -- Punctuation is stripped before it reaches to_tsquery: a search box is not a place to be
  -- careful, and a stray bracket must not be a 500.
  if p_query is not null and btrim(p_query) <> '' then
    foreach v_term in array regexp_split_to_array(btrim(p_query), '\s+') loop
      v_term := regexp_replace(v_term, '[^A-Za-z0-9]', '', 'g');
      if v_term <> '' then
        v_terms := v_terms || (v_term || ':*');
      end if;
    end loop;
  end if;

  foreach v_term in array coalesce(p_negate, '{}') loop
    v_term := regexp_replace(v_term, '[^A-Za-z0-9]', '', 'g');
    if v_term <> '' then
      v_neg_terms := v_neg_terms || (v_term || ':*');
    end if;
  end loop;

  -- A semantic query without a query vector is a caller error, not an empty result:
  -- silently returning everything would look like a working search.
  if v_mode in ('semantic', 'hybrid') then
    if p_embedding is null then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'semantic search needs p_embedding';
    end if;
    v_semantic := true;
    v_hybrid := v_mode = 'hybrid';
  end if;

  if v_mode = 'fuzzy' then
    v_fuzzy := array_to_string(v_terms, ' ');
    v_fuzzy := replace(replace(v_fuzzy, ':*', ''), '&', ' ');
  elsif array_length(v_terms, 1) is not null then
    v_joiner := case when v_mode = 'any' then ' | ' else ' & ' end;
    v_tsq := to_tsquery('english', array_to_string(v_terms, v_joiner));
  end if;

  if array_length(v_neg_terms, 1) is not null then
    v_neg_tsq := to_tsquery('english', array_to_string(v_neg_terms, ' | '));
  end if;

  v_result := jsonb_build_object(
    'mode', v_mode,
    'results', coalesce((
      select jsonb_agg(row_to_json(t)::jsonb order by t.score desc, t.observed_at desc)
      from (
        select e.event_id,
               e.event_type,
               e.observed_at,
               coalesce(e.payload ->> 'package_name', e.payload ->> 'package') as package,
               e.payload ->> 'label' as label,
               e.payload ->> 'title' as title,
               e.payload ->> 'channel_id' as channel,
               case
                 when v_tsq is null then null
                 else ts_headline('english', e.search_text, v_tsq,
                                  'StartSel=<mark>, StopSel=</mark>, MaxWords=24, MinWords=8')
               end as snippet,
               case
                 when v_hybrid and v_tsq is not null then
                   0.6 * (1 - (e.embedding <=> (p_embedding::halfvec)))
                   + 0.4 * (ts_rank_cd(e.search_vector, v_tsq) / (1 + ts_rank_cd(e.search_vector, v_tsq)))
                 when v_semantic then 1 - (e.embedding <=> (p_embedding::halfvec))
                 when v_tsq is not null then ts_rank_cd(e.search_vector, v_tsq)
                 when v_fuzzy is not null and v_fuzzy <> ''
                   then word_similarity(v_fuzzy, e.search_text)
                 else 0
               end as score
        from public.all_device_events e
        where e.device_id = p_device
          and (p_channel is null or e.payload ->> 'channel_id' = p_channel)
          and (p_has_text is null or (e.payload ? 'text') = p_has_text)
          and (p_package is null
               or coalesce(e.payload ->> 'package_name', e.payload ->> 'package') = p_package)
          and (p_type is null or e.event_type = p_type)
          and (p_from is null or e.observed_at >= p_from)
          and (p_to is null or e.observed_at < p_to)
          and (v_neg_tsq is null or not (e.search_vector @@ v_neg_tsq))
          and (
            case
              when v_hybrid and v_tsq is not null
                then e.embedding is not null and e.search_vector @@ v_tsq
              when v_semantic
                then e.embedding is not null
              when v_tsq is not null then e.search_vector @@ v_tsq
              when v_fuzzy is not null and v_fuzzy <> ''
                then word_similarity(v_fuzzy, e.search_text) > 0.35
              else true
            end)
        order by score desc, observed_at desc
        limit greatest(1, least(p_limit, 200))
        offset greatest(0, p_offset)
      ) t
    ), '[]'::jsonb)
  );

  select count(*) into v_total
  from public.all_device_events e
  where e.device_id = p_device
    and (p_channel is null or e.payload ->> 'channel_id' = p_channel)
    and (p_has_text is null or (e.payload ? 'text') = p_has_text)
    and (p_package is null
         or coalesce(e.payload ->> 'package_name', e.payload ->> 'package') = p_package)
    and (p_type is null or e.event_type = p_type)
    and (p_from is null or e.observed_at >= p_from)
    and (p_to is null or e.observed_at < p_to)
    and (v_neg_tsq is null or not (e.search_vector @@ v_neg_tsq))
    and (
      case
        when v_semantic and v_tsq is not null
          then e.embedding is not null and e.search_vector @@ v_tsq
        when v_semantic
          then e.embedding is not null
        when v_tsq is not null then e.search_vector @@ v_tsq
        when v_fuzzy is not null and v_fuzzy <> ''
          then word_similarity(v_fuzzy, e.search_text) > 0.35
        else true
      end);

  perform public.pd_audit_sensitive_read(v_family, p_device, 'diary', v_total, null);

  return v_result || jsonb_build_object('total', v_total);
end;
$function$;

revoke all on function public.rpc_search_events_v2(
  uuid, text, text, text, timestamptz, timestamptz, integer, integer, text[], text, boolean, text, vector)
  from public, anon;
grant execute on function public.rpc_search_events_v2(
  uuid, text, text, text, timestamptz, timestamptz, integer, integer, text[], text, boolean, text, vector)
  to authenticated;

-- "Is she home?" — rebuilt from 20261123130000 with the entry appended. The row count is
-- the number of phones the answer covers, not the number of coordinates: the payload has to
-- be a count, and this one is bounded by the household.
create or replace function public.rpc_home_status_v1(p_family uuid)
returns jsonb
language plpgsql
volatile
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_home public.family_home;
  v_devices jsonb;
begin
  perform public.require_family_role(p_family, array['owner', 'parent']);

  select * into v_home from public.family_home where family_id = p_family;

  with latest as (
    select distinct on (e.device_id)
      e.device_id,
      e.observed_at,
      (e.payload ->> 'latitude')::double precision as latitude,
      (e.payload ->> 'longitude')::double precision as longitude,
      (e.payload ->> 'accuracy_m')::double precision as accuracy_m,
      e.payload ->> 'precision' as precision
    from public.all_device_events e
    join public.devices d on d.id = e.device_id
    where d.family_id = p_family
      and e.event_type = 'LOCATION_SAMPLE'
      and d.revoked_at is null
    order by e.device_id, e.observed_at desc
  )
  select coalesce(jsonb_agg(jsonb_build_object(
           'device_id', d.id,
           'nickname', d.nickname,
           'observed_at', l.observed_at,
           'sample_age_seconds', case when l.observed_at is null then null
                                      else extract(epoch from (now() - l.observed_at))::bigint end,
           'accuracy_m', l.accuracy_m,
           'precision', l.precision,
           'distance_m', case when v_home.family_id is null or l.latitude is null
                              then null
                              else round((6371000 * 2 * asin(sqrt(
                                     power(sin(radians(l.latitude - v_home.latitude) / 2), 2) +
                                     cos(radians(v_home.latitude)) * cos(radians(l.latitude)) *
                                     power(sin(radians(l.longitude - v_home.longitude) / 2), 2)
                                   )))::numeric)
                         end
         ) order by d.nickname), '[]'::jsonb)
    into v_devices
  from public.devices d
  left join latest l on l.device_id = d.id
  where d.family_id = p_family and d.revoked_at is null;

  perform public.pd_audit_sensitive_read(
    p_family, null, 'location', jsonb_array_length(v_devices), null);

  return jsonb_build_object(
    'home', case when v_home.family_id is null then 'null'::jsonb else jsonb_build_object(
      'latitude', v_home.latitude,
      'longitude', v_home.longitude,
      'radius_m', v_home.radius_m,
      'from_location_at', v_home.from_location_at,
      'set_at', v_home.set_at) end,
    'devices', v_devices);
end;
$function$;

comment on function public.rpc_home_status_v1(uuid) is
  'Where each phone is relative to the declared home. Audited as a location read: it is the only place a parent sees a coordinate.';

-- The home page's other question — "are the limits being enforced?" — reads two columns of
-- the newest guard transition. That is device state, not diary content, so it is neither
-- audited nor given the diary's row shape: a phone that turned its guard off is the same
-- class of fact as its battery level, and logging it on every page view would bury the
-- reads that matter.
create or replace function public.rpc_latest_guard_event_v1(p_device uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_event jsonb;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select jsonb_build_object('event_type', e.event_type, 'observed_at', e.observed_at)
    into v_event
  from public.device_events e
  where e.device_id = p_device
    and e.event_type in ('GUARD_ENABLED', 'GUARD_DISABLED')
  order by e.observed_at desc
  limit 1;

  return v_event;
end;
$$;

revoke all on function public.rpc_latest_guard_event_v1(uuid) from public, anon;
grant execute on function public.rpc_latest_guard_event_v1(uuid) to authenticated;

-- The grants go. Five tables, five REVOKEs, and the RLS policies above them stay: they are
-- still what decides the rows for the definer readers that run as the owner, and a policy
-- with no grant is inert rather than dangerous.
revoke select on public.device_events from authenticated;
revoke select on public.archived_device_events from authenticated;
revoke select on public.all_device_events from authenticated;
revoke select on public.comms_metadata from authenticated;
revoke select on public.context_snapshots from authenticated;

-- Belt and braces: anon never had these, and a future default-privilege change must not
-- hand them over.
revoke select on public.device_events from anon;
revoke select on public.archived_device_events from anon;
revoke select on public.all_device_events from anon;
revoke select on public.comms_metadata from anon;
revoke select on public.context_snapshots from anon;

-- ---------------------------------------------------------------------------
-- §2b R10-ADV8-03 (cont.) — the readers that were not rebuilt, and why they had to be
-- ---------------------------------------------------------------------------
-- Closing the tables is only half the finding. Four older readers still hand a parent the
-- same content through `SECURITY DEFINER` — the coordinate, the context snapshot, the
-- activity feed, and the superseded search — and each one left no entry. An audit chain
-- that a caller can step around by naming a different function is a record of what the
-- portal chose to confess, which is the sentence this migration opened with.
--
-- They are rebuilt rather than revoked because the portal calls three of them on ordinary
-- page loads (`rpc_latest_location_v1` on the device page, `rpc_latest_context_snapshot_v1`
-- on the diary, `rpc_activity_v1` on the activity card) and `20_activity_search.sql` drives
-- the old search. A revoke would be a page that stops loading; the audit is one `perform`
-- in a body that already had the family check.
--
-- `stable` becomes `volatile` on all four: a function that writes an audit row is not
-- stable, and PostgreSQL refuses the insert if the marker says otherwise. The two
-- aggregate readers (`rpc_device_stats_v1`, `rpc_app_digest_v1`, `rpc_device_rhythm_v1`)
-- are left alone deliberately — they return counts and minutes, not diary rows, and §5 of
-- the plan (R12-PG-05) owns the viewer-scope restriction over summaries.
--
-- `rpc_home_status_v1` above was redefined without a grant line and inherited the PRE-EXISTING
-- ACL, which still carried PUBLIC execute. It is the audited replacement for a coordinate
-- read; a role that no longer exists in any request should not be able to call it.
revoke all on function public.rpc_home_status_v1(uuid) from public, anon;

-- "Where is she right now", one device. The row count is 1 when there is a fix and 0 when
-- there is not: an absent fix is still an answer a parent asked for, and logging it as a
-- read of nothing keeps the counts honest.
create or replace function public.rpc_latest_location_v1(p_device uuid)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $function$
declare
  v_family uuid;
  v_row record;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select e.observed_at, e.payload
    into v_row
  from public.all_device_events e
  where e.device_id = p_device and e.event_type = 'LOCATION_SAMPLE'
  order by e.observed_at desc
  limit 1;

  if not found then
    perform public.pd_audit_sensitive_read(v_family, p_device, 'location', 0, null);
    return jsonb_build_object('available', false);
  end if;

  perform public.pd_audit_sensitive_read(v_family, p_device, 'location', 1, null);

  return jsonb_build_object(
    'available', true,
    'observed_at', v_row.observed_at,
    'latitude', v_row.payload ->> 'latitude',
    'longitude', v_row.payload ->> 'longitude',
    'accuracy_m', v_row.payload ->> 'accuracy_m',
    'provider', v_row.payload ->> 'provider',
    'precision', v_row.payload ->> 'precision',
    'altitude_m', v_row.payload ->> 'altitude_m',
    'speed_mps', v_row.payload ->> 'speed_mps',
    'bearing_deg', v_row.payload ->> 'bearing_deg',
    'fix_age_seconds', v_row.payload ->> 'fix_age_seconds',
    'is_mocked', (v_row.payload ->> 'is_mocked')::boolean
  );
end;
$function$;

revoke all on function public.rpc_latest_location_v1(uuid) from public, anon;
grant execute on function public.rpc_latest_location_v1(uuid) to authenticated;

-- The context snapshot is what the diary page shows above the feed: foreground app, screen
-- state, the last notification the phone was willing to describe. It is diary content in
-- a different shape, so it is logged as one rather than given a category of its own; the
-- closed list in `pd_sensitive_read_categories()` is what keeps this honest.
create or replace function public.rpc_latest_context_snapshot_v1(p_device uuid)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $function$
declare
  v_family uuid;
  v_row record;
begin
  select d.family_id into v_family from public.devices d where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select c.captured_at, c.fields
    into v_row
  from public.context_snapshots c
  where c.device_id = p_device
    and c.expires_at > now()
  order by c.captured_at desc
  limit 1;

  if not found then
    perform public.pd_audit_sensitive_read(v_family, p_device, 'diary', 0, null);
    return jsonb_build_object('available', false);
  end if;

  perform public.pd_audit_sensitive_read(v_family, p_device, 'diary', 1, null);

  return jsonb_build_object(
    'available', true,
    'captured_at', v_row.captured_at,
    'fields', v_row.fields);
end;
$function$;

revoke all on function public.rpc_latest_context_snapshot_v1(uuid) from public, anon;
grant execute on function public.rpc_latest_context_snapshot_v1(uuid) to authenticated;

-- The activity feed, row for row out of `device_events`. The entry carries the number of
-- rows returned, which is what a parent's own page actually saw.
create or replace function public.rpc_activity_v1(p_device uuid, p_limit integer default 100)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $function$
declare
  v_family uuid;
  v_result jsonb;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select coalesce(jsonb_agg(row_to_json(t)::jsonb order by t.observed_at desc), '[]'::jsonb)
    into v_result
  from (
    select e.event_type,
           coalesce(e.payload ->> 'package_name', e.payload ->> 'package') as package,
           e.payload ->> 'label' as label,
           e.payload ->> 'title' as title,
           e.payload ->> 'precision' as precision,
           (e.payload ->> 'duration_seconds')::int as duration_seconds,
           left(coalesce(e.payload ->> 'screen_text', e.payload ->> 'text', ''), 2048) as text,
           (e.payload ->> 'truncated')::boolean as truncated,
           e.observed_at
    from public.device_events e
    where e.device_id = p_device
      and e.event_type in (
        'APP_FOREGROUND_STARTED', 'APP_FOREGROUND_ENDED',
        'APP_INSTALLED', 'APP_UNINSTALLED', 'APP_UPDATED',
        'NOTIFICATION_POSTED', 'SCREEN_TEXT',
        'SCREEN_ON', 'SCREEN_OFF', 'UNLOCK', 'LOCK', 'BOOT',
           'LIMIT_REACHED')
    order by e.observed_at desc
    limit greatest(1, least(p_limit, 500))
  ) t;

  perform public.pd_audit_sensitive_read(
    v_family, p_device, 'diary', jsonb_array_length(v_result), null);

  return v_result;
end;
$function$;

revoke all on function public.rpc_activity_v1(uuid, integer) from public, anon;
grant execute on function public.rpc_activity_v1(uuid, integer) to authenticated;

-- The superseded search. `rpc_search_events_v2` is what the portal calls and what this
-- migration audited; v1 kept the same rows behind a different name, which is exactly the
-- bypass the revoke above is meant to prevent. Kept callable for the clients that ask for
-- it by name (and for `20_activity_search.sql`, which pins its query parsing), but logged
-- like its successor. Deleting it is R12-PG-05's call, not this file's.
create or replace function public.rpc_search_events_v1(
  p_device uuid,
  p_query text default null,
  p_package text default null,
  p_type text default null,
  p_from timestamptz default null,
  p_to timestamptz default null,
  p_limit integer default 50,
  p_offset integer default 0
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $function$
declare
  v_family uuid;
  v_tsq tsquery;
  v_term text;
  v_terms text[] := '{}';
  v_result jsonb;
  v_total integer;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  if p_query is not null and btrim(p_query) <> '' then
    foreach v_term in array regexp_split_to_array(btrim(p_query), '\s+') loop
      v_term := regexp_replace(v_term, '[^A-Za-z0-9]', '', 'g');
      if v_term <> '' then
        v_terms := v_terms || (v_term || ':*');
      end if;
    end loop;

    if array_length(v_terms, 1) is not null then
      v_tsq := to_tsquery('english', array_to_string(v_terms, ' & '));
    end if;
  end if;

  with filtered as (
    select e.event_id,
           e.event_type,
           e.observed_at,
           coalesce(e.payload ->> 'package_name', e.payload ->> 'package') as package,
           e.payload ->> 'label' as label,
           e.payload ->> 'title' as title,
           case
             when v_tsq is null then null
             else ts_headline(
               'english',
               public.event_search_text(e.payload),
               v_tsq,
               'StartSel=<mark>, StopSel=</mark>, MaxWords=24, MinWords=8')
           end as snippet,
           case when v_tsq is null then 0 else ts_rank_cd(e.search_vector, v_tsq) end as score,
           count(*) over () as total
    from public.device_events e
    where e.device_id = p_device
      and (v_tsq is null or e.search_vector @@ v_tsq)
      and (p_package is null or coalesce(e.payload ->> 'package_name', e.payload ->> 'package') = p_package)
      and (p_type is null or e.event_type = p_type)
      and (p_from is null or e.observed_at >= p_from)
      and (p_to is null or e.observed_at < p_to)
  )
  select coalesce(jsonb_agg(row_to_json(t)::jsonb order by t.score desc, t.observed_at desc), '[]'::jsonb)
    into v_result
  from (
    select event_id, event_type, observed_at, package, label, title, snippet, score
    from filtered
    order by score desc, observed_at desc
    limit greatest(1, least(p_limit, 200))
    offset greatest(0, p_offset)
  ) t;

  select count(*)
    into v_total
  from public.device_events e
  where e.device_id = p_device
    and (v_tsq is null or e.search_vector @@ v_tsq)
    and (p_package is null or coalesce(e.payload ->> 'package_name', e.payload ->> 'package') = p_package)
    and (p_type is null or e.event_type = p_type)
    and (p_from is null or e.observed_at >= p_from)
    and (p_to is null or e.observed_at < p_to);

  perform public.pd_audit_sensitive_read(v_family, p_device, 'diary', v_total, null);

  return jsonb_build_object('results', v_result, 'total', v_total);
end;
$function$;

revoke all on function public.rpc_search_events_v1(
  uuid, text, text, text, timestamptz, timestamptz, integer, integer) from public, anon;
grant execute on function public.rpc_search_events_v1(
  uuid, text, text, text, timestamptz, timestamptz, integer, integer) to authenticated;

-- ---------------------------------------------------------------------------
-- §3 R10-A6-06 — the flush leaves the database, and the workers stop being gods
-- ---------------------------------------------------------------------------
-- `job_flush_push_v1` read a service-role key out of Vault and posted it through `pg_net`.
-- That put the key that bypasses every policy in this schema inside a table readable by the
-- database's own superusers, and it meant the database could authenticate as the platform.
-- The flush is a timer's job, not a database's: the host runs it
-- (`deploy/systemd/pd-flush.timer` → `/notify-push`), and the key lives only in the
-- service's environment (`SUPABASE_SERVICE_ROLE_KEY` for the function,
-- `NOTIFY_PUSH_WEBHOOK_SECRET` for the caller it accepts).
--
-- The function stays as a tombstone that names where the work went. Deleting it would make
-- `job_run_v1('flush_push')` — which the old cron entry called — raise into the failure
-- path and record a failure for a job that is simply somewhere else; a caller that still
-- arrives here gets an answer instead of a stack trace.
--
-- Removing the schedule first: a scheduled function that no longer does its work is worse
-- than a removed one.
do $$
begin
  if to_regclass('cron.job') is not null then
    if exists (select 1 from cron.job where jobname = 'pd_flush_push') then
      perform cron.unschedule((select jobid from cron.job where jobname = 'pd_flush_push'));
    end if;
  end if;
exception
  when undefined_table or undefined_function or insufficient_privilege then
    raise notice 'could not unschedule pd_flush_push here: %', sqlerrm;
end $$;

create or replace function public.job_flush_push_v1()
returns jsonb
language sql
immutable
set search_path = public, pg_temp
as $$
  select jsonb_build_object(
    'skipped', 'moved_to_host',
    'reason', 'the push flush runs from deploy/systemd/pd-flush.timer; the database holds no service-role key');
$$;

comment on function public.job_flush_push_v1() is
  'Tombstone: the push flush moved to the host timer so the database no longer needs a service-role key. Returns moved_to_host and calls nothing.';

-- A job that no longer runs must not be monitored as though it did: `job_check_job_liveness_v1`
-- would open JOB_STALE:flush_push within three cadences and page somebody about a timer that
-- lives outside Postgres.
delete from public.job_runs where job = 'flush_push';

-- The secrets. `pd_functions_url` goes with the key: a URL on its own is not a credential,
-- but it is the address of an endpoint whose only caller just moved, and leaving half a
-- credential pair behind invites the other half back.
do $$
begin
  if to_regclass('vault.secrets') is not null then
    delete from vault.secrets
     where name in ('pd_service_role_key', 'pd_functions_url');
  end if;
exception
  when insufficient_privilege then
    raise notice 'vault.secrets not writable from the migration role; purge it by hand: %', sqlerrm;
end $$;

-- Two workers, neither of which may see around a policy. `NOBYPASSRLS` is explicit rather
-- than inherited: it is the property the two roles exist for, and a role created without a
-- stated policy attribute is one an operator will "fix" later.
--
-- `NOINHERIT` on purpose: a login role that is a member must `SET ROLE` to act as the
-- worker, so a connection cannot be a push worker and an embed worker at once by accident,
-- and the audit of who did what names the role that did it.
do $$
begin
  if not exists (select 1 from pg_roles where rolname = 'pd_push_worker') then
    create role pd_push_worker nologin noinherit nobypassrls;
  end if;
  if not exists (select 1 from pg_roles where rolname = 'pd_embed_worker') then
    create role pd_embed_worker nologin noinherit nobypassrls;
  end if;
exception
  when insufficient_privilege then
    raise notice 'cannot create worker roles from this session: %', sqlerrm;
end $$;

do $$
begin
  execute 'alter role pd_push_worker nobypassrls';
  execute 'alter role pd_embed_worker nobypassrls';
exception
  when insufficient_privilege or undefined_object then
    raise notice 'cannot restate NOBYPASSRLS on the worker roles: %', sqlerrm;
end $$;

grant usage on schema public to pd_push_worker, pd_embed_worker;
grant execute on function public.job_push_due_v1() to pd_push_worker;
grant execute on function public.job_push_outcome_v1(uuid, boolean, text) to pd_push_worker;
grant execute on function public.job_unembedded_events_v1(integer) to pd_embed_worker;
grant execute on function public.job_set_event_embedding_v1(uuid, vector) to pd_embed_worker;

-- `backup_reader` keeps the one property a dump needs — every row, RLS included — and
-- loses the blanket. `pg_read_all_data` grants SELECT on every table in every schema,
-- including the ones that arrive later, which is exactly how a backup role becomes a
-- secrets role the day someone installs something new. Table grants in `public` only.
--
-- BYPASSRLS is deliberate and is not the same decision: a dump that honours RLS is a dump
-- of one tenant's rows with every other tenant's missing, and an incomplete backup that
-- looks complete is worse than none.
do $$
begin
  if not exists (select 1 from pg_roles where rolname = 'backup_reader') then
    create role backup_reader nologin noinherit bypassrls;
  end if;
exception
  when insufficient_privilege then
    raise notice 'cannot create backup_reader from this session: %', sqlerrm;
end $$;

-- One guarded block per grant: a database that has `vault` but not `net` (or vice versa)
-- must not lose the revoke that did apply, which is what one block around all four does —
-- the first failure rolls the whole subtransaction back.
do $$
begin
  if exists (select 1 from pg_roles where rolname = 'pg_read_all_data') then
    execute 'revoke pg_read_all_data from backup_reader';
  end if;
exception
  when insufficient_privilege or undefined_object then
    raise notice 'could not revoke pg_read_all_data from backup_reader: %', sqlerrm;
end $$;

do $$
begin
  execute 'revoke all on all tables in schema vault from backup_reader';
exception
  when insufficient_privilege or invalid_schema_name or undefined_object then
    raise notice 'no vault schema to revoke from backup_reader: %', sqlerrm;
end $$;

do $$
begin
  execute 'revoke all on schema vault from backup_reader';
exception
  when insufficient_privilege or invalid_schema_name or undefined_object then
    raise notice 'no vault schema to revoke from backup_reader: %', sqlerrm;
end $$;

do $$
begin
  execute 'revoke all on all tables in schema net from backup_reader';
exception
  when insufficient_privilege or invalid_schema_name or undefined_object then
    raise notice 'no net schema to revoke from backup_reader: %', sqlerrm;
end $$;

do $$
begin
  execute 'revoke all on schema net from backup_reader';
exception
  when insufficient_privilege or invalid_schema_name or undefined_object then
    raise notice 'no net schema to revoke from backup_reader: %', sqlerrm;
end $$;

grant usage on schema public to backup_reader;
grant select on all tables in schema public to backup_reader;

commit;
