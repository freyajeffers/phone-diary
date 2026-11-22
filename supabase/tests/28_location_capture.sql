-- 28 — location capture settings: how often, and from which sensor
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(7);

select extensions.is(
  (public.policy_capture_v1('{"rules":{}}'::jsonb)) ->> 'location_seconds',
  '900',
  'fifteen minutes by default: a day is 96 points, not a track');

select extensions.is(
  public.policy_location_providers_v1('{"rules":{}}'::jsonb),
  array['gps','network'],
  'the default providers are the two every phone has');

select extensions.is(
  (public.policy_capture_v1('{"rules":{"capture":{"location_seconds":300}}}'::jsonb)) ->> 'location_seconds',
  '300',
  'the policy can ask for a fix every five minutes');

select extensions.is(
  (public.policy_capture_v1('{"rules":{"capture":{"location_seconds":5}}}'::jsonb)) ->> 'location_seconds',
  '60',
  'a too-frequent interval is clamped to a minute');

select extensions.is(
  (public.policy_capture_v1('{"rules":{"capture":{"location_seconds":999999}}}'::jsonb)) ->> 'location_seconds',
  '86400',
  'a too-sparse interval is clamped to a day');

select extensions.is(
  public.policy_location_providers_v1(
    '{"rules":{"capture":{"location_providers":["network","teleport","gps"]}}}'::jsonb),
  array['gps','network'],
  'an unknown provider is dropped rather than breaking the policy');

select extensions.is(
  public.policy_location_providers_v1('{"rules":{"capture":{"location_providers":"passive"}}}'::jsonb),
  array['passive'],
  'a single word is accepted as well as a list');

select * from extensions.finish();

rollback;
