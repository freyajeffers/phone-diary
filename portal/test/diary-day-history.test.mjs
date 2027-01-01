import test from "node:test";
import assert from "node:assert/strict";
import { activityTimeline, dayNavigation, groupByDay, localDayKey, pageHref } from "../src/lib/diary-view.js";

test("groupByDay segments events into local calendar days in device timezone", () => {
  const events = [
    { event_id: "3", observed_at: "2026-12-30T03:00:00Z" }, // Dec 29 7pm PST
    { event_id: "2", observed_at: "2026-12-29T19:00:00Z" }, // Dec 29 11am PST
    { event_id: "1", observed_at: "2026-12-28T20:00:00Z" }, // Dec 28 12pm PST
  ];
  const groups = groupByDay(events, (e) => e.observed_at, "America/Los_Angeles");
  assert.equal(groups.length, 2);
  assert.equal(groups[0].day, "2026-12-29");
  assert.equal(groups[0].items.length, 2);
  assert.equal(groups[1].day, "2026-12-28");
  assert.equal(groups[1].items.length, 1);
  assert.equal(localDayKey("2026-12-30T03:00:00Z", "America/Los_Angeles"), "2026-12-29");
});

test("activityTimeline renders day headings between days", () => {
  const html = activityTimeline(
    [
      { event_id: "2", event_type: "SCREEN_ON", observed_at: "2026-12-29T18:00:00Z" },
      { event_id: "1", event_type: "SCREEN_OFF", observed_at: "2026-12-28T18:00:00Z" },
    ],
    { familyId: "fam-1", deviceId: "dev-1", timeZone: "UTC" },
  );
  assert.match(html, /class="diary-day-heading">Tuesday, December 29, 2026</);
  assert.match(html, /class="diary-day-heading">Monday, December 28, 2026</);
});

test("dayNavigation renders date picker, prev/next/all links, and preserves day in pageHref", () => {
  assert.equal(pageHref("/f/1/devices/2/diary", { day: "2026-12-25", page: 2 }), "/f/1/devices/2/diary?page=2&day=2026-12-25");
  const nav = dayNavigation({
    action: "/f/1/devices/2/diary",
    day: "2026-12-25",
    type: "calls",
    timeZone: "UTC",
  });
  assert.match(nav, /type="date" name="day" value="2026-12-25"/);
  assert.match(nav, /day=2026-12-24/);
  assert.match(nav, /All days/);
});
