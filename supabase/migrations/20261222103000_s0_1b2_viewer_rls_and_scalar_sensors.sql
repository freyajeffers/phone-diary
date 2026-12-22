-- S0-2A / R12-PG-05 (remainder) — the scalar-sensor vocabulary's privilege boundary.
--
-- What was already closed. `20261209220000` did the viewer half of R12-PG-05:
-- `daily_summaries`, `context_snapshots` and `enforcement_decisions` have no API-role
-- grant at all (their only readers are SECURITY DEFINER RPCs that demand an owner or a
-- parent), `alerts` keeps its grant but its policy asks `has_family_role(...,
-- array['owner','parent'])`, and `sensors` became the closed vocabulary in
-- `context_sensor_valid(key, value)`. This file does not repeat any of that; it is
-- checked, not re-implemented, by pgTAP `63g`.
--
-- What was left. The vocabulary function has two callers, `rpc_report_context_snapshot_v1`
-- (SECURITY DEFINER, so it runs as the owner) and the table trigger
-- `context_snapshots_fields_vocabulary`. The trigger function was an invoker-rights
-- function, and `context_field_valid` is executable by PUBLIC while
-- `context_sensor_valid` is executable by nobody but its owner. PostgreSQL plans a SQL
-- function body as a whole, so the reference to the unprivileged function is resolved
-- for *every* field, not only for `sensors`: any caller that is not the owner gets
--
--     ERROR: permission denied for function context_sensor_valid
--
-- for `battery_pct` as readily as for `light_lux`. Reproduced on the local stack as
-- `authenticated` and as `anon`; the RPC path never saw it because the definer is the
-- owner, which is exactly why it stayed hidden.
--
-- Two changes, and each one is the least that closes it:
--
--   * The trigger function becomes SECURITY DEFINER with the pinned `search_path` the
--     project's guard functions carry. A validation trigger runs as whoever wrote the
--     row; the vocabulary it enforces is the table's rule, not the writer's privilege,
--     so the function that holds it must not depend on the writer's grants.
--   * `context_field_valid` is revoked from PUBLIC. It is an internal helper: the RPC
--     and the trigger reach it as the owner, and no client calls it. Leaving it
--     callable-but-broken was the shape that hid the defect.
--
-- The entry shape is tightened in the same rebuild. `{state, value}` was checked for
-- `state`, but a non-ok entry was allowed to carry anything else it liked, so a
-- 1 KB bag of text fitted under `{"state": "unavailable", "value": {...}}` — the exact
-- channel the sensors vocabulary exists to close, one key over. Now an entry is exactly
-- `{state}` when the reading is unavailable or denied, and exactly `{state, value}` with
-- a vocabulary-checked value when it is ok.
--
-- This table has no client write path, so there is no write policy and no `WITH CHECK`
-- to add: `01_grants_and_rls` holds the floor that no public table carries a
-- non-SELECT policy or a client write grant, and the acknowledgement a parent makes
-- goes through `rpc_ack_alert_v1`. A `WITH CHECK` clause exists to constrain a writer,
-- and the constraint here is that there is no writer; `63g` asserts that any future
-- write policy on these four tables must carry one, so the acceptance criterion is
-- enforced forward rather than asserted away.

-- ---------------------------------------------------------------------------
-- 1. The vocabulary chain no longer depends on the caller's grants
-- ---------------------------------------------------------------------------
create or replace function public.pd_context_snapshot_fields_valid()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_key text;
  v_entry jsonb;
  v_state text;
begin
  -- An oversized or non-object `fields` is the table's own constraint to refuse
  -- (`context_snapshots_fields_bytes` / `context_snapshots_fields_object`, SQLSTATE 23514),
  -- and this trigger has nothing to add to that sentence. Returning here keeps the check
  -- that already exists the one that speaks.
  if jsonb_typeof(new.fields) is distinct from 'object'
     or octet_length(new.fields::text) > 1024 then
    return new;
  end if;

  for v_key, v_entry in select key, value from jsonb_each(new.fields) loop
    if jsonb_typeof(v_entry) is distinct from 'object' then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('%s must be {state, value}', v_key);
    end if;

    -- Exactly the two keys the shape names. An extra key is a place to put something
    -- that is not a reading, and the RPC rebuilds entries for the same reason.
    if exists (select 1 from jsonb_object_keys(v_entry) as k
                where k not in ('state', 'value')) then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('%s carries a key that is not state or value', v_key);
    end if;

    v_state := v_entry ->> 'state';
    if v_state is null or v_state not in ('ok', 'unavailable', 'permission_denied') then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('%s state must be ok, unavailable or permission_denied', v_key);
    end if;

    if v_state <> 'ok' then
      -- "The phone could not say" carries no reading. A value beside that word is a
      -- reading the vocabulary never saw.
      if v_entry ? 'value' then
        raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
          detail = format('%s is %s and cannot carry a value', v_key, v_state);
      end if;
      continue;
    end if;

    if not (v_entry ? 'value') then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('%s is ok but carries no value', v_key);
    end if;

    if not public.context_field_valid(v_key, v_entry -> 'value') then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('%s has a value outside its vocabulary', v_key);
    end if;
  end loop;

  return new;
end;
$$;

comment on function public.pd_context_snapshot_fields_valid() is
  'The table''s half of the field vocabulary. SECURITY DEFINER: the rule belongs to the table, not to whoever wrote the row.';

-- The helper is internal. The RPC and the trigger above reach it as the owner; no
-- client does, and a grant that only ever produced a permission error was the reason
-- the broken inner call went unnoticed.
revoke all on function public.context_field_valid(text, jsonb) from public, anon, authenticated;

comment on function public.context_field_valid(text, jsonb) is
  'The closed vocabulary of a context snapshot field, and the type each one must carry. `sensors` is a closed set of numeric readings. Internal: no API role executes it.';
