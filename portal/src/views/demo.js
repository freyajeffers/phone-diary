// @ts-check
// The invented household /demo renders.

/** Fictional data for /demo. Never read from the database, never written to it. */
export const DEMO = {
  device: {
    id: "demo-device",
    nickname: "Sam's phone",
    model: "Pixel 7a",
    // The state the demo policy is in, and when the phone last spoke. Without the first the
    // pill read "unknown" — a problem the demo does not have — and without the second the
    // summary said the phone had never checked in while showing a week of its usage.
    policy_state: "active",
    last_seen_at: new Date(Date.now() - 6 * 60 * 1000).toISOString(),
    timezone: "America/Los_Angeles",
    info: {
      manufacturer: "Google", model: "Pixel 7a", release: "14", sdk_int: "34",
      locale: "en-US", timezone: "America/Los_Angeles", app_version: "0.1.0",
    },
  },
  family: { id: "demo-family", name: "Demo household" },
  days: [
    { local_date: "2026-11-16", events: 41, app_opens: 18, notifications: 21, locations: 2, screen_texts: 0 },
    { local_date: "2026-11-17", events: 57, app_opens: 25, notifications: 30, locations: 2, screen_texts: 0 },
    { local_date: "2026-11-18", events: 33, app_opens: 14, notifications: 17, locations: 2, screen_texts: 0 },
    { local_date: "2026-11-19", events: 62, app_opens: 28, notifications: 32, locations: 2, screen_texts: 0 },
    { local_date: "2026-11-20", events: 48, app_opens: 22, notifications: 24, locations: 2, screen_texts: 0 },
  ],
  // The screen-time chart's own series. It is separate from `days` on purpose: the stats
  // RPC counts events and has no per-day foreground figure, so a demo row that carried
  // both would teach the next reader that `daily[]` has a `seconds` field it has not got.
  screenTime: [
    { date: "2026-11-16", seconds: 5040, reported: true },
    { date: "2026-11-17", seconds: 7320, reported: true },
    { date: "2026-11-18", seconds: 3960, reported: true },
    { date: "2026-11-19", seconds: 8160, reported: true },
    { date: "2026-11-20", seconds: 6120, reported: true },
  ],
  mix: { notifications: 124, app_opens: 107, app_changes: 3, locations: 10, screen_texts: 0 },
  top_apps: [
    { package: "com.example.chat", label: "Chat", seconds: 7200 },
    { package: "com.example.video", label: "Video", seconds: 5400 },
    { package: "com.example.school", label: "School portal", seconds: 1800 },
  ],
  health: {
    last_event_at: new Date(Date.now() - 6 * 60 * 1000).toISOString(),
    last_sync_at: new Date(Date.now() - 6 * 60 * 1000).toISOString(),
    screen_texts: 0, blocked_apps: 1, unembedded: 0,
  },
  activity: [
    { event_type: "NOTIFICATION_POSTED", label: "Chat", title: "Parent", observed_at: new Date(Date.now() - 40 * 60 * 1000).toISOString() },
    { event_type: "APP_FOREGROUND_STARTED", label: "School portal", observed_at: new Date(Date.now() - 55 * 60 * 1000).toISOString() },
    { event_type: "APP_INSTALLED", label: "Video", observed_at: new Date(Date.now() - 3 * 60 * 60 * 1000).toISOString() },
    { event_type: "NOTIFICATION_POSTED", label: "Chat", title: "Parent", observed_at: new Date(Date.now() - 5 * 60 * 60 * 1000).toISOString() },
  ],
};
