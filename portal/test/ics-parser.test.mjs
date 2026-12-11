// The .ics importer's contract: what it accepts, what it refuses, and what it refuses
// to guess. Every refusal sentence is one a parent reads, so a test asserts it exists.

import assert from "node:assert/strict";
import test from "node:test";

import {
  ICS_LIMITS,
  describeException,
  earlyReleaseEnd,
  exceptionOn,
  parseIcs,
  schoolDaysRemoved,
  storedCalendar,
} from "../src/lib/icsParser.js";

const CRLF = "\r\n";

/** A calendar around the given VEVENT bodies. */
function ics(...events) {
  return [
    "BEGIN:VCALENDAR",
    "VERSION:2.0",
    "PRODID:-//Test District//Calendar//EN",
    "BEGIN:VTIMEZONE",
    "TZID:America/Los_Angeles",
    "END:VTIMEZONE",
    ...events,
    "END:VCALENDAR",
  ].join(CRLF);
}

function event(...lines) {
  return ["BEGIN:VEVENT", ...lines, "END:VEVENT"].join(CRLF);
}

const NOW = new Date("2026-08-01T12:00:00Z");

test("an all-day holiday becomes one no_school range", () => {
  const result = parseIcs(
    ics(
      event(
        "UID:1@district",
        "SUMMARY:Thanksgiving Holiday",
        "DTSTART;VALUE=DATE:20261126",
        "DTEND;VALUE=DATE:20261127",
      ),
    ),
    { now: NOW, timeZone: "America/Los_Angeles" },
  );

  assert.equal(result.ok, true);
  assert.equal(result.calendar.exceptions.length, 1);
  const [exception] = result.calendar.exceptions;
  assert.equal(exception.kind, "no_school");
  // DTEND is exclusive in RFC 5545: the 27th is not part of the holiday.
  assert.equal(exception.start, "2026-11-26");
  assert.equal(exception.end, "2026-11-26");
  assert.equal(exception.summary, "Thanksgiving Holiday");
});

test("a timed early release keeps its dismissal time", () => {
  const result = parseIcs(
    ics(
      event(
        "SUMMARY:Early Release Day",
        "DTSTART;TZID=America/Los_Angeles:20261125T113000",
        "DTEND;TZID=America/Los_Angeles:20261125T123000",
      ),
    ),
    { now: NOW, timeZone: "America/Los_Angeles" },
  );

  assert.equal(result.ok, true);
  const [exception] = result.calendar.exceptions;
  assert.equal(exception.kind, "early_release");
  assert.equal(exception.start_time, "11:30");
  assert.equal(exception.end_time, "12:30");
});

test("an all-day early release does not invent a dismissal time", () => {
  const result = parseIcs(
    ics(event("SUMMARY:Early Dismissal", "DTSTART;VALUE=DATE:20261125", "DTEND;VALUE=DATE:20261126")),
    { now: NOW, timeZone: "America/Los_Angeles" },
  );

  assert.equal(result.ok, true);
  const [exception] = result.calendar.exceptions;
  assert.equal(exception.kind, "early_release");
  assert.equal(exception.end_time, null);
});

test("a multi-week closure is a summer break, not a holiday", () => {
  const result = parseIcs(
    ics(event("SUMMARY:Summer Break", "DTSTART;VALUE=DATE:20260615", "DTEND;VALUE=DATE:20260815")),
    { now: NOW, timeZone: "UTC" },
  );

  assert.equal(result.ok, true);
  const [exception] = result.calendar.exceptions;
  assert.equal(exception.kind, "summer_break");
  assert.equal(exception.start, "2026-06-15");
  assert.equal(exception.end, "2026-08-14");
});

test("a recurring holiday expands over its weekly rule", () => {
  const result = parseIcs(
    ics(
      event(
        "SUMMARY:No School - Teacher Workday",
        "DTSTART;VALUE=DATE:20261005",
        "DTEND;VALUE=DATE:20261006",
        "RRULE:FREQ=WEEKLY;INTERVAL=1;COUNT=3",
      ),
    ),
    { now: NOW, timeZone: "UTC" },
  );

  assert.equal(result.ok, true);
  assert.deepEqual(
    result.calendar.exceptions.map((exception) => exception.start),
    ["2026-10-05", "2026-10-12", "2026-10-19"],
  );
});

test("a UTC timestamp is read as the district's date, not the server's", () => {
  // 04:00Z on the 26th is 20:00 on the 25th in Los Angeles: the holiday belongs to the 25th.
  const result = parseIcs(
    ics(
      event(
        "SUMMARY:School Closed",
        "DTSTART:20261126T040000Z",
        "DTEND:20261126T040000Z",
      ),
    ),
    { now: NOW, timeZone: "America/Los_Angeles" },
  );

  assert.equal(result.ok, true);
  assert.equal(result.calendar.exceptions[0].start, "2026-11-25");
});

test("a UTC timestamp on a daylight-saving change keeps its wall date", () => {
  // 2026-03-08 09:30Z is 01:30 PST — before the 02:00 spring-forward — still the 8th.
  const result = parseIcs(
    ics(event("SUMMARY:No School", "DTSTART:20260308T093000Z", "DTEND:20260308T223000Z")),
    { now: NOW, timeZone: "America/Los_Angeles" },
  );

  assert.equal(result.ok, true);
  assert.equal(result.calendar.exceptions[0].start, "2026-03-08");
});

test("folded lines are unfolded before they are read", () => {
  const folded = [
    "BEGIN:VCALENDAR",
    "BEGIN:VEVENT",
    "SUMMARY:No School - Thanksgiving",
    "  Holiday",
    "DTSTART;VALUE=DATE:20261126",
    "DTEND;VALUE=DATE:20261127",
    "END:VEVENT",
    "END:VCALENDAR",
  ].join(CRLF);

  const result = parseIcs(folded, { now: NOW });
  assert.equal(result.ok, true);
  assert.equal(result.calendar.exceptions[0].summary, "No School - Thanksgiving Holiday");
});

test("events that are not school closures are ignored, not imported", () => {
  const result = parseIcs(
    ics(
      event("SUMMARY:Picture Day", "DTSTART;VALUE=DATE:20261001", "DTEND;VALUE=DATE:20261002"),
      event("SUMMARY:PTA Meeting", "DTSTART;VALUE=DATE:20261002", "DTEND;VALUE=DATE:20261003"),
      event("SUMMARY:No School - Holiday", "DTSTART;VALUE=DATE:20261003", "DTEND;VALUE=DATE:20261004"),
    ),
    { now: NOW },
  );

  assert.equal(result.ok, true);
  assert.equal(result.events, 3);
  assert.equal(result.ignored, 2);
  assert.equal(result.calendar.exceptions.length, 1);
});

test("an EXDATE removes one occurrence", () => {
  const result = parseIcs(
    ics(
      event(
        "SUMMARY:No School",
        "DTSTART;VALUE=DATE:20261005",
        "DTEND;VALUE=DATE:20261006",
        "RRULE:FREQ=WEEKLY;COUNT=3",
        "EXDATE;VALUE=DATE:20261012",
      ),
    ),
    { now: NOW },
  );

  assert.equal(result.ok, true);
  assert.deepEqual(result.calendar.exceptions.map((entry) => entry.start), ["2026-10-05", "2026-10-19"]);
});

test("a DURATION is read as an inclusive range", () => {
  const result = parseIcs(
    ics(event("SUMMARY:Fall Break", "DTSTART;VALUE=DATE:20261010", "DURATION:P3D")),
    { now: NOW },
  );

  assert.equal(result.ok, true);
  assert.equal(result.calendar.exceptions[0].start, "2026-10-10");
  assert.equal(result.calendar.exceptions[0].end, "2026-10-12");
});

test("escaped text in a summary is read as text", () => {
  const result = parseIcs(
    ics(
      event(
        "SUMMARY:No School\\, Conference Day",
        "DTSTART;VALUE=DATE:20261102",
        "DTEND;VALUE=DATE:20261103",
      ),
    ),
    { now: NOW },
  );

  assert.equal(result.ok, true);
  assert.equal(result.calendar.exceptions[0].summary, "No School, Conference Day");
});

test("an empty upload is refused with one sentence", () => {
  const result = parseIcs("   ");
  assert.equal(result.ok, false);
  assert.equal(result.problems.length, 1);
  assert.match(result.problems[0], /empty/i);
});

test("a document without VCALENDAR is refused", () => {
  const result = parseIcs("BEGIN:VEVENT\r\nSUMMARY:No School\r\nEND:VEVENT\r\n");
  assert.equal(result.ok, false);
  assert.match(result.problems[0], /BEGIN:VCALENDAR/);
});

test("a truncated calendar is refused", () => {
  const result = parseIcs("BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nSUMMARY:No School\r\n");
  assert.equal(result.ok, false);
  assert.match(result.problems[0], /END:VCALENDAR/);
});

test("an oversized upload is refused before it is parsed", () => {
  const result = parseIcs(ics(event("SUMMARY:No School", "DTSTART;VALUE=DATE:20261126")), {
    limits: { maxBytes: 120 },
  });
  assert.equal(result.ok, false);
  assert.match(result.problems[0], /larger than/i);
});

test("too many events are refused", () => {
  const result = parseIcs(
    ics(...Array.from({ length: 6 }, (_, index) => event(`SUMMARY:No School ${index}`, "DTSTART;VALUE=DATE:20261126"))),
    { limits: { maxEvents: 5 } },
  );
  assert.equal(result.ok, false);
  assert.match(result.problems[0], /more than 5 events/i);
});

test("an unreadable start date is refused rather than skipped", () => {
  const result = parseIcs(ics(event("SUMMARY:No School", "DTSTART;VALUE=DATE:2026-11-26")));
  assert.equal(result.ok, false);
  assert.match(result.problems.join(" "), /start date/i);
});

test("an event that ends before it starts is refused", () => {
  const result = parseIcs(
    ics(event("SUMMARY:No School", "DTSTART;VALUE=DATE:20261126", "DTEND;VALUE=DATE:20261125")),
  );
  assert.equal(result.ok, false);
  assert.match(result.problems[0], /ends before it starts/i);
});

test("an unsupported recurrence is refused rather than approximated", () => {
  const result = parseIcs(
    ics(
      event(
        "SUMMARY:No School",
        "DTSTART;VALUE=DATE:20261005",
        "RRULE:FREQ=MONTHLY;COUNT=4",
      ),
    ),
  );
  assert.equal(result.ok, false);
  assert.match(result.problems[0], /does not support/i);
});

test("a recurrence that would flood the policy is refused", () => {
  const result = parseIcs(
    ics(event("SUMMARY:No School", "DTSTART;VALUE=DATE:20260101", "RRULE:FREQ=DAILY")),
    { limits: { maxExceptions: 10 } },
  );
  assert.equal(result.ok, false);
  assert.match(result.problems[0], /more exception/i);
});

test("the same range twice is imported once", () => {
  const payload = ics(
    event("SUMMARY:No School - Holiday", "DTSTART;VALUE=DATE:20261126", "DTEND;VALUE=DATE:20261127"),
    event("SUMMARY:Holiday", "DTSTART;VALUE=DATE:20261126", "DTEND;VALUE=DATE:20261127"),
  );
  const result = parseIcs(payload, { now: NOW });
  assert.equal(result.ok, true);
  assert.equal(result.calendar.exceptions.length, 1);
});

test("the stored document is the closed shape the phone reads", () => {
  const result = parseIcs(
    ics(event("SUMMARY:No School", "DTSTART;VALUE=DATE:20261126", "DTEND;VALUE=DATE:20261127")),
    { now: NOW },
  );
  assert.equal(result.ok, true);
  assert.deepEqual(Object.keys(result.calendar).sort(), [
    "early_release_end",
    "exceptions",
    "imported_at",
    "source",
    "v",
  ]);
  assert.equal(result.calendar.v, 1);
  assert.equal(result.calendar.imported_at, NOW.toISOString());
});

test("ICS_LIMITS are the published bounds", () => {
  assert.equal(ICS_LIMITS.maxBytes, 128 * 1024);
  assert.equal(ICS_LIMITS.maxExceptions, 400);
});

// ---------------------------------------------------------------------------
// Stored block, resolution, and copy
// ---------------------------------------------------------------------------

test("a stored calendar drops keys and rows the phone does not understand", () => {
  const stored = storedCalendar({
    v: 1,
    source: "school_district",
    imported_at: "2026-08-01T00:00:00.000Z",
    early_release_end: "12:30",
    exceptions: [
      { kind: "no_school", start: "2026-11-26", end: "2026-11-26", summary: "Thanksgiving" },
      { kind: "holiday_party", start: "2026-12-01", end: "2026-12-01" },
      { kind: "no_school", start: "not-a-date", end: "2026-12-02" },
      { kind: "early_release", start: "2026-11-25", end: "2026-11-24" },
    ],
    injected: true,
  });

  assert.deepEqual(stored.exceptions.map((entry) => entry.start), ["2026-11-26"]);
  assert.equal(stored.early_release_end, "12:30");
  assert.equal(stored.injected, undefined);
});

test("a missing or malformed stored calendar reads as absent", () => {
  assert.equal(storedCalendar(null), null);
  assert.equal(storedCalendar("{}"), null);
  assert.equal(storedCalendar({ v: 1 }), null);
  assert.equal(storedCalendar({ exceptions: [] }).exceptions.length, 0);
});

test("an early release outranks a closure on the same day", () => {
  const calendar = {
    exceptions: [
      { kind: "no_school", start: "2026-11-25", end: "2026-11-25" },
      { kind: "early_release", start: "2026-11-25", end: "2026-11-25", end_time: "12:30" },
    ],
  };
  assert.equal(exceptionOn(calendar, "2026-11-25").kind, "early_release");
  assert.equal(exceptionOn(calendar, "2026-11-26"), null);
});

test("the dismissal time falls back to the calendar default, then to nothing", () => {
  assert.equal(earlyReleaseEnd({ early_release_end: "12:30" }, { end_time: "11:45" }), "11:45");
  assert.equal(earlyReleaseEnd({ early_release_end: "12:30" }, {}), "12:30");
  assert.equal(earlyReleaseEnd({}, {}), null);
  assert.equal(earlyReleaseEnd({ early_release_end: "25:00" }, {}), null);
});

test("the page copy names the range and the dismissal", () => {
  assert.equal(
    describeException({ kind: "no_school", start: "2026-11-26", end: "2026-11-27" }),
    "11/26/26 – 11/27/26",
  );
  assert.equal(
    describeException({ kind: "early_release", start: "2026-11-25", end: "2026-11-25", end_time: "12:30" }),
    "11/25/26, school ends at 12:30",
  );
});

test("school days removed counts closures but not early releases", () => {
  const calendar = {
    exceptions: [
      { kind: "no_school", start: "2026-11-26", end: "2026-11-27" },
      { kind: "early_release", start: "2026-11-25", end: "2026-11-25" },
      { kind: "summer_break", start: "2026-06-15", end: "2026-06-16" },
    ],
  };
  assert.equal(schoolDaysRemoved(calendar), 4);
});
