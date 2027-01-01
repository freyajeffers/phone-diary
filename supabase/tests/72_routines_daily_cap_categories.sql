-- pgTAP coverage for weekday-weekend routines, overall daily cap, and category budgets.
begin;
create extension if not exists pgtap with schema extensions;
select extensions.plan(10);

select extensions.is(
  public.policy_routines_and_caps_issues('{
    "rules": {
      "daily_cap_seconds": 7200,
      "categories": [
        {"category": "games", "daily_budget_seconds": 2700},
        {"category": "social", "daily_budget_seconds": 1800}
      ],
      "schedules": {
        "bedtime": {
          "weekdays": [{"start": "21:00", "end": "07:00"}],
          "weekends": [{"start": "22:30", "end": "08:30"}]
        },
        "focus": [
          {
            "name": "School",
            "weekdays": [{"start": "08:30", "end": "12:00"}, {"start": "13:00", "end": "15:00"}],
            "allow_packages": ["org.kiwix.kiwixmobile"]
          }
        ]
      }
    }
  }'::jsonb),
  '[]'::jsonb,
  'valid weekday/weekend routines, multiple windows, daily cap, and category budgets pass'
);

select extensions.ok(
  exists (
    select 1 from jsonb_array_elements(
      public.policy_routines_and_caps_issues('{"rules": {"daily_cap_seconds": 90000}}'::jsonb)
    ) i where i ->> 'code' = 'DAILY_CAP_RANGE'
  ),
  'overall daily cap above 86400 seconds is rejected'
);

select extensions.ok(
  exists (
    select 1 from jsonb_array_elements(
      public.policy_routines_and_caps_issues('{"rules": {"daily_cap_seconds": -60}}'::jsonb)
    ) i where i ->> 'code' = 'DAILY_CAP_RANGE'
  ),
  'negative overall daily cap is rejected'
);

select extensions.ok(
  exists (
    select 1 from jsonb_array_elements(
      public.policy_routines_and_caps_issues('{"rules": {"categories": [{"category": "unknown", "daily_budget_seconds": 600}]}}'::jsonb)
    ) i where i ->> 'code' = 'UNKNOWN_APP_CATEGORY'
  ),
  'unknown app category is rejected'
);

select extensions.ok(
  exists (
    select 1 from jsonb_array_elements(
      public.policy_routines_and_caps_issues('{"rules": {"categories": [{"category": "games", "daily_budget_seconds": 600}, {"category": "games", "daily_budget_seconds": 1200}]}}'::jsonb)
    ) i where i ->> 'code' = 'DUPLICATE_CATEGORY'
  ),
  'duplicate category budgets are rejected'
);

select extensions.ok(
  exists (
    select 1 from jsonb_array_elements(
      public.policy_routines_and_caps_issues('{"rules": {"schedules": {"bedtime": {"weekdays": [{"start": "18:00", "end": "09:00"}]}}}}'::jsonb)
    ) i where i ->> 'code' = 'WINDOW_TOO_LONG' and (i ->> 'max_hours')::int = 14
  ),
  'bedtime window exceeding 14 hours is rejected'
);

select extensions.ok(
  exists (
    select 1 from jsonb_array_elements(
      public.policy_routines_and_caps_issues('{"rules": {"schedules": {"focus": [{"name": "School", "weekdays": [{"start": "08:00", "end": "19:00"}]}]}}}'::jsonb)
    ) i where i ->> 'code' = 'WINDOW_TOO_LONG' and (i ->> 'max_hours')::int = 10
  ),
  'focus window exceeding 10 hours is rejected'
);

select extensions.ok(
  exists (
    select 1 from jsonb_array_elements(
      public.policy_routines_and_caps_issues('{"rules": {"schedules": {"focus": [{"name": "School", "weekdays": [{"start": "08:30", "end": "12:00"}, {"start": "11:30", "end": "15:00"}]}]}}}'::jsonb)
    ) i where i ->> 'code' = 'OVERLAPPING_WINDOWS'
  ),
  'overlapping windows in the same day are rejected'
);

select extensions.ok(
  exists (
    select 1 from jsonb_array_elements(
      public.policy_schedule_span_issues('{"rules": {"schedules": {"bedtime": {"mon": [{"start": "18:00", "end": "09:00"}]}}}}'::jsonb)
    ) i where i ->> 'code' = 'WINDOW_TOO_LONG'
  ),
  'policy_schedule_span_issues enforces 14h bedtime ceiling on rules.schedules'
);

select extensions.is(
  public.policy_schedule_span_issues('{"device_owner": {"bedtime": {"start": "21:00", "end": "07:00"}, "focus_lock_task": {"schedule": {"start": "08:30", "end": "15:00"}}}}'::jsonb),
  '[]'::jsonb,
  'legacy single device_owner windows continue to validate cleanly'
);

select * from extensions.finish();
rollback;
