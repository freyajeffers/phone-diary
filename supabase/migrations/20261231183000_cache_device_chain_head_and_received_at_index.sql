-- Cache the per-device hash-chain head on `public.devices` and add a narrow
-- `(device_id, received_at DESC)` index on `public.device_events`.
--
-- Why
-- ---
-- 1. `chain_device_events()` previously scanned `public.device_events` on every
--    inserted row (`ORDER BY received_at DESC, event_id DESC LIMIT 1`) without
--    an index on `received_at`, triggering quadratic heap reads under the
--    `FOR NO KEY UPDATE` lock held on `public.devices` during `rpc_sync_v1()`.
-- 2. `ingest_events_for_device()` counts rows received in the last hour
--    (`WHERE device_id = p_device AND received_at > now() - interval '1 hour'`)
--    against the 2,000-event hourly budget; without an index on
--    `(device_id, received_at)`, every batch scanned all retained rows for the
--    device.
--
-- Design under the 500 MB free-tier storage ceiling
-- -------------------------------------------------
-- * `public.devices.last_entry_hash` caches the latest `entry_hash` per device
--   so `chain_device_events()` performs an O(1) primary-key lookup instead of
--   scanning `public.device_events`.
-- * `last_entry_hash` is nullable (expand-only; obeys EC004) and automatically
--   excluded from `authenticated` `SELECT` because
--   `20261226002000_column_level_select_hardening.sql` pins an explicit column
--   grant list on `public.devices`.
-- * `device_events_device_received_idx` covers only `(device_id, received_at DESC)`,
--   omitting `event_id` and `entry_hash` to minimize index bytes per device.
-- * To eliminate per-row write amplification on `public.devices` (which would
--   otherwise generate up to 500 dead tuples per full batch), `chain_device_events()`
--   tracks the in-flight head in a transaction-local GUC during the statement and
--   `device_events_chain_flush` (`AFTER INSERT FOR EACH STATEMENT`) writes
--   `public.devices.last_entry_hash` once per device per statement, clearing the
--   GUC afterward. `public.devices` also sets `fillfactor = 80` and tighter
--   autovacuum thresholds for HOT-update headroom.
-- * `chain_device_events()` preserves `SECURITY DEFINER`,
--   `SET search_path = pg_catalog, public`, `ENABLE ALWAYS` trigger mode,
--   trigger name ordering (`device_events_apply_consent` before
--   `device_events_chain`), and `service_role`-only `EXECUTE` grants.

-- 1. Add nullable chain-head cache column on public.devices
alter table public.devices
  add column if not exists last_entry_hash text;

comment on column public.devices.last_entry_hash is
  'Cached latest device_events.entry_hash for O(1) hash-chain linking in '
  'chain_device_events(). Private internal column: excluded from authenticated '
  'column-level SELECT grants.';

-- Tune HOT update headroom and autovacuum on public.devices so statement-level
-- last_entry_hash updates avoid index bloat and reclaim dead tuples promptly.
alter table public.devices set (
  fillfactor = 80,
  autovacuum_vacuum_scale_factor = 0.05,
  autovacuum_vacuum_threshold = 50
);

-- 2. Narrow B-tree index for the 1-hour event budget count in ingest_events_for_device()
create index if not exists device_events_device_received_idx
  on public.device_events (device_id, received_at desc);

-- 3. Backfill last_entry_hash from the latest retained event per device
update public.devices d
set last_entry_hash = latest.entry_hash
from (
  select distinct on (device_id)
    device_id,
    entry_hash
  from public.device_events
  order by device_id, received_at desc, event_id desc
) latest
where d.id = latest.device_id
  and d.last_entry_hash is distinct from latest.entry_hash;

-- 4. Update chain_device_events() to read public.devices.last_entry_hash by PK
--    and track the in-statement chain head in a transaction-local GUC so each
--    batch writes public.devices once per device instead of once per row.
create or replace function public.chain_device_events()
returns trigger
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
  v_key text;
  v_prev text;
  v_is_duplicate boolean;
begin
  -- BEFORE INSERT triggers fire before ON CONFLICT (device_id, event_id) DO NOTHING
  -- discards duplicate retries. Probe the unique index (device_id, event_id) first
  -- so a duplicate never advances the chain head.
  select exists (
    select 1
    from public.device_events
    where device_id = new.device_id
      and event_id = new.event_id
  ) into v_is_duplicate;

  v_key := 'pd_chain_head.d_' || replace(new.device_id::text, '-', '_');
  v_prev := nullif(current_setting(v_key, true), '');

  if v_prev is null then
    select last_entry_hash into v_prev
    from public.devices
    where id = new.device_id;
  end if;

  v_prev := coalesce(v_prev, repeat('0', 64));
  new.prev_hash := v_prev;
  new.entry_hash := encode(
    extensions.digest(v_prev || '|' || new.event_id::text || '|' || new.payload::text, 'sha256'),
    'hex');

  if not v_is_duplicate then
    perform set_config(v_key, new.entry_hash, true);
  end if;

  return new;
end;
$$;

revoke all on function public.chain_device_events() from public, anon, authenticated;
grant execute on function public.chain_device_events() to service_role;

-- 5. Flush cached chain heads to public.devices once per device per INSERT
--    statement (only for devices that actually had non-duplicate rows inserted).
create or replace function public.pd_flush_device_chain_heads()
returns trigger
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
  r record;
  v_key text;
  v_head text;
begin
  for r in
    select distinct device_id
    from inserted_rows
  loop
    v_key := 'pd_chain_head.d_' || replace(r.device_id::text, '-', '_');
    v_head := nullif(current_setting(v_key, true), '');

    if v_head is not null then
      update public.devices
      set last_entry_hash = v_head
      where id = r.device_id
        and last_entry_hash is distinct from v_head;

      perform set_config(v_key, '', true);
    end if;
  end loop;

  return null;
end;
$$;

revoke all on function public.pd_flush_device_chain_heads() from public, anon, authenticated;
grant execute on function public.pd_flush_device_chain_heads() to service_role;

drop trigger if exists device_events_chain_flush on public.device_events;
create trigger device_events_chain_flush
  after insert on public.device_events
  referencing new table as inserted_rows
  for each statement execute function public.pd_flush_device_chain_heads();

alter table public.device_events enable always trigger device_events_chain_flush;
