// The school-calendar page: what a parent sees before and after an import.
//
// The parser is tested on its own; this asserts the page that carries its answer. The
// failure this guards against is a page that looks configured while the signed policy
// says something else — so every sentence here is read back from the document the phone
// would receive, not from the draft the parent posted.

import assert from "node:assert/strict";
import test from "node:test";

import { schoolCalendarPage } from "../src/views.js";

const family = { id: "fam1", name: "Winslow household" };
const device = { id: "dev1", nickname: "Freya's phone" };
const email = "parent@example.com";
const csrf = "csrf-token";

const baseBody = {
  rules: { apps: [], exceptions: [{ kind: "emergency_calling" }] },
  device_owner: { auto_update: true, focus_enabled: true },
};

function revisionWith(calendar) {
  return {
    revision: 3,
    body: { ...baseBody, device_owner: { ...baseBody.device_owner, ...(calendar === undefined ? {} : { calendar }) } },
  };
}

function render(options = {}) {
  return schoolCalendarPage({
    device,
    family,
    revision: revisionWith(undefined),
    email,
    csrf,
    ...options,
  });
}

test("a phone with no calendar offers the import and says what will be signed", () => {
  const html = render();
  assert.match(html, /Import a calendar/);
  assert.match(html, /nothing is fetched from a calendar service/);
  assert.match(html, /<textarea name="ics"/);
  // No table and no remove control until something was imported.
  assert.doesNotMatch(html, /What the signed policy already carries/);
  assert.doesNotMatch(html, /Remove the imported calendar/);
});

test("an imported calendar lists every exception with its kind and dismissal", () => {
  const html = render({
    revision: revisionWith({
      v: 1,
      source: "school_district",
      imported_at: "2026-08-01T12:00:00.000Z",
      early_release_end: "12:30",
      exceptions: [
        { kind: "no_school", start: "2026-11-26", end: "2026-11-27", start_time: null, end_time: null, summary: "Thanksgiving" },
        { kind: "early_release", start: "2026-12-11", end: "2026-12-11", start_time: "11:30", end_time: "12:30", summary: "Early Release" },
      ],
    }),
  });
  assert.match(html, /2 exceptions imported, covering 2 school days/);
  assert.match(html, /2026-11-26 – 2026-11-27/);
  assert.match(html, /No school/);
  assert.match(html, /Early release/);
  assert.match(html, /Ends 12:30/);
  assert.match(html, /Remove the imported calendar/);
  assert.match(
    html,
    /<details class="confirm">[\s\S]*?<summary>Remove the imported calendar<\/summary>[\s\S]*?<p class="meta">[\s\S]*?removing the calendar publishes one\.[\s\S]*?<\/p>[\s\S]*?<form method="post" action="\/f\/fam1\/devices\/dev1\/calendar"[\s\S]*?<input type="hidden" name="csrf" value="csrf-token">[\s\S]*?<input type="hidden" name="action" value="clear">[\s\S]*?<button type="submit" class="secondary">Confirm removing the imported calendar<\/button>[\s\S]*?<\/form>[\s\S]*?<\/details>/,
  );
  assert.doesNotMatch(html, /\son[a-z]+=/i);
  assert.doesNotMatch(html, /\sstyle=/i);
});

test("a refused import keeps the parent's text and names each problem", () => {
  const html = render({
    error: "That calendar could not be imported.",
    problems: ["That is not an iCalendar file: it has no BEGIN:VCALENDAR line."],
    draftIcs: "BEGIN:VEVENT",
    draftEarlyEnd: "12:30",
  });
  assert.match(html, /role="alert"/);
  assert.match(html, /has no BEGIN:VCALENDAR line/);
  // The draft is preserved so re-pasting is not required.
  assert.match(html, /BEGIN:VEVENT/);
  assert.match(html, /value="12:30"/);
});

test("a phone with no managed-device block cannot import, and is told why", () => {
  const html = render({
    revision: { revision: 1, body: { rules: baseBody.rules } },
  });
  assert.match(html, /has no managed-device block yet/);
  assert.match(html, /aria-describedby="calendar-needs-managed"/);
});

test("the page states the precedence the phone applies", () => {
  const html = render();
  assert.match(html, /one-tap snow or sick day first, then this calendar/);
  assert.match(html, /Emergency\s+calling is never affected/);
});

test("the import form carries a csrf token and no inline handler", () => {
  const html = render();
  const forms = html.match(/<form[\s\S]*?<\/form>/g) ?? [];
  assert.ok(forms.length >= 1);
  for (const form of forms) {
    assert.match(form, /name="csrf"/);
    assert.doesNotMatch(form, /\son[a-z]+=/i);
  }
});

test("an all-day early release says it shortens nothing until a time is chosen", () => {
  const html = render({
    revision: revisionWith({
      exceptions: [{ kind: "early_release", start: "2026-12-11", end: "2026-12-11", start_time: null, end_time: null, summary: "Early Release" }],
    }),
  });
  assert.match(html, /No default early-release time is set/);
  assert.match(html, /No dismissal time/);
});
