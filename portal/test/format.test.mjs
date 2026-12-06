import assert from "node:assert/strict";
import test from "node:test";

import {
  absoluteTime,
  accessibleDuration,
  duration,
  isoDateTime,
  relativeTime,
  timeUntil,
  todayInLocalZone,
  todayInZone,
} from "../src/lib/format.js";

// The bug this file exists for: 86 370 seconds rendered as "24h 60m", because the
// remainder was rounded on its own while the hour stayed put. A parent reading that
// concludes the app is broken.
test("a minute never overflows into sixty", () => {
  assert.equal(duration(86370), "23h 59m");
  assert.equal(duration(3570), "59m");
  assert.equal(duration(3599), "59m");
});

test("past a day it says days, not hours", () => {
  assert.equal(duration(86400), "1d 0h");
  assert.equal(duration(90000), "1d 1h");
  assert.equal(duration(86399), "23h 59m");
});

test("usage is floored, never overstated", () => {
  assert.equal(duration(0), "0m");
  assert.equal(duration(59), "0m");
  assert.equal(duration(-5), "0m");
  assert.equal(duration(3600), "1h 0m");
});

// What follows runs on fixed clocks and fixed zones. A "15 minutes ago" assertion that
// reads the wall clock passes for one minute out of every fifteen and fails in CI at 3am;
// these take `now` as an argument instead.

test("a duration is readable on screen and sayable out loud", () => {
  assert.deepEqual(accessibleDuration(0), { text: "0m", label: "0 minutes" });
  assert.deepEqual(accessibleDuration(59), { text: "0m", label: "0 minutes" });
  assert.deepEqual(accessibleDuration(60), { text: "1m", label: "1 minute" });
  assert.deepEqual(accessibleDuration(3600), { text: "1h 0m", label: "1 hour" });
  assert.deepEqual(accessibleDuration(3900), { text: "1h 5m", label: "1 hour 5 minutes" });
  assert.deepEqual(accessibleDuration(86400), { text: "1d 0h", label: "1 day" });
  assert.deepEqual(accessibleDuration(90000), { text: "1d 1h", label: "1 day 1 hour" });
});

test("the spoken duration never contradicts the number on the page", () => {
  for (const seconds of [0, 1, 59, 60, 61, 3599, 3600, 3601, 3900, 86399, 86400, 90000, 123456]) {
    assert.equal(accessibleDuration(seconds).text, duration(seconds));
  }
});

test("seconds that are missing or nonsense are zero, not 'NaN'", () => {
  assert.deepEqual(accessibleDuration(-5), { text: "0m", label: "0 minutes" });
  assert.deepEqual(accessibleDuration("not seconds"), { text: "0m", label: "0 minutes" });
  assert.deepEqual(accessibleDuration(undefined), { text: "0m", label: "0 minutes" });
  assert.equal(duration(Number.NaN), "0m");
});

test("a deadline seconds away is not 'in 1 seconds'", () => {
  const now = Date.parse("2026-12-05T12:00:00Z");
  assert.equal(timeUntil("2026-12-05T12:00:01Z", now), "in 1 second");
  assert.equal(timeUntil("2026-12-05T12:00:30Z", now), "in 30 seconds");
  assert.equal(timeUntil("2026-12-05T12:01:00Z", now), "in 1 minute");
  assert.equal(timeUntil("2026-12-05T12:05:00Z", now), "in 5 minutes");
  assert.equal(timeUntil("2026-12-05T13:00:00Z", now), "in 1 hour");
  assert.equal(timeUntil("2026-12-05T15:00:00Z", now), "in 3 hours");
  assert.equal(timeUntil("2026-12-06T12:00:00Z", now), "in 1 day");
  assert.equal(timeUntil("2026-12-08T12:00:00Z", now), "in 3 days");
});

test("time left is floored, so a code never sounds like it lasts longer than it does", () => {
  const now = Date.parse("2026-12-05T12:00:00Z");
  assert.equal(timeUntil("2026-12-05T12:01:30Z", now), "in 1 minute");
  assert.equal(timeUntil("2026-12-05T12:59:59Z", now), "in 59 minutes");
  assert.equal(timeUntil("2026-12-05T13:29:59Z", now), "in 1 hour");
});

test("a deadline that has arrived or passed is not described as still coming", () => {
  const now = Date.parse("2026-12-05T12:00:00Z");
  assert.equal(timeUntil("2026-12-05T12:00:00Z", now), "already expired");
  assert.equal(timeUntil("2026-12-05T11:59:00Z", now), "already expired");
  assert.equal(timeUntil("", now), "unknown");
  assert.equal(timeUntil(null, now), "unknown");
  assert.equal(timeUntil("last Tuesday", now), "unknown");
});

test("how long ago is measured against the clock it was given", () => {
  const at = "2026-12-05T12:00:00Z";
  assert.equal(relativeTime(at, Date.parse("2026-12-05T12:00:30Z")), "just now");
  assert.equal(relativeTime(at, Date.parse("2026-12-05T12:01:00Z")), "1 minute ago");
  assert.equal(relativeTime(at, Date.parse("2026-12-05T12:05:00Z")), "5 minutes ago");
  assert.equal(relativeTime(at, Date.parse("2026-12-05T13:00:00Z")), "1 hour ago");
  assert.equal(relativeTime(at, Date.parse("2026-12-05T15:00:00Z")), "3 hours ago");
  assert.equal(relativeTime(at, Date.parse("2026-12-06T12:00:00Z")), "1 day ago");
  assert.equal(relativeTime(at, Date.parse("2026-12-08T12:00:00Z")), "3 days ago");
});

test("a future arrival is time-until, computed on the same injected clock", () => {
  // If relativeTime() reached for Date.now() instead of threading `now` through, the
  // second half of this sentence would be measured against the wall clock instead.
  const now = Date.parse("2026-12-05T12:00:00Z");
  assert.equal(relativeTime("2026-12-05T12:15:00Z", now), "in 15 minutes");
  assert.equal(relativeTime("2026-12-05T12:15:00Z", new Date(now)), "in 15 minutes");
});

test("a timestamp that is missing says never; one that is garbage says so", () => {
  assert.equal(relativeTime(""), "never");
  assert.equal(relativeTime(null), "never");
  assert.equal(relativeTime(undefined), "never");
  assert.equal(relativeTime("not a date"), "unknown");
});

test("an absolute time is assembled in the zone it was handed", () => {
  const evening = new Date("2026-12-05T20:02:00Z");
  assert.equal(absoluteTime(evening, "America/Los_Angeles"), "Dec 5, 2026, 12:02 PM");
  assert.equal(absoluteTime(evening, "UTC"), "Dec 5, 2026, 8:02 PM");
  // Midnight and noon are where a hand-rolled formatter tends to print "0:00 AM".
  assert.equal(absoluteTime(new Date("2026-12-05T00:00:00Z"), "UTC"), "Dec 5, 2026, 12:00 AM");
  assert.equal(absoluteTime(new Date("2026-12-05T12:00:00Z"), "UTC"), "Dec 5, 2026, 12:00 PM");
  assert.equal(absoluteTime("not a date"), "");
});

test("the zone follows daylight saving rather than a fixed offset", () => {
  // Noon local on both sides of the March and November switches: the wall clock is the
  // same, so any fixed-offset implementation has an hour wrong on one of the pair.
  assert.equal(absoluteTime(new Date("2026-03-07T20:00:00Z"), "America/Los_Angeles"), "Mar 7, 2026, 12:00 PM");
  assert.equal(absoluteTime(new Date("2026-03-09T19:00:00Z"), "America/Los_Angeles"), "Mar 9, 2026, 12:00 PM");
  assert.equal(absoluteTime(new Date("2026-10-31T19:00:00Z"), "America/Los_Angeles"), "Oct 31, 2026, 12:00 PM");
  assert.equal(absoluteTime(new Date("2026-11-02T20:00:00Z"), "America/Los_Angeles"), "Nov 2, 2026, 12:00 PM");
});

test("today is the phone's today, not the server's", () => {
  // 23:30 in Pacific on the 5th is already the 6th in UTC — the bug that made the device
  // page ask for a day the phone had not reported yet and show "No usage reported".
  const lateEveningPacific = "2026-12-06T07:30:00Z";
  assert.equal(todayInZone("America/Los_Angeles", lateEveningPacific), "2026-12-05");
  assert.equal(todayInZone("UTC", lateEveningPacific), "2026-12-06");
});

test("cross-midnight lands on the right day across a DST change", () => {
  // 06:30 UTC on 9 March is 23:30 on 8 March in Los Angeles, at the post-switch offset.
  assert.equal(todayInZone("America/Los_Angeles", "2026-03-09T06:30:00Z"), "2026-03-08");
  assert.equal(todayInZone("UTC", "2026-03-09T06:30:00Z"), "2026-03-09");
  // Two-digit parts, so January is "01" and not "1".
  assert.equal(todayInZone("UTC", "2026-01-02T00:00:00Z"), "2026-01-02");
});

test("an unrecognised zone is UTC, the same on every host", () => {
  const when = "2026-12-06T07:30:00Z";
  assert.equal(todayInZone("Not/AZone", when), todayInZone("UTC", when));
  assert.equal(absoluteTime(new Date("2026-12-05T20:02:00Z"), "Pacific Time"), "Dec 5, 2026, 8:02 PM");
  assert.equal(todayInZone("UTC", "not a date"), "");
});

test("todayInLocalZone keeps the (when, zone) order its call sites use", () => {
  assert.equal(todayInLocalZone(new Date("2026-12-06T07:30:00Z"), "America/Los_Angeles"), "2026-12-05");
  assert.equal(todayInLocalZone("2026-12-06T07:30:00Z", "UTC"), "2026-12-06");
  assert.match(todayInLocalZone(undefined, "UTC"), /^\d{4}-\d{2}-\d{2}$/);
});

// `<time datetime>` is a machine-readable value, and the value the database hands over is
// not one: PostgREST prints a timestamptz with a space, and a browser drops an attribute
// it cannot parse. One normalisation, so every new <time> agrees with every other.
test("a datetime attribute is ISO 8601 whatever shape the column arrived in", () => {
  assert.equal(isoDateTime("2026-11-30 10:00:00+00"), "2026-11-30T10:00:00.000Z");
  assert.equal(isoDateTime("2026-11-30T10:00:00.000Z"), "2026-11-30T10:00:00.000Z");
  assert.equal(isoDateTime(new Date("2026-11-30T10:00:00Z")), "2026-11-30T10:00:00.000Z");
  // Absent, blank and unreadable are all "no attribute at all" — an empty datetime is
  // invalid HTML, and 1970 would be a fact the page invented.
  assert.equal(isoDateTime(""), "");
  assert.equal(isoDateTime(null), "");
  assert.equal(isoDateTime(undefined), "");
  assert.equal(isoDateTime("not a date"), "");
});
