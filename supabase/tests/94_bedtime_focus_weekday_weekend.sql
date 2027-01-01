-- Weekday-weekend split validation for Bedtime and Focus schedules under rules and device_owner.
begin;
create extension if not exists pgtap with schema extensions;
select extensions.plan(12);

-- 1. Unmanaged rules.bedtime with weekdays and weekends is valid without device_owner.
select extensions.is(
  public.policy_device_owner_issues(
    '{"rules":{"bedtime":{"weekdays":{"start":"21:00","end":"07:00"},"weekends":{"start":"22:30","end":"08:30"}}}}'::jsonb
  ), '[]'::jsonb, 'unmanaged weekday/weekend bedtime is valid');

-- 2. Unmanaged rules.focus with weekday-only window is valid.
select extensions.is(
  public.policy_device_owner_issues(
    '{"rules":{"focus":{"enabled":true,"packages":["com.example.study"],"schedule":{"weekdays":{"start":"08:00","end":"15:00"}}}}}'::jsonb
  ), '[]'::jsonb, 'unmanaged weekday-only focus is valid');

-- 3. Legacy single-window device_owner.bedtime and focus_lock_task.schedule remain valid.
select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"bedtime":{"start":"21:00","end":"07:00"},"focus_lock_task":{"enabled":true,"packages":["com.example.study"],"schedule":{"start":"08:30","end":"10:15"}}}}'::jsonb
  ), '[]'::jsonb, 'legacy single-window schedules remain valid');

-- 4. Malformed weekend bedtime under rules is refused.
select extensions.is(
  public.policy_device_owner_issues(
    '{"rules":{"bedtime":{"weekdays":{"start":"21:00","end":"07:00"},"weekends":{"start":"25:00","end":"08:30"}}}}'::jsonb
  ) -> 0 ->> 'code', 'INVALID_WINDOW', 'invalid weekend bedtime clock is refused');

-- 5. Degenerate weekday window (start = end) is refused.
select extensions.is(
  public.policy_device_owner_issues(
    '{"rules":{"focus":{"enabled":true,"schedule":{"weekdays":{"start":"08:00","end":"08:00"}}}}}'::jsonb
  ) -> 0 ->> 'code', 'INVALID_WINDOW', 'equal start and end in weekday focus is refused');

-- 6. Unknown key inside dailyWindow is refused.
select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"bedtime":{"fridays":{"start":"22:00","end":"08:00"}}}}'::jsonb
  ) -> 0 ->> 'code', 'INVALID_WINDOW', 'unknown day key inside bedtime is refused');

-- 7. Invalid package in rules.focus.packages is refused.
select extensions.is(
  public.policy_device_owner_issues(
    '{"rules":{"focus":{"enabled":true,"packages":["not a package"]}}}'::jsonb
  ) -> 0 ->> 'code', 'INVALID_PACKAGE', 'invalid focus package under rules is refused');

-- 8. Bedtime weekday/weekend within 14-hour ceiling passes span check.
select extensions.is(
  public.policy_schedule_span_issues(
    '{"rules":{"bedtime":{"weekdays":{"start":"21:00","end":"07:00"},"weekends":{"start":"22:30","end":"08:30"}}}}'::jsonb
  ), '[]'::jsonb, '10-hour weekday and weekend bedtimes pass span check');

-- 9. Weekend bedtime exceeding 14 hours fails span check.
select extensions.is(
  public.policy_schedule_span_issues(
    '{"rules":{"bedtime":{"weekdays":{"start":"21:00","end":"07:00"},"weekends":{"start":"18:00","end":"09:00"}}}}'::jsonb
  ) -> 0 ->> 'path', 'rules.bedtime.weekends', '15-hour weekend bedtime fails span check');

-- 10. Weekday focus exceeding 10 hours fails span check.
select extensions.is(
  public.policy_schedule_span_issues(
    '{"rules":{"focus":{"enabled":true,"schedule":{"weekdays":{"start":"07:00","end":"18:00"}}}}}'::jsonb
  ) -> 0 ->> 'path', 'rules.focus.schedule.weekdays', '11-hour weekday focus fails span check');

-- 11. Device Owner weekday bedtime exceeding 14 hours fails span check.
select extensions.is(
  public.policy_schedule_span_issues(
    '{"device_owner":{"bedtime":{"weekdays":{"start":"18:00","end":"09:00"}}}}'::jsonb
  ) -> 0 ->> 'code', 'WINDOW_TOO_LONG', 'device_owner weekday bedtime over 14h fails span check');

-- 12. Device Owner weekend focus exceeding 10 hours fails span check.
select extensions.is(
  public.policy_schedule_span_issues(
    '{"device_owner":{"focus_lock_task":{"schedule":{"weekends":{"start":"07:00","end":"18:00"}}}}}'::jsonb
  ) -> 0 ->> 'path', 'device_owner.focus_lock_task.schedule.weekends', 'device_owner weekend focus over 10h fails span check');

select * from extensions.finish();
rollback;
