-- enforcement decisions — the other half of "what happened, and why".
--
-- A block screen says "you are over your limit". It cannot say *which rule* decided, or
-- whether the phone was allowed, degraded, or overridable — and a parent who asks "why is
-- this blocked?" deserves the rule and the reason, not a fresh inference from a
-- screenshot. This table is the phone's report of each enforcement outcome, one row per
-- decision, and it is what makes the summaries' spikes and the burst alerts attributable:
-- an alert may point at a decision, and a decision may point at the alert it caused.
--
-- Deliberately small:
--
--   * `outcome` is allowed / blocked / degraded. There is no score, no confidence, and no
--     "risk" — the phone's verdict is what it is.
--   * `rule_id` is the policy's identifier for the rule that fired, or null when nothing
--     decided (a degraded outcome with no rule is still a fact worth keeping).
--   * `reason_code` is the app's own vocabulary and is required: an outcome without a
--     reason is the black box this table exists to avoid.
--   * `metadata` is jsonb but capped, and it is the phone's claim, not a log of content.
--
-- Retention is 180 days, the same window as alerts: this is evidence for a parent's
-- "why" question, not a raw event stream.

create table if not exists public.enforcement_decisions (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  device_id uuid not null references public.devices(id) on delete cascade,
  decided_at timestamptz not null default now(),
  outcome text not null check (outcome in ('allowed', 'blocked', 'degraded')),
  rule_id text check (rule_id is null or rule_id ~ '^.{1,120}$'),
  reason_code text not null check (reason_code ~ '^.{1,64}$'),
  source text not null default 'device' check (source in ('device', 'server')),
  metadata jsonb not null default '{}'::jsonb,
  constraint enforcement_decisions_metadata_bytes check (octet_length(metadata::text) <= 512)
);

comment on table public.enforcement_decisions is
  'One row per enforcement outcome (allowed/blocked/degraded) with the rule and reason the phone reported.';

create index if not exists enforcement_decisions_device_time_idx
  on public.enforcement_decisions (device_id, decided_at desc);
create index if not exists enforcement_decisions_family_time_idx
  on public.enforcement_decisions (family_id, decided_at desc);
create index if not exists enforcement_decisions_expiry_idx
  on public.enforcement_decisions (decided_at);

alter table public.enforcement_decisions enable row level security;

drop policy if exists enforcement_decisions_read on public.enforcement_decisions;
create policy enforcement_decisions_read on public.enforcement_decisions
  for select to authenticated
  using (public.is_family_member(family_id));

-- Readable, never writable from a client: the RPC below is the only writer and it runs as
-- the definer, so a parent cannot decide her own limits.
revoke all on public.enforcement_decisions from anon, authenticated;
grant select on public.enforcement_decisions to authenticated;

-- ---------------------------------------------------------------------------
-- The phone reports a batch
-- ---------------------------------------------------------------------------
create or replace function public.rpc_report_enforcement_decisions_v1(p_rows jsonb)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_row jsonb;
  v_outcome text;
  v_reason text;
  v_rule text;
  v_source text;
  v_meta jsonb;
  v_count int;
  v_accepted int := 0;
  v_rejected int := 0;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if jsonb_typeof(p_rows) is distinct from 'array' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'rows must be an array';
  end if;

  v_count := jsonb_array_length(p_rows);
  if v_count = 0 then
    return jsonb_build_object('accepted', 0, 'rejected', 0);
  end if;
  if v_count > 50 then
    raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE',
      detail = 'max 50 decisions per batch';
  end if;

  select family_id into v_family from public.devices d where d.id = v_device;

  for v_row in select value from jsonb_array_elements(p_rows) loop
    if jsonb_typeof(v_row) is distinct from 'object' then
      v_rejected := v_rejected + 1;
      continue;
    end if;

    v_outcome := v_row ->> 'outcome';
    if v_outcome is null or v_outcome not in ('allowed', 'blocked', 'degraded') then
      v_rejected := v_rejected + 1;
      continue;
    end if;

    v_reason := nullif(v_row ->> 'reason_code', '');
    if v_reason is null or v_reason !~ '^.{1,64}$' then
      -- An outcome with no reason is the thing this table exists to prevent, so the row
      -- is refused rather than stored without one.
      v_rejected := v_rejected + 1;
      continue;
    end if;

    v_rule := nullif(v_row ->> 'rule_id', '');
    if v_rule is not null and v_rule !~ '^.{1,120}$' then
      v_rejected := v_rejected + 1;
      continue;
    end if;

    v_source := coalesce(nullif(v_row ->> 'source', ''), 'device');
    if v_source not in ('device', 'server') then
      v_rejected := v_rejected + 1;
      continue;
    end if;

    v_meta := coalesce(v_row -> 'metadata', '{}'::jsonb);
    if jsonb_typeof(v_meta) is distinct from 'object' or octet_length(v_meta::text) > 512 then
      v_rejected := v_rejected + 1;
      continue;
    end if;

    insert into public.enforcement_decisions (
      family_id, device_id, outcome, rule_id, reason_code, source, metadata)
    values (
      v_family, v_device, v_outcome, v_rule, v_reason, v_source, v_meta);
    v_accepted := v_accepted + 1;
  end loop;

  return jsonb_build_object('accepted', v_accepted, 'rejected', v_rejected);
end;
$$;

revoke all on function public.rpc_report_enforcement_decisions_v1(jsonb) from public, anon;
grant execute on function public.rpc_report_enforcement_decisions_v1(jsonb) to authenticated;
