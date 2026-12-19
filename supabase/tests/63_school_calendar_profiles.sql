-- 63 — a school calendar, place profiles, and study presets are refused when they are
-- shapes the phone would have to guess at
-- pgTAP: run with `npx supabase test db`
--
-- The policy is signed, so a document the phone cannot interpret is not a warning: it is
-- a focus schedule that silently stops applying. Each assertion below is one way a
-- hand-written or older portal could produce such a document, plus the two consent facts
-- that make coarse place profiles opt-in rather than implied by precise location.
begin;

create extension if not exists pgtap with schema extensions;

select extensions.plan(21);

insert into auth.users (id, email) values
  ('e3000000-0000-0000-0000-000000000001', 'owner@example.test'),
  ('e3000000-0000-0000-0000-000000000002', 'device@example.test');

insert into public.users (id, display_name) values
  ('e3000000-0000-0000-0000-000000000001', 'Owner'),
  ('e3000000-0000-0000-0000-000000000002', 'Device user');

insert into public.families (id, name, created_by) values
  ('e4000000-0000-0000-0000-000000000001', 'School household',
   'e3000000-0000-0000-0000-000000000001');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('e4000000-0000-0000-0000-000000000001',
   'e3000000-0000-0000-0000-000000000001', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state) values
  ('e5000000-0000-0000-0000-000000000001', 'e4000000-0000-0000-0000-000000000001',
   'e3000000-0000-0000-0000-000000000002', 'School phone', 'k-school', 'fp-school', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- Consent: coarse location is its own grant, and the device reports it
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"e3000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.throws_ok(
  $$ select public.rpc_record_consent_v1('location_coarse', true) $$,
  'PT409',
  null,
  'coarse consent cannot be enabled before the location capability is granted');

reset role;
insert into public.device_capabilities (device_id, capability, state, checked_at)
values ('e5000000-0000-0000-0000-000000000001', 'location', 'granted', now());
set local role authenticated;
set local request.jwt.claims = '{"sub":"e3000000-0000-0000-0000-000000000002","role":"authenticated"}';

-- A coarse grant must not require the precise capability.
select extensions.lives_ok(
  $$ select public.rpc_record_consent_v1('location_coarse', true) $$,
  'coarse consent is enabled by the location capability alone');

reset role;
select extensions.is(
  (select count(*)::int
   from public.permission_consents c
   where c.device_id = 'e5000000-0000-0000-0000-000000000001'
     and c.category = 'location_coarse'
     and c.enabled),
  1,
  'the coarse consent row exists and is enabled');

set local role authenticated;
set local request.jwt.claims = '{"sub":"e3000000-0000-0000-0000-000000000001","role":"authenticated"}';

-- ---------------------------------------------------------------------------
-- A well-formed policy is still valid
-- ---------------------------------------------------------------------------
create function pg_temp.base_policy() returns jsonb
language sql
immutable
as $$
  select '{
    "rules": {"apps": [], "exceptions": [{"kind": "emergency_calling"}]},
    "device_owner": {
      "auto_update": true,
      "calendar": {
        "v": 1,
        "source": "school_district",
        "imported_at": "2026-08-01T12:00:00.000Z",
        "early_release_end": "12:30",
        "exceptions": [
          {"kind": "no_school", "start": "2026-11-26", "end": "2026-11-27",
           "start_time": null, "end_time": null, "summary": "Thanksgiving"}
        ]
      },
      "location_profiles": {
        "enabled": true,
        "places": [
          {"id": "home", "label": "Home", "lat": 39.5296, "lon": -119.8138,
           "radius_m": 250, "profile": "home"},
          {"id": "school", "label": "School", "lat": 39.5400, "lon": -119.8200,
           "radius_m": 400, "profile": "school"}
        ],
        "overlays": {
          "school": {"bedtime": {"start": "21:30", "end": "07:00"},
                     "focus": true, "focus_packages": ["org.kiwix.kiwixmobile"]}
        }
      },
      "study_presets": [
        {"id": "homework", "label": "Homework", "days": ["MO", "TU", "WE", "TH", "FR"],
         "start": "16:00", "end": "17:30", "packages": ["com.android.calculator2"],
         "camera_paused": true, "school_days_only": true}
      ]
    }
  }'::jsonb;
$$;

select extensions.is(
  public.rpc_validate_policy_v1('e5000000-0000-0000-0000-000000000001', pg_temp.base_policy()) ->> 'valid',
  'true',
  'a calendar, two places and one study preset are a valid policy');

-- A calendar is legal without profiles, and profiles are legal without a calendar.
select extensions.is(
  public.rpc_validate_policy_v1(
    'e5000000-0000-0000-0000-000000000001',
    pg_temp.base_policy() #- '{device_owner,location_profiles}' #- '{device_owner,study_presets}'
  ) ->> 'valid',
  'true',
  'each block is optional on its own');

-- ---------------------------------------------------------------------------
-- The calendar
-- ---------------------------------------------------------------------------
select extensions.is(
  public.rpc_validate_policy_v1(
    'e5000000-0000-0000-0000-000000000001',
    jsonb_set(
      pg_temp.base_policy(),
      '{device_owner,calendar,exceptions,0,kind}',
      '"snow_delay"')
  ) ->> 'valid',
  'false',
  'an exception kind the phone does not implement is refused');

select extensions.is(
  public.rpc_validate_policy_v1(
    'e5000000-0000-0000-0000-000000000001',
    jsonb_set(
      pg_temp.base_policy(),
      '{device_owner,calendar,exceptions,0,start}',
      '"2026-02-30"')
  ) ->> 'valid',
  'false',
  'a date that does not exist is refused');

select extensions.is(
  public.rpc_validate_policy_v1(
    'e5000000-0000-0000-0000-000000000001',
    pg_temp.base_policy() || jsonb_build_object(
      'device_owner',
      (pg_temp.base_policy() -> 'device_owner')
        || jsonb_build_object('calendar',
          (pg_temp.base_policy() #> '{device_owner,calendar}')
            || jsonb_build_object('exceptions',
              jsonb_build_array(
                '{"kind":"no_school","start":"2026-11-27","end":"2026-11-26"}'::jsonb))))
  ) ->> 'valid',
  'false',
  'a range that ends before it starts is refused');

select extensions.is(
  public.rpc_validate_policy_v1(
    'e5000000-0000-0000-0000-000000000001',
    pg_temp.base_policy() || jsonb_build_object(
      'device_owner',
      (pg_temp.base_policy() -> 'device_owner')
        || jsonb_build_object('calendar',
          (pg_temp.base_policy() #> '{device_owner,calendar}')
            || jsonb_build_object('early_release_end', '25:00')))
  ) ->> 'valid',
  'false',
  'a dismissal time that is not a clock time is refused');

select extensions.is(
  public.rpc_validate_policy_v1(
    'e5000000-0000-0000-0000-000000000001',
    pg_temp.base_policy() || jsonb_build_object(
      'device_owner',
      (pg_temp.base_policy() -> 'device_owner')
        || jsonb_build_object('calendar',
          jsonb_build_object(
            'exceptions',
            (select jsonb_agg(jsonb_build_object(
               'kind', 'no_school', 'start', '2026-11-26', 'end', '2026-11-26'))
             from generate_series(1, 401)))))
  ) ->> 'valid',
  'false',
  'a calendar longer than a school year is refused');

-- ---------------------------------------------------------------------------
-- Place profiles
-- ---------------------------------------------------------------------------
select extensions.is(
  public.rpc_validate_policy_v1(
    'e5000000-0000-0000-0000-000000000001',
    jsonb_set(
      pg_temp.base_policy(),
      '{device_owner,location_profiles,places,0,profile}',
      '"grandma"')
  ) ->> 'valid',
  'false',
  'a place may only switch to one of the three known profiles');

select extensions.is(
  public.rpc_validate_policy_v1(
    'e5000000-0000-0000-0000-000000000001',
    jsonb_set(
      pg_temp.base_policy(),
      '{device_owner,location_profiles,places,0,radius_m}',
      '50')
  ) ->> 'valid',
  'false',
  'a circle smaller than the platform can resolve is refused');

select extensions.is(
  public.rpc_validate_policy_v1(
    'e5000000-0000-0000-0000-000000000001',
    jsonb_set(
      pg_temp.base_policy(),
      '{device_owner,location_profiles,places,0,lat}',
      '99.5')
  ) ->> 'valid',
  'false',
  'a latitude outside the planet is refused');

select extensions.is(
  public.rpc_validate_policy_v1(
    'e5000000-0000-0000-0000-000000000001',
    jsonb_set(
      pg_temp.base_policy(),
      '{device_owner,location_profiles,overlays}',
      '{"grandma": {"focus": true}}')
  ) ->> 'valid',
  'false',
  'an overlay for an unknown profile is refused');

select extensions.is(
  public.rpc_validate_policy_v1(
    'e5000000-0000-0000-0000-000000000001',
    jsonb_set(
      pg_temp.base_policy(),
      '{device_owner,location_profiles,places}',
      (select jsonb_agg(jsonb_build_object(
         'id', 'place-' || n, 'label', 'Place ' || n, 'lat', 39.5, 'lon', -119.8,
         'radius_m', 300, 'profile', 'home'))
       from generate_series(1, 13) n)::jsonb)
  ) ->> 'valid',
  'false',
  'more places than the phone will register are refused');

-- ---------------------------------------------------------------------------
-- Study presets
-- ---------------------------------------------------------------------------
select extensions.is(
  public.rpc_validate_policy_v1(
    'e5000000-0000-0000-0000-000000000001',
    jsonb_set(
      pg_temp.base_policy(),
      '{device_owner,study_presets,0,days}',
      '["MO","FUNDAY"]')
  ) ->> 'valid',
  'false',
  'a day the phone cannot map to a weekday is refused');

select extensions.is(
  public.rpc_validate_policy_v1(
    'e5000000-0000-0000-0000-000000000001',
    jsonb_set(
      pg_temp.base_policy(),
      '{device_owner,study_presets,0,end}',
      '"16:00"')
  ) ->> 'valid',
  'false',
  'a study window that ends when it starts is refused');

select extensions.is(
  public.rpc_validate_policy_v1(
    'e5000000-0000-0000-0000-000000000001',
    jsonb_set(
      pg_temp.base_policy(),
      '{device_owner,study_presets,0,packages}',
      '["not a package"]')
  ) ->> 'valid',
  'false',
  'a study allowlist entry that is not a package name is refused');

select extensions.is(
  public.rpc_validate_policy_v1(
    'e5000000-0000-0000-0000-000000000001',
    jsonb_set(
      pg_temp.base_policy(),
      '{device_owner,study_presets,0,days}',
      '[]')
  ) ->> 'valid',
  'false',
  'a preset that never runs is refused');

-- ---------------------------------------------------------------------------
-- The validator does not lose the checks it already had
-- ---------------------------------------------------------------------------
select extensions.is(
  public.rpc_validate_policy_v1(
    'e5000000-0000-0000-0000-000000000001',
    '{"rules":{"apps":[],"exceptions":[]}}'::jsonb
  ) ->> 'valid',
  'false',
  'a policy without emergency calling is still refused');

-- ---------------------------------------------------------------------------
-- The issues carry a path, not just a sentence
-- ---------------------------------------------------------------------------
select extensions.ok(
  exists (
    select 1
    from jsonb_array_elements(
      public.rpc_validate_policy_v1(
        'e5000000-0000-0000-0000-000000000001',
        jsonb_set(
          pg_temp.base_policy(),
          '{device_owner,study_presets,0,packages}',
          '["not a package"]')) -> 'issues') issue
    where issue ->> 'path' = 'device_owner.study_presets'
      and issue ->> 'code' = 'INVALID_PRESET'),
  'the refusal names the block a parent has to fix');

select * from extensions.finish();
rollback;
