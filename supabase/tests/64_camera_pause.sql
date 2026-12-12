-- Phase 19: the bedtime camera switch is a closed shape.
--
-- The phone reads `device_owner.camera.disabled_during_bedtime` as a boolean and treats
-- anything else as "leave the camera alone". That leniency is right on the device — a typo
-- must not switch a camera off — but it means a portal that accepted `"true"` would show a
-- checked box beside a control that does nothing. The publish-time validator is what stops
-- that, so these assertions are about the codes the portal renders beside the field.
begin;
create extension if not exists pgtap with schema extensions;
select extensions.plan(7);

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"camera":{"disabled_during_bedtime":true}}}'::jsonb
  ), '[]'::jsonb, 'a true camera switch is a valid document');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"camera":{"disabled_during_bedtime":false}}}'::jsonb
  ), '[]'::jsonb, 'an explicit false is permission, not a mistake');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"camera":{}}}'::jsonb
  ), '[]'::jsonb, 'an empty camera block says nothing and is accepted');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"camera":true}}'::jsonb
  ) -> 0 ->> 'code', 'NOT_OBJECT', 'a bare boolean is refused, because the block may grow');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"camera":{"disabled_during_bedtime":"true"}}}'::jsonb
  ) -> 0 ->> 'code', 'NOT_BOOLEAN', 'a quoted true is refused rather than read as off');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"camera":{"disabled_during_bedtime":1}}}'::jsonb
  ) -> 0 ->> 'code', 'NOT_BOOLEAN', 'a number is refused rather than coerced');

-- The block has to survive company: adding it must not have disturbed the guardrails that
-- were validated before it existed.
select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"camera":{"disabled_during_bedtime":true},"os_update":{"mode":"freeze"},"network_guardrails":{"lock_wifi_config":true}}}'::jsonb
  ), '[]'::jsonb, 'the camera block composes with the update and wireless guardrails');

select * from extensions.finish();
rollback;
