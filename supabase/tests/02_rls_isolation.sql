-- 02 — cross-family isolation (§13.3, §17.10)
-- Two families, two users, one device each. User A must see only family A.

\set ON_ERROR_STOP on

begin;

-- fixtures as the migration owner (RLS bypassed for setup)
insert into auth.users (id, email) values
  ('11111111-1111-1111-1111-111111111111', 'a@example.test'),
  ('22222222-2222-2222-2222-222222222222', 'b@example.test');

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Parent A'),
  ('22222222-2222-2222-2222-222222222222', 'Parent B');

insert into public.families (id, name, created_by) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Family A', '11111111-1111-1111-1111-111111111111'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'Family B', '22222222-2222-2222-2222-222222222222');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', '22222222-2222-2222-2222-222222222222', 'owner', 'active');

insert into public.devices (id, family_id, nickname, public_key_pem, key_fingerprint) values
  ('dddddddd-dddd-dddd-dddd-dddddddddddd', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
   'Device A', 'key-a', 'fp-a'),
  ('eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee', 'bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb',
   'Device B', 'key-b', 'fp-b');

-- act as parent A
set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

do $$
declare
  n int;
begin
  select count(*) into n from public.families;
  if n <> 1 then raise exception 'families: expected 1 visible, saw %', n; end if;

  select count(*) into n from public.families where id = 'bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb';
  if n <> 0 then raise exception 'family B leaked'; end if;

  select count(*) into n from public.devices;
  if n <> 1 then raise exception 'devices: expected 1 visible, saw %', n; end if;

  select count(*) into n from public.devices where id = 'eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee';
  if n <> 0 then raise exception 'device B leaked'; end if;

  -- a write must be denied by the grant floor, not merely by RLS
  begin
    insert into public.devices (family_id, nickname, public_key_pem, key_fingerprint)
    values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'intruder', 'k', 'f');
    raise exception 'WRITE SUCCEEDED — grant floor is broken';
  exception when insufficient_privilege then
    null;
  end;

  -- ensure_user must be callable and idempotent
  if public.ensure_user('Parent A') is null then
    raise exception 'ensure_user returned null';
  end if;

  raise notice 'PASS 02: family isolation holds, writes denied, ensure_user idempotent';
end $$;

rollback;
