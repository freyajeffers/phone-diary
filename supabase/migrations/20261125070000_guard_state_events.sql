-- Two new event types: the limit switch being turned off, and back on.
--
-- The portal could already say "these limits are not being enforced" — but only by reading
-- the phone's current state, with no history and no alert. A parent who is not looking at
-- that page on that day learns nothing. Recording the transition makes it an event with a
-- time, visible in the diary on both sides, and it is what the watchdog in the app writes
-- when it finds the accessibility service off.
--
-- Rebuilt from the live definition rather than retyped, for the reason recorded in
-- 20261123071500: a hand-copied body once silently dropped a normalisation.

create or replace function public.event_type_allowed(p_type text)
returns boolean
language sql
immutable
as $function$
  select p_type in (
    'APP_INSTALLED', 'APP_UNINSTALLED', 'APP_UPDATED',
    'APP_FOREGROUND_STARTED', 'APP_FOREGROUND_ENDED',
    'NOTIFICATION_POSTED', 'SCREEN_TEXT', 'SCREEN_ON', 'SCREEN_OFF',
    'UNLOCK', 'LOCK', 'LOCATION_SAMPLE', 'BOOT',
    'DEVICE_HEARTBEAT', 'HEARTBEAT_COMPLETED',
    'LIMIT_REACHED',
    -- The switch that makes limits work, and the one a child can turn off.
    'GUARD_ENABLED', 'GUARD_DISABLED'
  );
$function$;
