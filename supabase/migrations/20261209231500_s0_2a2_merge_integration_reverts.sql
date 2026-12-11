-- S0-2A2 follow-up (merge integration): two things the Sprint-0 rebuilds reverted.
--
-- The repository has hit this failure mode before, and this card's merge hit it twice:
-- a `create or replace` written against an older body silently drops whatever was added
-- to the function in between. Neither revert is visible on either branch alone — master is
-- green, each Sprint-0 branch is green, and the loss only appears when they are merged.
--
-- 1. `rpc_validate_policy_v1`. W09-03 (`20261209135000_school_calendar_and_profiles.sql`)
--    added `policy_device_owner_schedule_issues()` and called it from the validator, so a
--    malformed school calendar, place profile or study preset was an error. A3's allowlist
--    migration (`20261209203000`) rebuilt the validator and kept every other call —
--    including its own new `policy_schedule_span_issues()` — but not that one, so the
--    school-calendar suite's thirteen refusals became `valid: true`.
--
-- 2. `rpc_record_consent_v1`. The same W09-03 migration added `location_coarse` as a
--    consent category. A3 replaced the category test with the shared
--    `policy_category_allowed()` predicate and B1 (`20261209210000`) rebuilt it again for
--    the `comms` withdrawal path; both were written before W09-03 landed, so both lost the
--    category and every device call for it answered `PT400 unsupported consent category`.
--
-- 3. `rpc_search_events_v2`. `20261209141000` made the search envelope count what it
--    returns: in semantic mode the list returns every embedded row, so the total must use
--    the same predicate. A3 rebuilt the function for the audit entry from the halfvec body
--    (`20261123200000`) and the count went back to "words AND a vector", so pgTAP `65`
--    sees a page of three results that claims one. The A3 body is kept (it carries the
--    audit) and only the count's first branch is restored.
--
-- All three functions are rebuilt here from their NEWEST definitions — A3's validator,
-- B1's consent, A3's audited search — so nothing else is reverted on the way back.
-- `location_coarse` deliberately
-- does not join `policy_category_allowed`: a policy asks for a kind of collection and both
-- location granularities answer the same question, which is why the school-calendar work
-- made it a consent-only category. The consent path accepts it by name and maps it to the
-- same `location` capability that gates the coarse worker.
--
-- Nothing else is changed: the allowlist, the window caps, the `comms` withdrawal path and
-- the guardrail blocks all keep the behaviour their own migrations pinned.

-- ---------------------------------------------------------------------------
-- 1. The validator keeps the calendar, place-profile and study-preset checks
-- ---------------------------------------------------------------------------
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
  -- The school-calendar work's block (20261209135000) was dropped when this function was
  -- rebuilt for the allowlists; it is the only caller of the calendar, place-profile and
  -- study-preset validator, so without it a malformed calendar validated as clean.
  v_issues := v_issues || public.policy_device_owner_schedule_issues(v_normalized);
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
        -- `v_hybrid`, not `v_semantic`: the first branch means "the words AND a vector",
        -- which is what the result list asks for. Written the other way round, a semantic
        -- query with words in it listed every embedded row while counting only the rows
        -- whose words matched — the §22.14 defect `20261209141000` fixed and A3's rebuild
        -- lost (pgTAP 65).
        when v_hybrid and v_tsq is not null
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


-- ---------------------------------------------------------------------------
-- 2. The consent path keeps the coarse-location category
-- ---------------------------------------------------------------------------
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

  -- `location_coarse` is a consent the school-calendar work added (20261209135000) and
  -- is deliberately not a policy category: a policy asks for a kind of collection, and
  -- both location granularities answer the same question. It is accepted here by name so
  -- the consent the child gives still has somewhere to land.
  if not (public.policy_category_allowed(v_category) or v_category = 'location_coarse') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unsupported consent category';
  end if;

  if p_source not in ('onboarding', 'settings', 'server_policy') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'source must be onboarding, settings, or server_policy';
  end if;

  if p_enabled is distinct from true and v_category <> 'comms' then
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
    when 'location_coarse' then 'location'
    else null
  end;

  if p_enabled is distinct from true then
    -- Withdrawal: append an explicit "off" row and stop. The new row is the newest one, so
    -- every reader of `permission_consents` — the comms gate included — sees the decision
    -- without any of them needing to know about this branch.
    select family_id into v_family from public.devices where id = v_device;

    insert into public.permission_consents (
      family_id, device_id, category, disclosure_version, enabled, source, native_state,
      granted_at, revoked_at, created_at
    ) values (
      v_family, v_device, v_category, p_disclosure_version, false, p_source,
      p_native_state, null, clock_timestamp(), clock_timestamp()
    )
    returning id into v_id;

    perform public.append_audit(
      v_family, 'device', v_device, 'CONSENT_REVOKED', 'device', v_device,
      jsonb_build_object('category', v_category, 'disclosure_version', p_disclosure_version));

    return jsonb_build_object(
      'consent_id', v_id, 'category', v_category, 'enabled', false, 'revoked', true);
  end if;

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
