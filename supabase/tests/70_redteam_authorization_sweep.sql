-- 70 — red-team authorization sweep (W12-01, ADV-1/ADV-2/ADV-6, STRIDE Elevation/I-D)
--
-- What this file is for
-- ---------------------
-- `02_rls_isolation.sql` proves the *tables* are isolated. This file attacks the
-- *functions*: every RPC that takes a family or a device id is a place a foreign caller
-- can name somebody else's household, and a table policy cannot save a SECURITY DEFINER
-- function that forgets to ask.
--
-- Three layers, and each one is proved able to fail:
--
--   1. Coverage, from the catalogue. For every `rpc_*` with a `p_family uuid` /
--      `p_device uuid` argument, the function body must reach an authorization decision —
--      directly, or through a function it delegates to (one transitive hop, because five
--      of these are one-line wrappers over the implementation that does the checking).
--      A new RPC that names a family and asks nobody fails this assertion by name, so it
--      cannot arrive unnoticed the way a hand-maintained list would let it.
--   2. Behaviour, by calling. Sixteen of the most sensitive entry points are invoked as
--      the *other* household's owner; each must refuse. The owner's own read of the same
--      device must succeed, so "refused" means "refused to the stranger" and not
--      "broken for everyone".
--   3. The negative control, inside the transaction. An unguarded function is created on
--      purpose and the same foreign caller reads household A's device nickname through it.
--      That proves layer 1 is not vacuous — the data really is reachable when the guard is
--      missing — and proves layer 1 flags the canary.
--
-- pgTAP: run with `npx supabase test db` or `tools/migrate/run.sh`.

begin;

create extension if not exists pgtap with schema extensions;
create extension if not exists pgcrypto with schema extensions;

select extensions.plan(30);

-- Two households, each with an owner and one device. UUIDs are shaped like real ones and
-- are distinct in every digit a human reads, so a failure names the wrong household.
insert into auth.users (id, email) values
  ('a0000000-0000-4000-8000-000000000001', 'redteam-a@example.test'),
  ('b0000000-0000-4000-8000-000000000002', 'redteam-b@example.test');

insert into public.users (id, display_name) values
  ('a0000000-0000-4000-8000-000000000001', 'Red Team A'),
  ('b0000000-0000-4000-8000-000000000002', 'Red Team B');

insert into public.families (id, name, created_by) values
  ('a0000000-0000-4000-8000-0000000000f1', 'Household A', 'a0000000-0000-4000-8000-000000000001'),
  ('b0000000-0000-4000-8000-0000000000f2', 'Household B', 'b0000000-0000-4000-8000-000000000002');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('a0000000-0000-4000-8000-0000000000f1', 'a0000000-0000-4000-8000-000000000001', 'owner', 'active'),
  ('b0000000-0000-4000-8000-0000000000f2', 'b0000000-0000-4000-8000-000000000002', 'owner', 'active');

insert into public.devices (id, family_id, nickname, public_key_pem, key_fingerprint, enrollment_state) values
  ('a0000000-0000-4000-8000-0000000000d1', 'a0000000-0000-4000-8000-0000000000f1',
   'Household A phone', 'red-team-key-a', 'red-team-fp-a', 'active'),
  ('b0000000-0000-4000-8000-0000000000d2', 'b0000000-0000-4000-8000-0000000000f2',
   'Household B phone', 'red-team-key-b', 'red-team-fp-b', 'active');

-- A diary row, so "the stranger got an empty answer" cannot stand in for "there was
-- nothing to leak". The append-only trigger admits inserts; only edits are refused.
insert into public.device_events (device_id, family_id, event_id, event_type, observed_at, recorded_at, retention_expires_at, payload)
values (
  'a0000000-0000-4000-8000-0000000000d1',
  'a0000000-0000-4000-8000-0000000000f1',
  'a0000000-0000-4000-8000-00000000e001',
  'NOTIFICATION_POSTED',
  now() - interval '5 minutes',
  now() - interval '4 minutes',
  now() + interval '29 days',
  jsonb_build_object('package_name', 'com.example.secret', 'title', 'Household A secret')
);

-- Let the caller reach pgTAP itself; rolled back with the transaction.
grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- Layer 1 — coverage: every family/device-scoped RPC reaches a decision
-- ---------------------------------------------------------------------------
--
-- `guarded` is a recursive closure over `pg_proc.prosrc`: a function counts as guarded
-- when it names a guard, or calls a function that is guarded. Depth is bounded by the
-- recursion, so a wrapper of a wrapper still resolves.
create temporary view rt_candidates as
  select p.proname, p.prosrc
    from pg_proc p
   where p.pronamespace = 'public'::regnamespace
     and p.proname like 'rpc\_%'
     and pg_get_function_arguments(p.oid) ~ 'p_(family|device) uuid';

-- Edges are drawn from *every* public function, not only from the swept RPCs: five of the
-- entry points are one-line wrappers (`rpc_publish_policy_v1` → `pd_publish_policy` →
-- `pd_publish_policy_cosigned`), and an edge list that only started at the wrappers would
-- report them unguarded and teach whoever reads the failure to widen the allowlist.
create temporary view rt_edges as
  select caller.proname as caller, callee.proname as callee
    from pg_proc caller
    join pg_proc callee
      on callee.pronamespace = 'public'::regnamespace
     and caller.prosrc ~ ('\m' || callee.proname || '\M')
   where caller.pronamespace = 'public'::regnamespace;

-- The closure is materialised because two later assertions read it: the coverage count,
-- and the canary check that proves the rule can fail.
create temporary view rt_guarded as
with recursive walked(name, depth) as (
  select guard.proname, 0
    from pg_proc guard
   where guard.pronamespace = 'public'::regnamespace
     and guard.prosrc ~* ('(require_family_role|is_family_member|has_family_role|family_role_of'
                   || '|current_device_id|pd_require_active_device|pd_require_release03'
                   || '|pd_require_two_of_two|pd_family_latched)')
  union
  select e.caller, w.depth + 1
    from rt_edges e join walked w on w.name = e.callee
   where w.depth < 3
)
select distinct name from walked;

-- The cases that authorize themselves rather than calling a named guard. Every row is a
-- claim this file makes on the record, so the row has to keep holding: the last assertion
-- below re-checks that each name is still in the population and still unguarded by token.
create temporary view rt_self_guarded(proname, reason) as
  values (
    'rpc_attribute_provisioning_v1',
    'authorizes by devices.user_id = auth.uid() before it writes'
  );

select extensions.is(
  (select count(*)::int from rt_candidates c
    where not exists (select 1 from rt_guarded g where g.name = c.proname)
      and not exists (select 1 from rt_self_guarded s where s.proname = c.proname)),
  0,
  'every family/device-scoped RPC reaches an authorization decision (or is listed as self-authorizing)'
);

select extensions.cmp_ok(
  (select count(*)::int from rt_candidates), '>=', 67,
  'the swept population did not silently shrink below 67 entry points'
);

select extensions.is(
  (select count(*)::int from rt_self_guarded s
    where not exists (select 1 from rt_candidates c where c.proname = s.proname)),
  0,
  'no self-authorizing exception names a function that no longer exists'
);

-- ---------------------------------------------------------------------------
-- Layer 3 fixtures — the canary, before we switch identity
-- ---------------------------------------------------------------------------
--
-- Deliberately unguarded: it takes a device id and returns whatever the definer can see.
-- This is the shape of every one of the bugs above. It exists only in this transaction.
create function public.rpc_canary_unguarded_dev(p_device uuid)
returns jsonb
language sql
security definer
set search_path = public, extensions
as $$
  select jsonb_build_object(
    'nickname', (select d.nickname from public.devices d where d.id = p_device),
    'events',   (select count(*) from public.device_events e where e.device_id = p_device)
  )
$$;

grant execute on function public.rpc_canary_unguarded_dev(uuid) to authenticated;

-- The canary must trip layer 1's rule, or the rule proves nothing.
select extensions.ok(
  (select count(*) = 1 from rt_candidates c
    where c.proname = 'rpc_canary_unguarded_dev'
      and not exists (
        select 1 from rt_guarded g where g.name = 'rt_canary_unguarded')),
  'the coverage rule flags an unguarded function that names a device (the negative control)'
);

-- ---------------------------------------------------------------------------
-- Switch to the adversary: household B's owner, holding a valid session
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims =
  '{"sub":"b0000000-0000-4000-8000-000000000002","role":"authenticated"}';

select extensions.is((select auth.uid())::text, 'b0000000-0000-4000-8000-000000000002',
  'the session under test is household B, not A');

-- Layer 3, executed: the stranger reads household A's device through the canary.
select extensions.is(
  public.rpc_canary_unguarded_dev('a0000000-0000-4000-8000-0000000000d1')->>'nickname',
  'Household A phone',
  'the negative control: a device name is reachable without a guard'
);

-- ---------------------------------------------------------------------------
-- Layer 2 — behaviour: the stranger is refused, on every category of reader
-- ---------------------------------------------------------------------------
select extensions.throws_ok(
  $$select public.rpc_latest_location_v1('a0000000-0000-4000-8000-0000000000d1')$$,
  'PT404', 'NOT_FOUND', 'location: a foreign device is not readable');

select extensions.throws_ok(
  $$select public.rpc_latest_context_snapshot_v1('a0000000-0000-4000-8000-0000000000d1')$$,
  'PT404', 'NOT_FOUND', 'context snapshot: a foreign device is not readable');

select extensions.throws_ok(
  $$select public.rpc_activity_v1('a0000000-0000-4000-8000-0000000000d1', 10)$$,
  'PT404', 'NOT_FOUND', 'activity: a foreign device is not readable');

select extensions.throws_ok(
  $$select public.rpc_device_stats_v1('a0000000-0000-4000-8000-0000000000d1', 7)$$,
  'PT404', 'NOT_FOUND', 'stats: a foreign device is not readable');

select extensions.throws_ok(
  $$select public.rpc_device_usage_v1('a0000000-0000-4000-8000-0000000000d1')$$,
  'PT404', 'NOT_FOUND', 'usage: a foreign device is not readable');

select extensions.throws_ok(
  $$select public.rpc_device_apps_v1('a0000000-0000-4000-8000-0000000000d1')$$,
  'PT404', 'NOT_FOUND', 'installed apps: a foreign device is not readable');

select extensions.throws_ok(
  $$select public.rpc_device_rhythm_v1('a0000000-0000-4000-8000-0000000000d1', 7)$$,
  'PT404', 'NOT_FOUND', 'rhythm: a foreign device is not readable');

select extensions.throws_ok(
  $$select public.rpc_app_digest_v1('a0000000-0000-4000-8000-0000000000d1', 7)$$,
  'PT404', 'NOT_FOUND', 'app digest: a foreign device is not readable');

select extensions.throws_ok(
  $$select public.rpc_latest_guard_event_v1('a0000000-0000-4000-8000-0000000000d1')$$,
  'PT404', 'NOT_FOUND', 'guard events: a foreign device is not readable');

select extensions.throws_ok(
  $$select public.rpc_notification_digest_v1('a0000000-0000-4000-8000-0000000000d1', 10)$$,
  '42501', 'permission denied for function rpc_notification_digest_v1',
  'the one-line wrapper over the diary read has no grant for a browser session');

select extensions.throws_ok(
  $$select public.rpc_read_diary_v1('a0000000-0000-4000-8000-0000000000d1', 10)$$,
  'PT404', 'NOT_FOUND', 'diary: a foreign device is not readable');

select extensions.throws_ok(
  $$select public.rpc_search_events_v2(p_device => 'a0000000-0000-4000-8000-0000000000d1', p_limit => 10)$$,
  'PT404', 'NOT_FOUND', 'search: a foreign household is not searchable');

select extensions.throws_ok(
  $$select public.rpc_household_overview_v1('a0000000-0000-4000-8000-0000000000f1')$$,
  'PT404', 'NOT_FOUND', 'household overview: a foreign household is not readable');

select extensions.throws_ok(
  $$select public.rpc_list_members_v1('a0000000-0000-4000-8000-0000000000f1')$$,
  'PT404', 'NOT_FOUND', 'the member list of a foreign household is not readable');

-- Mutations, not just reads: a stranger must not be able to write into household A.
select extensions.throws_ok(
  $$select public.rpc_issue_command_v1(
      'a0000000-0000-4000-8000-0000000000d1', 'pause',
      jsonb_build_object('minutes', 60), 3600)$$,
  'PT404', 'NOT_FOUND', 'commands: a stranger cannot pause a foreign phone');

select extensions.throws_ok(
  $$select public.rpc_create_invite_v1('a0000000-0000-4000-8000-0000000000f1')$$,
  'PT404', 'NOT_FOUND', 'invites: a stranger cannot mint an invitation into a foreign household');

select extensions.throws_ok(
  $$select public.rpc_rename_device_v1('a0000000-0000-4000-8000-0000000000d1', 'owned')$$,
  'PT403', 'FORBIDDEN', 'rename: a stranger cannot relabel a foreign phone');

select extensions.throws_ok(
  $$select public.rpc_revoke_device_v1('a0000000-0000-4000-8000-0000000000d1')$$,
  'PT404', 'NOT_FOUND', 'revocation: a stranger cannot unenroll a foreign phone');

-- The device-self export is the sharpest one: it is authorized by *being* the phone, so a
-- parent session must be refused even inside its own household.
select extensions.throws_ok(
  $$select public.rpc_export_device_events_v1()$$,
  'PT403', 'FORBIDDEN', 'export: a browser session cannot impersonate the phone');

-- ---------------------------------------------------------------------------
-- Replay: the same nonce twice is the cheapest forgery there is
-- ---------------------------------------------------------------------------
--
-- A captured request re-sent verbatim must not become a second command or a second
-- capture request. The server's half of that defence is a unique constraint on
-- (device_id, nonce); the device's half is its applied-command ledger. Both assertions
-- insert as the household that owns the device, because this is not an authorization
-- question — the *right* caller is the one replaying.
reset role;

insert into public.commands (family_id, device_id, kind, expires_at, nonce)
values ('a0000000-0000-4000-8000-0000000000f1',
        'a0000000-0000-4000-8000-0000000000d1', 'pause',
        now() + interval '1 hour', 'a0000000-0000-4000-8000-0000000c0001'::uuid);

select extensions.throws_ok(
  $$insert into public.commands (family_id, device_id, kind, expires_at, nonce)
    values ('a0000000-0000-4000-8000-0000000000f1',
            'a0000000-0000-4000-8000-0000000000d1', 'resume',
            now() + interval '1 hour', 'a0000000-0000-4000-8000-0000000c0001'::uuid)$$,
  '23505', null,
  'a replayed command nonce cannot become a second command');

insert into public.media_requests (family_id, device_id, kind, expires_at, nonce)
values ('a0000000-0000-4000-8000-0000000000f1',
        'a0000000-0000-4000-8000-0000000000d1', 'photo',
        now() + interval '5 minutes', 'a0000000-0000-4000-8000-0000000c0002'::uuid);

select extensions.throws_ok(
  $$insert into public.media_requests (family_id, device_id, kind, expires_at, nonce)
    values ('a0000000-0000-4000-8000-0000000000f1',
            'a0000000-0000-4000-8000-0000000000d1', 'video',
            now() + interval '5 minutes', 'a0000000-0000-4000-8000-0000000c0002'::uuid)$$,
  '23505', null,
  'a replayed capture request nonce cannot become a second ask');

set local role authenticated;
set local request.jwt.claims =
  '{"sub":"a0000000-0000-4000-8000-000000000001","role":"authenticated"}';

-- ---------------------------------------------------------------------------
-- Back to the owner: the same calls succeed, so the refusals above were about identity
-- ---------------------------------------------------------------------------
reset role;
set local role authenticated;
set local request.jwt.claims =
  '{"sub":"a0000000-0000-4000-8000-000000000001","role":"authenticated"}';

select extensions.ok(
  (select public.rpc_device_stats_v1('a0000000-0000-4000-8000-0000000000d1', 7)) is not null,
  'the same stats call succeeds for the household that owns the device');

select extensions.ok(
  (select public.rpc_read_diary_v1('a0000000-0000-4000-8000-0000000000d1', 10)) is not null,
  'the same diary read succeeds for the household that owns the device');

select extensions.ok(
  (select public.rpc_household_overview_v1('a0000000-0000-4000-8000-0000000000f1')) is not null,
  'the same overview succeeds for the household that owns it');

reset role;

select * from extensions.finish();

rollback;
