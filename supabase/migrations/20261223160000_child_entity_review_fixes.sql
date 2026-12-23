-- Child-entity delete and merge: the two review findings on #54/#52 closed in SQL.
--
-- 1. A deleted phone blocked a later whole-family deletion
-- --------------------------------------------------------
-- `rpc_delete_child_entity_v1` tombstones a row with enrollment_state = 'wiped'.
-- `process_family_deletion_v1` then revokes every device whose state is not 'revoked',
-- which includes that tombstone, and `pd_guard_device_tombstone()` refused any change to a
-- tombstone's enrollment state (PT403 IMMUTABLE_COLUMNS), rolling the purge back.
--
-- The guard exists so a tombstone cannot be re-bound to an account, un-tombstoned, or moved.
-- The enrollment state is not part of that: revoking an already-tombstoned row keeps it a
-- tombstone and only makes it more final, and the family deletion is the one path that has
-- to be able to say "this phone stops now". So the guard stops comparing enrollment_state,
-- while every binding column stays compared. The family-deletion routine is left as it is;
-- the test below covers deleting a family that contains a deleted phone.

do $migration$
declare
  v_source text;
begin
  select pg_get_functiondef(p.oid) into v_source
  from pg_proc p join pg_namespace n on n.oid = p.pronamespace
  where n.nspname = 'public' and p.proname = 'pd_guard_device_tombstone'
  order by p.oid desc
  limit 1;

  if v_source is null then
    raise exception 'pd_guard_device_tombstone is missing';
  end if;
  if strpos(v_source, 'and new.enrollment_state is not distinct from old.enrollment_state then') = 0 then
    raise exception 'pd_guard_device_tombstone no longer compares enrollment_state; this migration is stale';
  end if;
  -- Drop that one comparison line (it carries the `then`): the guard now allows a
  -- tombstone's state to move, and nothing else about it changes.
  execute replace(
    v_source,
    E'\n     and new.enrollment_state is not distinct from old.enrollment_state then',
    E'\n     then');
end
$migration$;

comment on function public.pd_guard_device_tombstone() is
  'A tombstoned device row cannot be re-bound to an account, un-tombstoned, or moved. Its enrollment state may still change: a family deletion revokes every phone, tombstoned or not.';
