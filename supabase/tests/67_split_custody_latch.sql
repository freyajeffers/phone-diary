-- 67 — split custody: one latch, one way, and one question the portal can ask
-- pgTAP: run with `supabase test db`
--
-- `R6-04` asks that adding a passkey be gated on `K_parent` once a household has latched
-- into split custody. The portal-side gate is only as good as the fact it reads, so the fact
-- is a column with a one-way trigger and one reader. These assertions pin:
--
--   1. the column exists, is not null, and starts false;
--   2. unlatching raises — the attack ("take the parent's key out of the equation, then add
--      mine") is a `true -> false` update, and nothing else;
--   3. the guard fires even under `session_replication_role = replica`, because a replica
--      applying an update is still an update;
--   4. `rpc_account_custody_v1()` answers about the caller's own live memberships only —
--      a lapsed adult and a stranger both get `false`, and nobody can ask about a household
--      they are not in;
--   5. execute is granted to `authenticated` and not to `public`.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.no_plan();

-- ---------------------------------------------------------------------------
-- Fixtures: one latched household, one open household, an adult in each, an adult whose
-- membership has lapsed, and somebody with no household at all.
-- ---------------------------------------------------------------------------
insert into auth.users (id, email) values
  ('b1000000-0000-0000-0000-000000000001', 'latched-owner@example.test'),
  ('b1000000-0000-0000-0000-000000000002', 'open-owner@example.test'),
  ('b1000000-0000-0000-0000-000000000003', 'lapsed@example.test'),
  ('b1000000-0000-0000-0000-000000000004', 'stranger@example.test');

insert into public.users (id, display_name) values
  ('b1000000-0000-0000-0000-000000000001', 'Lat Latch'),
  ('b1000000-0000-0000-0000-000000000002', 'Opal Open'),
  ('b1000000-0000-0000-0000-000000000003', 'Lee Lapsed'),
  ('b1000000-0000-0000-0000-000000000004', 'Sam Stranger');

insert into public.families (id, name, created_by) values
  ('b2000000-0000-0000-0000-000000000001', 'Latched household',
   'b1000000-0000-0000-0000-000000000001'),
  ('b2000000-0000-0000-0000-000000000002', 'Open household',
   'b1000000-0000-0000-0000-000000000002');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('b2000000-0000-0000-0000-000000000001', 'b1000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('b2000000-0000-0000-0000-000000000002', 'b1000000-0000-0000-0000-000000000002', 'owner', 'active'),
  -- In the latched household until an hour ago: not "in" it for this question either.
  ('b2000000-0000-0000-0000-000000000001', 'b1000000-0000-0000-0000-000000000003', 'viewer', 'active');

update public.family_memberships
   set expires_at = now() - interval '1 hour'
 where family_id = 'b2000000-0000-0000-0000-000000000001'
   and user_id = 'b1000000-0000-0000-0000-000000000003';

-- ---------------------------------------------------------------------------
-- 1. The column
-- ---------------------------------------------------------------------------
select extensions.has_column('public', 'families', 'split_custody_latched',
  'families carries the split-custody latch');

select extensions.is(
  (select is_nullable from information_schema.columns
    where table_schema = 'public' and table_name = 'families'
      and column_name = 'split_custody_latched'),
  'NO',
  'the latch is not nullable: null would be a third state nobody decided');

select extensions.is(
  (select column_default from information_schema.columns
    where table_schema = 'public' and table_name = 'families'
      and column_name = 'split_custody_latched'),
  'false',
  'a household starts unlatched');

select extensions.is(
  (select count(*)::integer from public.families where split_custody_latched),
  0,
  'no fixture household is latched yet');

-- ---------------------------------------------------------------------------
-- 2. One way
-- ---------------------------------------------------------------------------
select extensions.is(
  (select tgenabled from pg_trigger
    where tgname = 'families_latch_one_way'
      and tgrelid = 'public.families'::regclass),
  'A',
  'the latch guard is ENABLE ALWAYS, so a replica applying an update cannot un-latch');

update public.families
   set split_custody_latched = true
 where id = 'b2000000-0000-0000-0000-000000000001';

select extensions.ok(
  (select split_custody_latched from public.families
    where id = 'b2000000-0000-0000-0000-000000000001'),
  'a household can latch');

-- Re-sending the same value is not an unlatch: idempotent set, which a replayed ceremony
-- needs.
select extensions.lives_ok(
  $$ update public.families set split_custody_latched = true
      where id = 'b2000000-0000-0000-0000-000000000001' $$,
  'latching again is allowed');

select extensions.throws_ok(
  $$ update public.families set split_custody_latched = false
      where id = 'b2000000-0000-0000-0000-000000000001' $$,
  'PT403', 'FORBIDDEN',
  'unlatching raises');

select extensions.ok(
  (select split_custody_latched from public.families
    where id = 'b2000000-0000-0000-0000-000000000001'),
  'and the refused update left the latch on');

-- The same update with replication role forced to replica: the guard is ALWAYS, not ORIGIN.
set local session_replication_role = replica;
select extensions.throws_ok(
  $$ update public.families set split_custody_latched = false
      where id = 'b2000000-0000-0000-0000-000000000001' $$,
  'PT403', 'FORBIDDEN',
  'a replica cannot un-latch either');
reset session_replication_role;

-- ---------------------------------------------------------------------------
-- 3. The reader
-- ---------------------------------------------------------------------------
select extensions.has_function('public', 'rpc_account_custody_v1',
  'the portal has one question to ask');

select extensions.ok(
  not has_function_privilege('public', 'public.rpc_account_custody_v1()', 'execute'),
  'public cannot execute it');

select extensions.ok(
  has_function_privilege('authenticated', 'public.rpc_account_custody_v1()', 'execute'),
  'authenticated can');

-- The adult in the latched household sees the latch.
set local role authenticated;
set local request.jwt.claims = '{"sub":"b1000000-0000-0000-0000-000000000001","role":"authenticated"}';
select extensions.is(
  public.rpc_account_custody_v1() ->> 'latched',
  'true',
  'a member of a latched household is told it is latched');
reset role;

-- The adult in the open household is not affected by her neighbour's latch.
set local role authenticated;
set local request.jwt.claims = '{"sub":"b1000000-0000-0000-0000-000000000002","role":"authenticated"}';
select extensions.is(
  public.rpc_account_custody_v1() ->> 'latched',
  'false',
  'another household''s latch does not reach this one');
reset role;

-- The lapsed adult is not "in" the household for this question.
set local role authenticated;
set local request.jwt.claims = '{"sub":"b1000000-0000-0000-0000-000000000003","role":"authenticated"}';
select extensions.is(
  public.rpc_account_custody_v1() ->> 'latched',
  'false',
  'a lapsed membership does not inherit the latch');
reset role;

-- Somebody with no household at all.
set local role authenticated;
set local request.jwt.claims = '{"sub":"b1000000-0000-0000-0000-000000000004","role":"authenticated"}';
select extensions.is(
  public.rpc_account_custody_v1() ->> 'latched',
  'false',
  'an account in no household is unlatched, not refused');
reset role;

-- And the function takes no argument, so there is no family to ask about: one household
-- cannot be interrogated by a member of another.
select extensions.is(
  (select count(*)::integer
     from pg_proc
    where proname = 'rpc_account_custody_v1'
      and pronamespace = 'public'::regnamespace
      and pronargs = 0),
  1,
  'the reader takes no family id');

select * from extensions.finish();
rollback;
