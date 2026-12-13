-- Wave S0-2B — the fleet cutover that retires `envelope_version = 1`.
--
-- `sign-policy` stops emitting v1 in this wave. Two facts had to be true before
-- that was safe, and neither of them is a code change:
--
--   1. every *active* phone had to advertise `envelope_v2`. A phone that verifies
--      only v1 refuses v2 bytes and keeps its previous limits — a silent outage
--      for a child, which is the failure R10-05 exists to prevent, so the rollout
--      order is enforced rather than assumed;
--   2. the cutover itself had to be recorded, with the fleet count it was decided
--      on, so "the function emits v2 only" can be tied to a moment and a number
--      instead of to a commit message.
--
-- This file is the gate for (1) and the record for (2):
--
--   * `fleet_envelope_v2_readiness()` answers (1) as data — active devices,
--     how many can verify v2, and the ones that cannot, with the capability
--     state that blocks each;
--   * `rpc_record_envelope_v2_cutover_v1()` refuses to write the record unless
--     that answer is 100%, so the signer cannot be deployed ahead of the fleet
--     without a refusal that names the phones standing in the way;
--   * `fleet_cutover_events` is append-only. A cutover is a historical fact, and
--     an editable one would let a later reader think the gate passed when it did
--     not.
--
-- Both entry points are service-role only on purpose. The answer is a
-- cross-household count — it names devices in other families — so no parent,
-- viewer or phone session may ask for it, and PostgREST exposes neither.
--
-- The fleet is counted by `enrollment_state = 'active'`: a revoked or wiped
-- phone is not waiting for a policy and must not hold the cutover back. An empty
-- fleet is ready by definition; what this gate forbids is an active phone that
-- cannot verify what it would be sent.
--
-- The capability row is the phone's last report, not a live check. A phone that
-- was silently rolled back to an older APK keeps its previous `envelope_v2`
-- report until it syncs again; that is the same staleness every capability
-- consumer in this schema already accepts, and re-reporting on change is what
-- closes it.

-- ---------------------------------------------------------------------------
-- 1. The record
-- ---------------------------------------------------------------------------
create table public.fleet_cutover_events (
  id uuid primary key default gen_random_uuid(),
  -- One row per retired thing. A second cutover of the same name is the same
  -- fact, so it is refused by the unique key rather than stored twice.
  cutover text not null
    check (cutover in ('envelope_v2_only')),
  active_devices integer not null check (active_devices >= 0),
  capable_devices integer not null check (capable_devices >= 0),
  recorded_by text not null check (length(btrim(recorded_by)) between 1 and 200),
  recorded_at timestamptz not null default now(),
  unique (cutover),
  check (capable_devices <= active_devices)
);

comment on table public.fleet_cutover_events is
  'Append-only record of a fleet-wide cutover, with the readiness count it was decided on. Written only by rpc_record_envelope_v2_cutover_v1 after the readiness gate passes.';

create trigger fleet_cutover_events_append_only
  before update or delete on public.fleet_cutover_events
  for each row execute function public.deny_update();

alter table public.fleet_cutover_events enable row level security;

revoke all on public.fleet_cutover_events from public, anon, authenticated;
grant select on public.fleet_cutover_events to service_role;

-- ---------------------------------------------------------------------------
-- 2. The readiness answer
-- ---------------------------------------------------------------------------
create or replace function public.fleet_envelope_v2_readiness()
returns jsonb
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  with active as (
    select
      d.id,
      (
        select c.state
          from public.device_capabilities c
         where c.device_id = d.id
           and c.capability = 'envelope_v2'
      ) as state
      from public.devices d
     where d.enrollment_state = 'active'
  )
  select jsonb_build_object(
    -- An empty fleet is vacuously ready: there is no phone that would refuse
    -- what the signer sends.
    'ready', count(*) filter (where coalesce(state, 'missing') <> 'granted') = 0,
    'active_devices', count(*),
    'capable_devices', count(*) filter (where state = 'granted'),
    -- The phones standing in the way, with the reason each one does. `missing`
    -- is a phone that never reported the capability at all (an older build);
    -- any other value is what the phone itself said.
    'blocked_devices', coalesce(
      jsonb_agg(
        jsonb_build_object('device_id', id, 'state', coalesce(state, 'missing'))
        order by id
      ) filter (where coalesce(state, 'missing') <> 'granted'),
      '[]'::jsonb
    ),
    'generated_at', now()
  )
  from active;
$$;

comment on function public.fleet_envelope_v2_readiness() is
  'Wave S0-2B cutover gate: whether every active enrolled phone advertises envelope_v2, and which ones do not. Service-role only — the answer spans every household.';

revoke all on function public.fleet_envelope_v2_readiness() from public, anon, authenticated;
grant execute on function public.fleet_envelope_v2_readiness() to service_role;

-- ---------------------------------------------------------------------------
-- 3. Refusing to record a cutover the fleet has not earned
-- ---------------------------------------------------------------------------
create or replace function public.rpc_record_envelope_v2_cutover_v1(
  p_actor text
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $$
declare
  v_ready jsonb;
  v_row public.fleet_cutover_events;
  v_blocked integer;
begin
  if p_actor is null or length(btrim(p_actor)) = 0 then
    -- An unattributed cutover is indistinguishable from one nobody approved.
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'recording the cutover needs an actor';
  end if;

  v_ready := public.fleet_envelope_v2_readiness();
  if not coalesce((v_ready ->> 'ready')::boolean, false) then
    v_blocked := (v_ready ->> 'active_devices')::integer - (v_ready ->> 'capable_devices')::integer;
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = format(
        'fleet is not ready: %s of %s active devices cannot verify envelope v2',
        v_blocked, v_ready ->> 'active_devices');
  end if;

  -- The count written is the count the gate just checked. `do nothing` keeps a
  -- repeat call idempotent: the first record is the cutover, and re-running the
  -- gate after the fact must not rewrite history.
  insert into public.fleet_cutover_events (cutover, active_devices, capable_devices, recorded_by)
  values ('envelope_v2_only',
          (v_ready ->> 'active_devices')::integer,
          (v_ready ->> 'capable_devices')::integer,
          btrim(p_actor))
  on conflict (cutover) do nothing;

  select * into v_row from public.fleet_cutover_events where cutover = 'envelope_v2_only';

  return jsonb_build_object(
    'cutover', v_row.cutover,
    'active_devices', v_row.active_devices,
    'capable_devices', v_row.capable_devices,
    'recorded_by', v_row.recorded_by,
    'recorded_at', v_row.recorded_at
  );
end;
$$;

comment on function public.rpc_record_envelope_v2_cutover_v1(text) is
  'Records the Wave S0-2B fleet cutover after proving every active phone advertises envelope_v2. Idempotent; refuses with PT409 CONFLICT_STATE when any active phone cannot verify v2.';

revoke all on function public.rpc_record_envelope_v2_cutover_v1(text)
  from public, anon, authenticated;
grant execute on function public.rpc_record_envelope_v2_cutover_v1(text) to service_role;
