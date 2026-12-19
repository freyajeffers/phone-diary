import assert from "node:assert/strict";
import test from "node:test";

import {
  absoluteTime,
  accessibleDuration,
  duration,
  formatToParts,
  relativeTime,
  timeUntil,
  todayInLocalZone,
  todayInZone,
} from "../src/lib/format.js";
import { KNOWN_PACKAGES, prettifyPackage, topApps } from "../src/lib/usage.js";

// What W01-01 promises a parent, checked end to end: the figure on the usage line is the
// figure a screen reader hears, the day the page asks for is the phone's day rather than
// the server's, and the app names are names instead of bundle ids. Every clock below is
// injected and every zone is named, so nothing here depends on when or where it runs.

const NOON_UTC = Date.parse("2026-12-05T12:00:00Z");

// Seconds of use, the compact form, and the spoken form. The boundaries are the ones that
// have actually been wrong or ambiguous: under a minute, the 60th minute (where "59m"
// becomes "1h 0m"), the 61st, and the day rollover where "23h 59m" becomes "1d 0h".
const DURATION_BOUNDARIES = [
  [0, "0m", "0 minutes"],
  [1, "0m", "0 minutes"],
  [59, "0m", "0 minutes"],
  [60, "1m", "1 minute"],
  [61, "1m", "1 minute"],
  [600, "10m", "10 minutes"],
  [3599, "59m", "59 minutes"],
  [3600, "1h 0m", "1 hour"],
  [3601, "1h 0m", "1 hour"],
  [3660, "1h 1m", "1 hour 1 minute"],
  [7140, "1h 59m", "1 hour 59 minutes"],
  [7200, "2h 0m", "2 hours"],
  [86399, "23h 59m", "23 hours 59 minutes"],
  [86400, "1d 0h", "1 day"],
  [90000, "1d 1h", "1 day 1 hour"],
];

test("formatToParts names the same instant in each requested timezone", () => {
  const options = {
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    hour12: false,
  };
  const instant = "2026-12-05T20:02:00Z";

  assert.deepEqual(formatToParts(instant, options, "Asia/Tokyo"), {
    month: "12",
    literal: ":",
    day: "06",
    year: "2026",
    hour: "05",
    minute: "02",
  });
  assert.deepEqual(formatToParts(instant, options, "America/New_York"), {
    month: "12",
    literal: ":",
    day: "05",
    year: "2026",
    hour: "15",
    minute: "02",
  });
});

test("formatToParts uses UTC rather than the host timezone for an invalid zone", () => {
  const instant = "2026-12-05T20:02:00Z";
  assert.deepEqual(
    formatToParts(instant, { year: "numeric", month: "2-digit", day: "2-digit" }, "Not/AZone"),
    formatToParts(instant, { year: "numeric", month: "2-digit", day: "2-digit" }, "UTC"),
  );
});

test("a minute boundary is a minute boundary for the eye and for the ear", () => {
  for (const [seconds, text, label] of DURATION_BOUNDARIES) {
    assert.deepEqual(accessibleDuration(seconds), { text, label }, `at ${seconds}s`);
    assert.equal(duration(seconds), text, `at ${seconds}s`);
  }
});

test("the spoken form is words, never the compact abbreviation read letter by letter", () => {
  for (const [seconds, , label] of DURATION_BOUNDARIES) {
    assert.match(label, /^\d+ (second|minute|hour|day)s?( \d+ (second|minute|hour|day)s?)*$/, `at ${seconds}s: ${label}`);
  }
});

test("one of a thing is singular and two are not", () => {
  assert.equal(accessibleDuration(60).label, "1 minute");
  assert.equal(accessibleDuration(120).label, "2 minutes");
  assert.equal(accessibleDuration(3600).label, "1 hour");
  assert.equal(accessibleDuration(7200).label, "2 hours");
  assert.equal(accessibleDuration(86400).label, "1 day");
  assert.equal(accessibleDuration(172800).label, "2 days");
  assert.equal(accessibleDuration(3660).label, "1 hour 1 minute");
  assert.equal(accessibleDuration(7320).label, "2 hours 2 minutes");
});

test("a usage line is readable on the page and sayable out loud at the same time", () => {
  const top = topApps([
    { package_name: "com.zhiliaoapp.musically", foreground_seconds: 3900 },
    { package_name: "com.mojang.minecraftpe", foreground_seconds: 900 },
  ]);
  assert.deepEqual(top.map((app) => app.label), ["TikTok", "Minecraft"]);
  assert.deepEqual(top.map((app) => accessibleDuration(app.seconds)), [
    { text: "1h 5m", label: "1 hour 5 minutes" },
    { text: "15m", label: "15 minutes" },
  ]);
});

test("a deadline seconds away is singular, and one that arrived is expired", () => {
  assert.equal(timeUntil("2026-12-05T12:00:01Z", NOON_UTC), "in 1 second");
  assert.equal(timeUntil("2026-12-05T12:00:30Z", NOON_UTC), "in 30 seconds");
  // Exactly now, and everything after it, has already expired: "in 0 seconds" is not a
  // sentence anyone should read about a pairing code.
  assert.equal(timeUntil("2026-12-05T12:00:00Z", NOON_UTC), "already expired");
  assert.equal(timeUntil("2026-12-05T11:59:59Z", NOON_UTC), "already expired");
  assert.equal(timeUntil("2026-12-01T12:00:00Z", NOON_UTC), "already expired");
});

test("a missing or nonsense deadline says so rather than inventing a number", () => {
  assert.equal(timeUntil("", NOON_UTC), "unknown");
  assert.equal(timeUntil(null, NOON_UTC), "unknown");
  assert.equal(timeUntil(undefined, NOON_UTC), "unknown");
  assert.equal(timeUntil("next Tuesday", NOON_UTC), "unknown");
  assert.equal(relativeTime("next Tuesday", NOON_UTC), "unknown");
});

test("the countdown never rounds a deadline up into more time than it has", () => {
  assert.equal(timeUntil("2026-12-05T12:00:59Z", NOON_UTC), "in 59 seconds");
  assert.equal(timeUntil("2026-12-05T12:01:30Z", NOON_UTC), "in 1 minute");
  assert.equal(timeUntil("2026-12-05T12:59:59Z", NOON_UTC), "in 59 minutes");
  assert.equal(timeUntil("2026-12-05T13:29:59Z", NOON_UTC), "in 1 hour");
  assert.equal(timeUntil("2026-12-06T11:59:59Z", NOON_UTC), "in 23 hours");
});

test("a future timestamp is described as time left, from the clock it was handed", () => {
  // If relativeTime() reached for Date.now() for its future branch, these would drift
  // with the wall clock instead of with the argument.
  assert.equal(relativeTime("2026-12-05T12:15:00Z", NOON_UTC), "in 15 minutes");
  assert.equal(relativeTime("2026-12-05T12:15:00Z", new Date(NOON_UTC)), "in 15 minutes");
  assert.equal(timeUntil("2026-12-05T12:15:00Z", NOON_UTC), "in 15 minutes");
  assert.equal(relativeTime("2026-12-05T11:45:00Z", NOON_UTC), "15 minutes ago");
  assert.equal(relativeTime("2026-12-05T11:59:30Z", NOON_UTC), "just now");
});

test("the same instant is two different calendar days on either side of midnight", () => {
  // 07:30 UTC on the 6th is 23:30 on the 5th in Los Angeles. This is the bug the portal
  // shipped: the device page asked for the UTC day and reported "No usage" for a phone
  // that had already reported its morning.
  const lateEveningPacific = "2026-12-06T07:30:00Z";
  assert.equal(todayInZone("America/Los_Angeles", lateEveningPacific), "2026-12-05");
  assert.equal(todayInZone("UTC", lateEveningPacific), "2026-12-06");
  assert.equal(absoluteTime(lateEveningPacific, "America/Los_Angeles"), "Dec 5, 2026, 11:30 PM");
  assert.equal(absoluteTime(lateEveningPacific, "UTC"), "Dec 6, 2026, 7:30 AM");
});

test("the day boundary survives both daylight-saving switches", () => {
  // Spring forward (2026-03-08) and fall back (2026-11-01): the same local hour either
  // side of the switch, so a fixed-offset implementation is an hour wrong on one of each.
  const beforeSpringForward = "2026-03-09T06:30:00Z"; // 23:30 on 8 March, PDT
  assert.equal(todayInZone("America/Los_Angeles", beforeSpringForward), "2026-03-08");
  assert.equal(todayInZone("UTC", beforeSpringForward), "2026-03-09");
  assert.equal(absoluteTime(beforeSpringForward, "America/Los_Angeles"), "Mar 8, 2026, 11:30 PM");

  const afterFallBack = "2026-11-02T07:30:00Z"; // 23:30 on 1 November, PST
  assert.equal(todayInZone("America/Los_Angeles", afterFallBack), "2026-11-01");
  assert.equal(todayInZone("UTC", afterFallBack), "2026-11-02");
  assert.equal(absoluteTime(afterFallBack, "America/Los_Angeles"), "Nov 1, 2026, 11:30 PM");
});

test("midnight and noon do not come out as '0:00 AM' or '24:00'", () => {
  assert.equal(absoluteTime("2026-12-05T08:00:00Z", "UTC"), "Dec 5, 2026, 8:00 AM");
  assert.equal(absoluteTime("2026-12-05T08:00:00Z", "America/Los_Angeles"), "Dec 5, 2026, 12:00 AM");
  assert.equal(absoluteTime("2026-12-05T20:00:00Z", "America/Los_Angeles"), "Dec 5, 2026, 12:00 PM");
  assert.equal(absoluteTime("2026-12-31T23:59:00Z", "UTC"), "Dec 31, 2026, 11:59 PM");
});

test("a zone the phone no longer has falls back to UTC, not to the server's zone", () => {
  const when = "2026-12-06T07:30:00Z";
  for (const bogus of ["Not/AZone", "Pacific Time", "GMT+99", "  "]) {
    assert.equal(todayInZone(bogus, when), todayInZone("UTC", when), `zone ${JSON.stringify(bogus)}`);
    assert.equal(absoluteTime(when, bogus), absoluteTime(when, "UTC"), `zone ${JSON.stringify(bogus)}`);
  }
  // No zone at all is different from a wrong one: it means "wherever this process is",
  // which is what the portal does when the phone never reported a zone.
  assert.equal(todayInZone("", when), todayInZone(undefined, when));
});

test("todayInLocalZone keeps the (when, zone) order its call sites pass", () => {
  assert.equal(todayInLocalZone("2026-12-06T07:30:00Z", "America/Los_Angeles"), "2026-12-05");
  assert.equal(todayInLocalZone(new Date("2026-12-06T07:30:00Z"), "UTC"), "2026-12-06");
  assert.match(todayInLocalZone(undefined, "UTC"), /^\d{4}-\d{2}-\d{2}$/);
  assert.match(todayInLocalZone(), /^\d{4}-\d{2}-\d{2}$/);
  assert.equal(todayInLocalZone("not a date", "UTC"), "");
});

test("every known package has a real name and no bundle id is listed twice", () => {
  const seen = new Set();
  for (const [pkg, label] of KNOWN_PACKAGES) {
    assert.ok(!seen.has(pkg), `duplicate bundle id would silently win last: ${pkg}`);
    seen.add(pkg);
    assert.match(pkg, /^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$/, `not a bundle id: ${pkg}`);
    assert.ok(label.trim().length >= 1, `label too short for ${pkg}`);
    assert.equal(label, label.trim(), `label has stray whitespace: ${pkg}`);
    assert.doesNotMatch(label, /\.$/, `label reads like a sentence: ${pkg}`);
    assert.equal(prettifyPackage(pkg), label, `map and prettifyPackage disagree for ${pkg}`);
  }
  assert.ok(KNOWN_PACKAGES.length > 60, "the map is meant to recognise a child's phone, not a demo");
});

test("the apps a child's phone actually reports read as their names", () => {
  const expected = [
    ["com.android.chrome", "Chrome"],
    ["org.mozilla.firefox", "Firefox"],
    // Without the map this one is "Sbrowser" — the reason the packaging-noise walk exists.
    ["com.sec.android.app.sbrowser", "Samsung Internet"],
    ["org.thoughtcrime.securesms", "Signal"],
    ["com.google.android.apps.messaging", "Messages"],
    ["com.google.android.apps.youtube.kids", "YouTube Kids"],
    ["com.spotify.music", "Spotify"],
    ["com.mojang.minecraftpe", "Minecraft"],
    ["com.roblox.client", "Roblox"],
    ["com.samsung.android.dialer", "Phone"],
    ["com.google.android.dialer", "Phone"],
    ["com.teslacoilsw.launcher", "Nova Launcher"],
    ["com.android.settings", "Settings"],
  ];
  for (const [pkg, label] of expected) assert.equal(prettifyPackage(pkg), label, pkg);
});

test("an unknown package loses its reverse-dns address and nothing else", () => {
  assert.equal(prettifyPackage("com.acme.photo_editor"), "Photo editor");
  assert.equal(prettifyPackage("org.example.myapp"), "Myapp");
  assert.equal(prettifyPackage("net.someone.chess-club"), "Chess club");
  assert.equal(prettifyPackage("io.github.someone.timer"), "Timer");
  assert.equal(prettifyPackage("android.provider.telephony"), "Telephony");
  assert.equal(prettifyPackage("uk.co.example.widget"), "Widget");
});

test("no label is ever a reverse-dns fragment", () => {
  for (const pkg of [
    "com.acme.photo_editor",
    "org.example.myapp",
    "net.someone.chess-club",
    "io.github.someone.timer",
    "android.provider.telephony",
    "com.example.game.app",
  ]) {
    assert.doesNotMatch(prettifyPackage(pkg), /^(com|org|net|io|android)\b/i, pkg);
  }
});

test("packaging noise at the end of a bundle id is stepped over", () => {
  assert.equal(prettifyPackage("com.example.game.app"), "Game");
  assert.equal(prettifyPackage("com.example.mobile"), "Example");
  assert.equal(prettifyPackage("com.example.client"), "Example");
  assert.equal(prettifyPackage("com.google.android"), "Google");
});

test("a package with nothing but an address is still readable", () => {
  assert.equal(prettifyPackage("com.example"), "Example");
  assert.equal(prettifyPackage("com."), "Com");
  assert.equal(prettifyPackage("chrome"), "Chrome");
  assert.equal(prettifyPackage(""), "");
  assert.equal(prettifyPackage(null), "");
  assert.equal(prettifyPackage(undefined), "");
});

test("the usage line uses the expanded map and still prefers the label the phone sent", () => {
  const rows = [
    { package_name: "com.google.android.apps.youtube.kids", foreground_seconds: 7200 },
    { package_name: "com.example.chess_club", foreground_seconds: 1800 },
  ];
  assert.deepEqual(topApps(rows).map((app) => app.label), ["YouTube Kids", "Chess club"]);
  assert.equal(
    topApps(rows, { labels: { "com.google.android.apps.youtube.kids": "Kids YouTube" } })[0].label,
    "Kids YouTube",
  );
});
