-- 75 — R5-04: the rate limit the signing RPCs answer with.
-- pgTAP: run with `npx supabase test db`
--
-- An edge function holds no memory shared between isolates, so the only place a signing
-- request can be counted is the database. The counter is one row per (bucket, window) and the
-- refusal is PT429 RATE_LIMITED, the shape `contract.js` already maps.
begin;

create extension if not exists pgtap with schema extensions;

select extensions.plan(10);

select extensions.ok(
  exists (select 1 from information_schema.tables
           where table_schema = 'public' and table_name = 'rpc_rate_limits'),
  'the signing throttle has somewhere to count'
);

select extensions.ok(
  (select relrowsecurity from pg_class where oid = 'public.rpc_rate_limits'::regclass),
  'the counter table is RLS-closed even though no policy exists'
);

select extensions.ok(
  not has_table_privilege('authenticated', 'public.rpc_rate_limits', 'select')
  and not has_table_privilege('anon', 'public.rpc_rate_limits', 'select'),
  'no API role reads the counters directly'
);

select extensions.lives_ok(
  $$select public.pd_rpc_throttle('test-bucket-75', 3, 300)$$,
  'a first request in a window is allowed'
);

select extensions.lives_ok(
  $$select public.pd_rpc_throttle('test-bucket-75', 3, 300)$$,
  'a second request under the limit is allowed'
);

select extensions.is(
  (select hits from public.rpc_rate_limits
    where bucket = 'test-bucket-75' order by window_start desc limit 1),
  2,
  'the window counts what was asked'
);

select extensions.lives_ok(
  $$select public.pd_rpc_throttle('test-bucket-75', 3, 300)$$,
  'the request at the limit is the last one allowed'
);

select extensions.throws_ok(
  $$select public.pd_rpc_throttle('test-bucket-75', 3, 300)$$,
  'PT429',
  'RATE_LIMITED',
  'crossing the window refuses with PT429'
);

select extensions.lives_ok(
  $$select public.pd_rpc_throttle('another-bucket-75', 3, 300)$$,
  'one exhausted bucket does not silence another caller'
);

select extensions.ok(
  (select provolatile = 'v'
     from pg_proc
    where proname = 'rpc_signing_context_v1'
      and pronamespace = 'public'::regnamespace),
  'the signing context is volatile because it now writes a counter'
);

select * from extensions.finish();
rollback;
