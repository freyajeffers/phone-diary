-- R3-07: hardware identity classification and dual-accept proof metadata.
begin;
create extension if not exists pgtap with schema extensions;
select extensions.plan(8);
select extensions.ok(
  exists (select 1 from information_schema.columns where table_schema='public' and table_name='devices' and column_name='device_key_algorithm'),
  'devices records the key algorithm'
);
select extensions.ok(
  exists (select 1 from information_schema.columns where table_schema='public' and table_name='device_sync_proofs' and column_name='proof_algorithm'),
  'proofs record the key algorithm'
);
select extensions.ok(
  exists (select 1 from pg_trigger where tgname='devices_r3_07_key_algorithm'),
  'device enrollment classifies new public keys'
);
select extensions.ok(
  exists (select 1 from pg_trigger where tgname='device_sync_proofs_r3_07_algorithm'),
  'proof insertion binds the registered algorithm'
);
select extensions.ok(
  (select convalidated from pg_constraint where conname='devices_device_key_algorithm_check'),
  'device algorithms are closed vocabulary'
);
select extensions.ok(
  (select convalidated from pg_constraint where conname='device_sync_proofs_proof_algorithm_check'),
  'proof algorithms are closed vocabulary'
);
select extensions.ok(
  (select pg_get_functiondef('public.pd_r3_07_key_algorithm()'::regprocedure) like '%ECDSA-P256%'),
  'P-256 classification is present'
);
select extensions.ok(
  (select pg_get_functiondef('public.pd_r3_07_proof_algorithm()'::regprocedure) like '%device_key_algorithm%'),
  'proof classification reads the registered device'
);
rollback;
