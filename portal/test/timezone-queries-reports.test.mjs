import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

import {
  deviceTimezone,
  familyTimezone,
  parsePageParam,
  parseWindowDays,
  reportDates,
} from "../src/lib/format.js";
import { getDevice, listDevices } from "../src/lib/queries.js";
import { bundle, route as routeSource } from "./source-bundle.mjs";

// Two live defects are pinned here.
//
// T50: `devices.timezone` was never selected, so every page that said "today" was
// really answering with the server's date. The device page, the live fragment and the
// diary's "yesterday" all read a column that was not in the projection.
//
// T53: the reports axis was built with `toISOString().slice(0, 10)`. At 16:02 Pacific
// that is already tomorrow, so the newest column asked for a day the phone had not
// reported and the day it had reported fell off a seven-column table.

const here = dirname(fileURLToPath(import.meta.url));
const indexSource = bundle();

/**
 * A Supabase query builder just real enough to answer two questions: what columns were
 * selected, and what row comes back. Every filter method returns the builder, and the
 * builder is thenable, because these queries are awaited at the end of the chain.
 *
 * @param {string} table
 * @param {any[]} rows
 */
function recordingClient(table, rows) {
  /** @type {string[]} */
  const selects = [];
  const builder = {
    /** @param {string} columns */
    select(columns) {
      selects.push(columns);
      return builder;
    },
    eq() {
      return builder;
    },
    neq() {
      return builder;
    },
    order() {
      return builder;
    },
    maybeSingle() {
      return Promise.resolve({ data: rows[0] ?? null, error: null });
    },
    // Awaiting the builder resolves the list, exactly like the real client.
    /** @param {(value: any) => any} resolve @param {(reason: any) => any} reject */
    then(resolve, reject) {
      return Promise.resolve({ data: rows, error: null }).then(resolve, reject);
    },
  };
  return {
    client: {
      /** @param {string} name */
      from(name) {
        assert.equal(name, table, "the projection should be asked of the devices table");
        return builder;
      },
    },
    selects,
  };
}

test("both device projections select and return the zone every 'today' is measured in", async () => {
  const timezone = "America/Los_Angeles";
  const list = recordingClient("devices", [{ id: "device-1", timezone }]);
  const listed = await listDevices(list.client, "family-1");
  const single = recordingClient("devices", [{ id: "device-1", timezone }]);
  const selected = await getDevice(single.client, "device-1");

  assert.equal(listed[0].timezone, timezone);
  assert.equal(selected.timezone, timezone);

  for (const [name, columns] of [
    ["listDevices", list.selects[0]],
    ["getDevice", single.selects[0]],
  ]) {
    assert.match(columns, /(?:^|, )timezone(?:,|$)/, `${name} must select timezone`);
  }
  // Still the projections they were, plus one column: `info` is where the phone's
  // hardware facts live and `last_seen_at` orders the reports' zone choice.
  assert.match(single.selects[0], /(?:^|, )info(?:,|$)/);
  assert.match(list.selects[0], /(?:^|, )last_seen_at(?:,|$)/);
});

test("a phone's zone is used only when Intl recognises it", () => {
  assert.equal(deviceTimezone({ timezone: "America/Los_Angeles" }), "America/Los_Angeles");
  assert.equal(deviceTimezone({ timezone: "  Europe/Berlin  " }), "Europe/Berlin");
  // An OEM build can report a human-readable name or nothing at all. Either way a page
  // must still render, and the fallback is the same on every host.
  for (const unusable of ["Pacific Time", "", "   ", "Mars/Olympus", null, 42, undefined]) {
    assert.equal(deviceTimezone({ timezone: unusable }), "UTC", `${String(unusable)} should be UTC`);
  }
  assert.equal(deviceTimezone({}), "UTC");
  assert.equal(deviceTimezone(null), "UTC");
  assert.equal(deviceTimezone(undefined), "UTC");
});

test("the family's reports follow the phone that checked in last", () => {
  const devices = [
    { timezone: "America/Los_Angeles", last_seen_at: "2026-12-05T18:00:00Z" },
    { timezone: "Europe/Berlin", last_seen_at: "2026-12-06T08:00:00Z" },
  ];
  assert.equal(familyTimezone(devices), "Europe/Berlin");
  assert.equal(familyTimezone([...devices].reverse()), "Europe/Berlin");
});

test("a device with no readable zone cannot win by being the most recent", () => {
  assert.equal(
    familyTimezone([
      { timezone: "America/Los_Angeles", last_seen_at: "2026-12-01T00:00:00Z" },
      { timezone: "Pacific Time", last_seen_at: "2026-12-06T00:00:00Z" },
    ]),
    "America/Los_Angeles",
  );
});

test("a family with no zones yet falls back to UTC", () => {
  assert.equal(familyTimezone([]), "UTC");
  assert.equal(familyTimezone(null), "UTC");
  assert.equal(familyTimezone(undefined), "UTC");
  assert.equal(familyTimezone([{ timezone: "" }, { timezone: "Pacific Time" }]), "UTC");
  // No usable timestamps: the first readable zone wins, deterministically, rather than
  // depending on an unstable sort.
  assert.equal(
    familyTimezone([
      { timezone: "Asia/Tokyo", last_seen_at: null },
      { timezone: "Europe/Berlin", last_seen_at: "not a date" },
    ]),
    "Asia/Tokyo",
  );
});

test("late evening in the Pacific is still today, not tomorrow in UTC", () => {
  // 07:30Z on Dec 6 is 23:30 PST on Dec 5 — exactly the window in which the old axis
  // asked for 2026-12-06, a day the phone had not lived through yet.
  const now = new Date("2026-12-06T07:30:00Z");
  assert.equal(now.toISOString().slice(0, 10), "2026-12-06");

  assert.deepEqual(reportDates(7, "America/Los_Angeles", now), [
    "2026-12-05",
    "2026-12-04",
    "2026-12-03",
    "2026-12-02",
    "2026-12-01",
    "2026-11-30",
    "2026-11-29",
  ]);
  // The same instant is tomorrow in UTC — which is why the zone, not the server, decides.
  assert.equal(reportDates(7, "UTC", now)[0], "2026-12-06");
});

test("the date axis crosses a year boundary without inventing a month", () => {
  // 07:30Z on Jan 1 is 23:30 PST on Dec 31: the newest column belongs to the old year.
  const dates = reportDates(7, "America/Los_Angeles", new Date("2026-01-01T07:30:00Z"));
  assert.deepEqual(dates, [
    "2025-12-31",
    "2025-12-30",
    "2025-12-29",
    "2025-12-28",
    "2025-12-27",
    "2025-12-26",
    "2025-12-25",
  ]);
});

test("a daylight-saving change neither skips nor repeats a date", () => {
  // Spring forward (2026-03-08 in the US), measured just after local midnight: the
  // previous local day is 23 hours long, and subtracting 24 hours from the instant
  // would land on March 7 — skipping March 8 entirely.
  const spring = reportDates(7, "America/Los_Angeles", new Date("2026-03-09T07:30:00Z"));
  assert.deepEqual(spring, [
    "2026-03-09",
    "2026-03-08",
    "2026-03-07",
    "2026-03-06",
    "2026-03-05",
    "2026-03-04",
    "2026-03-03",
  ]);

  // Fall back (2026-11-01), measured late on the day itself: the local day is 25 hours
  // long, and subtracting 24 hours from the instant would repeat November 1.
  const autumn = reportDates(7, "America/Los_Angeles", new Date("2026-11-02T07:30:00Z"));
  assert.deepEqual(autumn, [
    "2026-11-01",
    "2026-10-31",
    "2026-10-30",
    "2026-10-29",
    "2026-10-28",
    "2026-10-27",
    "2026-10-26",
  ]);
});

test("an unusable zone still yields a whole, well-formed axis", () => {
  const now = new Date("2026-12-06T07:30:00Z");
  assert.deepEqual(reportDates(7, "Pacific Time", now), reportDates(7, "UTC", now));
  // A caller that forgets the zone gets UTC too, never the server's `TZ`.
  assert.deepEqual(reportDates(7, undefined, now), reportDates(7, "UTC", now));
  for (const date of reportDates(30, "Mars/Olympus", now)) {
    assert.match(date, /^\d{4}-\d{2}-\d{2}$/);
  }
});

test("the axis length is bounded, and nonsense gets the default window", () => {
  const now = new Date("2026-12-06T07:30:00Z");
  assert.equal(reportDates(14, "UTC", now).length, 14);
  assert.equal(reportDates(30, "UTC", now).length, 30);
  assert.equal(reportDates(90, "UTC", now).length, 90);
  assert.equal(reportDates("14", "UTC", now).length, 14);
  // A window is a column count; zero or negative would make an empty or invalid table.
  assert.equal(reportDates(0, "UTC", now).length, 1);
  assert.equal(reportDates(-7, "UTC", now).length, 1);
  // A caller that forgot parseWindowDays() cannot ask PostgREST for a year of dates.
  assert.equal(reportDates(100000, "UTC", now).length, 366);
  assert.equal(reportDates(Number.NaN, "UTC", now).length, 7);
  assert.equal(reportDates(undefined, "UTC", now).length, 7);
});

test("only the four reported windows are accepted", () => {
  assert.equal(parseWindowDays("7"), 7);
  assert.equal(parseWindowDays("14"), 14);
  assert.equal(parseWindowDays("30"), 30);
  assert.equal(parseWindowDays("90"), 90);
  assert.equal(parseWindowDays(30), 30);
  // A repeated query parameter arrives as an array; the first value is the one shown.
  assert.equal(parseWindowDays(["14", "90"]), 14);

  for (const rejected of ["", "8", "0", "-7", "7.5", "07", "7 days", "abc", null, undefined, {}]) {
    assert.equal(parseWindowDays(rejected), 7, `${String(rejected)} should fall back to 7`);
  }
});

test("a page number is a plain positive integer or the first page", () => {
  assert.equal(parsePageParam("1"), 1);
  assert.equal(parsePageParam("12"), 12);
  assert.equal(parsePageParam(" 4 "), 4);
  assert.equal(parsePageParam(7), 7);
  assert.equal(parsePageParam(["3"]), 3);

  for (const rejected of ["0", "-2", "2.5", "1e3", "", " ", "abc", null, undefined, "٣"]) {
    assert.equal(parsePageParam(rejected), 1, `${String(rejected)} should be page 1`);
  }
  // Beyond Number.MAX_SAFE_INTEGER the offset arithmetic is no longer exact.
  assert.equal(parsePageParam("9007199254740993"), 1);
  assert.equal(parsePageParam("9007199254740991"), 9007199254740991);
});

test("the reports route builds its axis from the family zone, not from UTC", () => {
  const route = routeSource("/f/:familyId/reports");
  const handler = route.slice(0, route.indexOf("\n});"));
  // The window comes from the URL (`?days=`), the zone from the family: both are
  // inputs the request owns, and neither is the server's clock or its `TZ`.
  assert.match(handler, /const days = parseWindowDays\(c\.req\.query\("days"\)\);/);
  assert.match(handler, /const dates = reportDates\(days, familyTimezone\(devices\)\);/);
  // Comments may name the old expression to explain it; the code may not use it.
  const code = handler
    .split("\n")
    .filter((line) => !line.trim().startsWith("//"))
    .join("\n");
  assert.doesNotMatch(code, /toISOString\(\)\.slice\(0, 10\)/);
});
