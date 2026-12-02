-- Device Owner remote offboarding must be prepared, signed, and queued for one exact device.
begin;
create extension if not exists pgtap with schema extensions;
select extensions.plan(12);

insert into auth.users (id, email) values
  ('a1a1a1a1-a1a1-a1a1-a1a1-a1a1a1a1a1a1', 'offboard-parent@example.test'),
  ('a2a2a2a2-a2a2-a2a2-a2a2-a2a2a2a2a2a2', null);
insert into public.users (id, display_name) values
  ('a1a1a1a1-a1a1-a1a1-a1a1-a1a1a1a1a1a1', 'Offboard Parent'),
  ('a2a2a2a2-a2a2-a2a2-a2a2-a2a2a2a2a2a2', 'Offboard Device');
insert into public.families (id, name, created_by)
values ('a3a3a3a3-a3a3-a3a3-a3a3-a3a3a3a3a3a3', 'Offboard Family',
        'a1a1a1a1-a1a1-a1a1-a1a1-a1a1a1a1a1a1');
insert into public.family_memberships (family_id, user_id, role, status)
values ('a3a3a3a3-a3a3-a3a3-a3a3-a3a3a3a3a3a3',
        'a1a1a1a1-a1a1-a1a1-a1a1-a1a1a1a1a1a1', 'owner', 'active');
insert into public.devices (
  id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state
) values (
  'a4a4a4a4-a4a4-a4a4-a4a4-a4a4a4a4a4a4',
  'a3a3a3a3-a3a3-a3a3-a3a3-a3a3a3a3a3a3',
  'a2a2a2a2-a2a2-a2a2-a2a2-a2a2a2a2a2a2',
  'Offboard Device', 'device-key', 'fp-offboard', 'active'
);
update public.signing_keys set status = 'retired' where status = 'active';
insert into public.signing_keys (key_id, public_key_pem, status)
values ('key-offboard', 'public-key', 'active');
insert into public.policies (family_id, device_id, current_revision, status, created_by)
values (
  'a3a3a3a3-a3a3-a3a3-a3a3-a3a3a3a3a3a3',
  'a4a4a4a4-a4a4-a4a4-a4a4-a4a4a4a4a4a4', 7, 'published',
  'a1a1a1a1-a1a1-a1a1-a1a1-a1a1a1a1a1a1'
);
insert into public.policy_revisions (
  policy_id, family_id, device_id, revision, body, envelope, body_sha256,
  signature, signing_key_id, published_by
)
select p.id, p.family_id, p.device_id, 7,
       '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]}}'::jsonb,
       '{"key_id":"key-offboard"}'::jsonb, 'body-hash', 'policy-signature',
       'key-offboard', 'a1a1a1a1-a1a1-a1a1-a1a1-a1a1a1a1a1a1'
from public.policies p
where p.device_id = 'a4a4a4a4-a4a4-a4a4-a4a4-a4a4a4a4a4a4';

create temp table prepared_binding (value jsonb);
grant select, insert on prepared_binding to authenticated;

set local role authenticated;
set local request.jwt.claims = '{"sub":"a1a1a1a1-a1a1-a1a1-a1a1-a1a1a1a1a1a1","role":"authenticated"}';

select extensions.is(
  has_function_privilege(
    'authenticated',
    'public.policy_device_owner_package_issues(uuid, jsonb)',
    'EXECUTE'
  ),
  false,
  'managed package inventory helper is not directly callable by API clients'
);

insert into prepared_binding
select public.rpc_prepare_unenroll_v1(
  'a4a4a4a4-a4a4-a4a4-a4a4-a4a4a4a4a4a4',
  'b4b4b4b4-b4b4-b4b4-b4b4-b4b4b4b4b4b4',
  'unenroll_device_owner', 600
);

select extensions.is(
  (select value ->> 'device_id' from prepared_binding),
  'a4a4a4a4-a4a4-a4a4-a4a4-a4a4a4a4a4a4',
  'authorization preparation binds the target device'
);
select extensions.is(
  (select value ->> 'device_key_fingerprint' from prepared_binding),
  'fp-offboard',
  'authorization preparation binds the device key fingerprint'
);
select extensions.is(
  (select value ->> 'policy_revision' from prepared_binding),
  '7',
  'authorization preparation binds the pinned policy revision'
);
select extensions.is(
  (select value ->> 'policy_key_id' from prepared_binding),
  'key-offboard',
  'authorization preparation binds the pinned signing key'
);

select extensions.is(
  (public.rpc_issue_command_v1(
    'a4a4a4a4-a4a4-a4a4-a4a4-a4a4a4a4a4a4',
    'unenroll_device_owner',
    jsonb_build_object(
      'authorization', jsonb_build_object(
        'key_id', (select value ->> 'policy_key_id' from prepared_binding),
        'canonical', (select value ->> 'canonical' from prepared_binding),
        'signature', 'signed-offboard-authorization',
        'sha256', (select value ->> 'sha256' from prepared_binding)
      )
    ),
    600,
    'b4b4b4b4-b4b4-b4b4-b4b4-b4b4b4b4b4b4'
  )) ->> 'command_id',
  'b4b4b4b4-b4b4-b4b4-b4b4-b4b4b4b4b4b4',
  'bound issue RPC preserves the prepared command id'
);

select extensions.throws_ok(
  $$select public.rpc_issue_command_v1(
      'a4a4a4a4-a4a4-a4a4-a4a4-a4a4a4a4a4a4',
      'unenroll_device_owner',
      jsonb_build_object('authorization', jsonb_build_object(
        'key_id', 'key-offboard',
        'canonical', jsonb_set(jsonb_set(
          (select value ->> 'canonical' from prepared_binding)::jsonb,
          '{command_id}', to_jsonb('c4c4c4c4-c4c4-c4c4-c4c4-c4c4c4c4c4c4'::text)),
          '{device_id}', to_jsonb('wrong-device'::text))::text,
        'signature', 'signed-offboard-authorization',
        'sha256', encode(extensions.digest(jsonb_set(jsonb_set(
          (select value ->> 'canonical' from prepared_binding)::jsonb,
          '{command_id}', to_jsonb('c4c4c4c4-c4c4-c4c4-c4c4-c4c4c4c4c4c4'::text)),
          '{device_id}', to_jsonb('wrong-device'::text))::text, 'sha256'), 'hex'))),
      600, 'c4c4c4c4-c4c4-c4c4-c4c4-c4c4c4c4c4c4')$$,
  'PT400', 'VALIDATION_FAILED',
  'bound issue RPC rejects a canonical authorization for another device'
);

select extensions.throws_ok(
  $$select public.rpc_issue_command_v1(
      'a4a4a4a4-a4a4-a4a4-a4a4-a4a4a4a4a4a4',
      'unenroll_device_owner',
      jsonb_build_object('authorization', jsonb_build_object(
        'key_id', 'key-offboard',
        'canonical', jsonb_set(jsonb_set(
          (select value ->> 'canonical' from prepared_binding)::jsonb,
          '{command_id}', to_jsonb('d4d4d4d4-d4d4-d4d4-d4d4-d4d4d4d4d4d4'::text)),
          '{policy_key_id}', to_jsonb('retired-key'::text))::text,
        'signature', 'signed-offboard-authorization',
        'sha256', encode(extensions.digest(jsonb_set(jsonb_set(
          (select value ->> 'canonical' from prepared_binding)::jsonb,
          '{command_id}', to_jsonb('d4d4d4d4-d4d4-d4d4-d4d4-d4d4d4d4d4d4'::text)),
          '{policy_key_id}', to_jsonb('retired-key'::text))::text, 'sha256'), 'hex'))),
      600, 'd4d4d4d4-d4d4-d4d4-d4d4-d4d4d4d4d4d4')$$,
  'PT400', 'VALIDATION_FAILED',
  'bound issue RPC rejects a canonical authorization for another policy key'
);

select extensions.throws_ok(
  $$select public.rpc_issue_command_v1(
      'a4a4a4a4-a4a4-a4a4-a4a4-a4a4a4a4a4a4',
      'unenroll_device_owner',
      jsonb_build_object('authorization', jsonb_build_object(
        'key_id', 'key-offboard',
        'canonical', jsonb_set(jsonb_set(
          (select value ->> 'canonical' from prepared_binding)::jsonb,
          '{command_id}', to_jsonb('e4e4e4e4-e4e4-e4e4-e4e4-e4e4e4e4e4e4'::text)),
          '{policy_revision}', to_jsonb(8))::text,
        'signature', 'signed-offboard-authorization',
        'sha256', encode(extensions.digest(jsonb_set(jsonb_set(
          (select value ->> 'canonical' from prepared_binding)::jsonb,
          '{command_id}', to_jsonb('e4e4e4e4-e4e4-e4e4-e4e4-e4e4e4e4e4e4'::text)),
          '{policy_revision}', to_jsonb(8))::text, 'sha256'), 'hex'))),
      600, 'e4e4e4e4-e4e4-e4e4-e4e4-e4e4e4e4e4e4')$$,
  'PT400', 'VALIDATION_FAILED',
  'bound issue RPC rejects a canonical authorization for another policy revision'
);

select extensions.throws_ok(
  $$select public.rpc_issue_command_v1(
      'a4a4a4a4-a4a4-a4a4-a4a4-a4a4a4a4a4a4',
      'UNENROLL_DEVICE_OWNER',
      '{"authorization":{}}'::jsonb,
      600)$$,
  'PT400', 'VALIDATION_FAILED',
  'legacy unenrollment issue signature is rejected'
);

select extensions.throws_ok(
  $$select public.rpc_issue_command_v1(
      'a4a4a4a4-a4a4-a4a4-a4a4-a4a4a4a4a4a4',
      'unenroll_device_owner',
      jsonb_build_object('authorization', jsonb_build_object(
        'key_id', 'key-offboard', 'canonical', '{}',
        'signature', 'signed-offboard-authorization',
        'sha256', repeat('0', 64))),
      600, 'c4c4c4c4-c4c4-c4c4-c4c4-c4c4c4c4c4c4')$$,
  'PT400', 'VALIDATION_FAILED',
  'bound issue RPC rejects an authorization without matching identity'
);

set local request.jwt.claims = '{"sub":"a2a2a2a2-a2a2-a2a2-a2a2-a2a2a2a2a2a2","role":"authenticated"}';
select extensions.is(
  public.rpc_fetch_commands_v1() -> 0 ->> 'device_id',
  'a4a4a4a4-a4a4-a4a4-a4a4-a4a4a4a4a4a4',
  'device command fetch includes the target device identity'
);

select * from extensions.finish();
rollback;
