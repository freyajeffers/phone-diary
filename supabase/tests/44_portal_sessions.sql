-- 44 — server-side portal sessions: started, touched, revocable, expiring
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(19);

insert into auth.users (id) values
  ('66666666-6666-6666-6666-666666666666'),
  ('77777777-7777-7777-7777-777777777777');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

set local role authenticated;
set local request.jwt.claims = '{"sub":"66666666-6666-6666-6666-666666666666","role":"authenticated"}';

-- ---------------------------------------------------------------------------
-- start, and the window it reports
-- ---------------------------------------------------------------------------
create temp table started as
  select public.rpc_portal_session_start_v1('test-agent/1.0') as j;

select extensions.isnt(
  (select j ->> 'session_id' from started),
  null,
  'signing in creates a session row');

select extensions.ok(
  (select (j ->> 'idle_expires_at')::timestamptz from started) > now(),
  'the idle window is in the future');

-- ---------------------------------------------------------------------------
-- touch: the check every request makes
-- ---------------------------------------------------------------------------
select extensions.is(
  (public.rpc_portal_session_touch_v1((select (j ->> 'session_id')::uuid from started))) ->> 'ok',
  'true',
  'a live session is accepted');

-- The idle window slides, but never past the absolute lifetime.
reset role;
update public.portal_sessions
   set idle_expires_at = now() + interval '10 seconds'
 where id = (select (j ->> 'session_id')::uuid from started);
reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"66666666-6666-6666-6666-666666666666","role":"authenticated"}';

select extensions.ok(
  (select (public.rpc_portal_session_touch_v1((select (j ->> 'session_id')::uuid from started)) ->> 'idle_expires_at')::timestamptz
     from started) > now() + interval '10 minutes',
  'touching slides the idle window forward');

-- ---------------------------------------------------------------------------
-- a session that is not yours
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"77777777-7777-7777-7777-777777777777","role":"authenticated"}';

select extensions.is(
  (public.rpc_portal_session_touch_v1((select (j ->> 'session_id')::uuid from started))) ->> 'reason',
  'not_yours',
  'another account cannot use this session id');

select extensions.is(
  (public.rpc_portal_session_touch_v1('88888888-8888-8888-8888-888888888888')) ->> 'reason',
  'unknown',
  'an unknown session id is refused, not raised');

-- ---------------------------------------------------------------------------
-- sign out: one, and everywhere
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"66666666-6666-6666-6666-666666666666","role":"authenticated"}';

select extensions.is(
  (public.rpc_portal_session_end_v1((select (j ->> 'session_id')::uuid from started))) ->> 'ended',
  '1',
  'signing out revokes the row');

select extensions.is(
  (public.rpc_portal_session_touch_v1((select (j ->> 'session_id')::uuid from started))) ->> 'reason',
  'revoked',
  'a revoked session is refused on its next request — the cookie is inert');

-- Two fresh sessions, then end-all.
create temp table second as select public.rpc_portal_session_start_v1('t1') as j;
create temp table third as select public.rpc_portal_session_start_v1('t2') as j;

select extensions.is(
  (public.rpc_portal_session_end_all_v1()) ->> 'ended',
  '2',
  'sign out everywhere ends every live session');

-- Clients hold no SELECT on portal_sessions (the revoke in the migration is the point),
-- so inspecting the table needs the owner.
reset role;
select extensions.is(
  (select count(*)::int from public.portal_sessions
    where user_id = '66666666-6666-6666-6666-666666666666' and revoked_at is null),
  0,
  'and leaves none live');
set local role authenticated;
set local request.jwt.claims = '{"sub":"66666666-6666-6666-6666-666666666666","role":"authenticated"}';

-- ---------------------------------------------------------------------------
-- sign out other sessions: keep the one in hand
-- ---------------------------------------------------------------------------
-- The row's own form and "sign out everywhere" bracket the ordinary case without
-- covering it: one needs the parent to identify the browser, the other costs the session
-- they are reading the list in. This operation ends the many and keeps the one that asked.
create temp table keeping as select public.rpc_portal_session_start_v1('keep-me') as j;
create temp table losing as select public.rpc_portal_session_start_v1('lose-me') as j;
create temp table also_losing as select public.rpc_portal_session_start_v1('lose-me-too') as j;

select extensions.is(
  (public.rpc_portal_session_end_others_v1((select (j ->> 'session_id')::uuid from keeping))) ->> 'ended',
  '2',
  'sign out other sessions ends exactly the browsers it was not asked to keep');

select extensions.is(
  (public.rpc_portal_session_touch_v1((select (j ->> 'session_id')::uuid from keeping))) ->> 'ok',
  'true',
  '…and leaves the session in hand signed in');

select extensions.is(
  (public.rpc_portal_session_touch_v1((select (j ->> 'session_id')::uuid from losing))) ->> 'reason',
  'revoked',
  '…while the other browser stops on its next request');

select extensions.is(
  (public.rpc_portal_session_touch_v1((select (j ->> 'session_id')::uuid from also_losing))) ->> 'reason',
  'revoked',
  '…and every other browser stops, not only the first one');

-- The keep-this-one argument is a uuid chosen by the caller, so it must not be able to
-- name another account's session: if it could, a stranger would be asking to preserve a
-- session that is not theirs. The caller's own rows are the whole domain of the update.
set local request.jwt.claims = '{"sub":"77777777-7777-7777-7777-777777777777","role":"authenticated"}';
create temp table theirs as select public.rpc_portal_session_start_v1('theirs') as j;

select extensions.is(
  (public.rpc_portal_session_end_others_v1((select (j ->> 'session_id')::uuid from keeping))) ->> 'ended',
  '1',
  'another account''s keep-argument ends only that account''s own rows');

select extensions.is(
  (public.rpc_portal_session_touch_v1((select (j ->> 'session_id')::uuid from theirs))) ->> 'reason',
  'revoked',
  '…so the row it tried to keep is the one that ends');

set local request.jwt.claims = '{"sub":"66666666-6666-6666-6666-666666666666","role":"authenticated"}';

select extensions.is(
  (public.rpc_portal_session_touch_v1((select (j ->> 'session_id')::uuid from keeping))) ->> 'ok',
  'true',
  '…and the session it named is untouched');

-- ---------------------------------------------------------------------------
-- expiry: idle and absolute, both refused with distinct reasons
-- ---------------------------------------------------------------------------
create temp table expiring as select public.rpc_portal_session_start_v1() as j;

reset role;
update public.portal_sessions
   set idle_expires_at = now() - interval '1 minute'
 where id = (select (j ->> 'session_id')::uuid from expiring);
reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"66666666-6666-6666-6666-666666666666","role":"authenticated"}';

select extensions.is(
  (public.rpc_portal_session_touch_v1((select (j ->> 'session_id')::uuid from expiring))) ->> 'reason',
  'idle',
  'an idle session ends even though its tokens are still valid');

create temp table aged as select public.rpc_portal_session_start_v1() as j;

reset role;
update public.portal_sessions
   set absolute_expires_at = now() - interval '1 second'
 where id = (select (j ->> 'session_id')::uuid from aged);
reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"66666666-6666-6666-6666-666666666666","role":"authenticated"}';

select extensions.is(
  (public.rpc_portal_session_touch_v1((select (j ->> 'session_id')::uuid from aged))) ->> 'reason',
  'expired',
  'the absolute lifetime is a ceiling the sliding window cannot pass');

select * from extensions.finish();
rollback;
