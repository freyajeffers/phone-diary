import assert from "node:assert/strict";
import test from "node:test";

import { diaryPage } from "../src/views.js";

// W02-11, part two: a session in the diary says how long it actually lasted.
//
// The timeline computed `duration_seconds`, rounded it to the nearest minute —
// and then never drew it, so a session left no figure on the row at all, and a
// value that had been drawn would have claimed two minutes for ninety seconds
// and "60 min" for an hour. It now goes through `accessibleDuration()`: floored,
// counted in hours and days, and paired with a spoken form because "1h 5m" is
// read aloud as "one h five m".

const family = { id: "family-1", name: "Our family" };
const device = { id: "device-1", nickname: "Sam's phone" };
const common = { device, family, email: "parent@example.com", csrf: "csrf", entries: [] };

/** A spoken duration: the sr-only twin of a drawn figure, e.g. "0 minutes". */
const spokenDuration = /<span class="sr-only">[^<]*\d+\s*(?:min|minute|minutes|hour|hours|day|days)/i;

/** One activity row, shaped the way `rpc_activity_v1` returns one. */
const ended = (duration_seconds) => ({
  event_type: "APP_FOREGROUND_ENDED",
  package: "com.example.chat",
  label: "Chat",
  observed_at: "2026-12-05T18:00:00Z",
  duration_seconds,
});

test("an hour and five minutes is 1h 5m on screen and words when spoken", () => {
  const html = diaryPage({ ...common, activity: [ended(3900)] });

  assert.match(html, /<span aria-hidden="true">1h 5m<\/span>/);
  assert.match(html, /<span class="sr-only">1 hour 5 minutes<\/span>/);
  // Rounded-and-divided is what the row used to do: 3900 / 60 = "65 min".
  assert.doesNotMatch(html, /65 min/);
});

test("a whole hour counts in hours, not sixty minutes", () => {
  const html = diaryPage({ ...common, activity: [ended(3600)] });

  assert.match(html, /<span aria-hidden="true">1h 0m<\/span>/);
  assert.match(html, /<span class="sr-only">1 hour<\/span>/);
  assert.doesNotMatch(html, /60 min/);
});

test("a duration under a minute is floored, never rounded up", () => {
  const html = diaryPage({ ...common, activity: [ended(50)] });

  // accessibleDuration floors on purpose: this number describes a child's session,
  // and the old Math.round() claimed a minute for fifty seconds.
  assert.match(html, /<span aria-hidden="true">0m<\/span>/);
  assert.match(html, /<span class="sr-only">0 minutes<\/span>/);
  assert.doesNotMatch(html, /1 min/);
});

test("a duration that is absent, zero or nonsense draws nothing at all", () => {
  for (const value of [undefined, null, 0, "", "not seconds", -30]) {
    const html = diaryPage({ ...common, activity: [ended(value)] });
    assert.doesNotMatch(html, /aria-hidden="true">\d+[dhm]/, `drew a duration for ${String(value)}`);
    assert.doesNotMatch(html, spokenDuration, `spoke a duration for ${String(value)}`);
  }
});

test("a duration that arrives as a string still renders", () => {
  // Postgres prints jsonb numbers as numbers, but a hand-built row or a future RPC
  // can hand the view a string and the page must not silently drop the figure.
  const html = diaryPage({ ...common, activity: [ended("3900")] });
  assert.match(html, /<span aria-hidden="true">1h 5m<\/span>/);
});

test("the day-long duration says days, not twenty-five hours", () => {
  const html = diaryPage({ ...common, activity: [ended(90000)] });

  assert.match(html, /<span aria-hidden="true">1d 1h<\/span>/);
  assert.match(html, /<span class="sr-only">1 day 1 hour<\/span>/);
});

test("a row without a duration is unchanged", () => {
  const html = diaryPage({
    ...common,
    activity: [{ event_type: "APP_FOREGROUND_STARTED", label: "Chat", observed_at: "2026-12-05T18:00:00Z" }],
  });

  assert.match(html, /<strong>Chat<\/strong> <span class="meta">opened<\/span><\/li>/);
  assert.doesNotMatch(html, spokenDuration, "spoke a duration on a row without one");
});
