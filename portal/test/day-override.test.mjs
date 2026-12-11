// A parent's one-tap snow day or sick day.
//
// The phone already gives a local override the highest precedence; this is the transport
// that presses it. Three things have to hold: the portal sends only the two words the
// backend accepts, the control appears on the calendar page (and only where a managed
// policy exists), and a refusal is a sentence rather than a dead end.

import assert from "node:assert/strict";
import test from "node:test";

import { DAY_OVERRIDE_KINDS, DAY_OVERRIDE_TTL_SECONDS, dayOverridePayload } from "../src/lib/portal-controls.js";
import { schoolCalendarPage } from "../src/views.js";
import { formErrorSentence } from "../src/views/copy.js";
import { route } from "./source-bundle.mjs";

const family = { id: "fam1", name: "Winslow household" };
const device = { id: "dev1", nickname: "Freya's phone" };
const csrf = "csrf-token";

function render({ deviceOwner = true } = {}) {
  const body = {
    rules: { apps: [] },
    ...(deviceOwner ? { device_owner: { auto_update: true, focus_enabled: true } } : {}),
  };
  return schoolCalendarPage({
    device,
    family,
    revision: { revision: 3, body },
    email: "parent@example.com",
    csrf,
  });
}

test("only the two days a district can call are accepted", () => {
  assert.deepEqual(dayOverridePayload("snow_day"), { day: "snow_day" });
  assert.deepEqual(dayOverridePayload("sick_day"), { day: "sick_day" });
  assert.deepEqual(dayOverridePayload("  SICK_DAY  "), { day: "sick_day" });
  for (const value of ["holiday", "", null, undefined, "snow", "snow-day"]) {
    assert.equal(dayOverridePayload(value), null, `${String(value)} is not a day`);
  }
  assert.deepEqual(DAY_OVERRIDE_KINDS, ["snow_day", "sick_day"]);
});

test("the command outlives a check-in cycle without lasting a day", () => {
  assert.ok(DAY_OVERRIDE_TTL_SECONDS >= 60);
  assert.ok(DAY_OVERRIDE_TTL_SECONDS <= 24 * 60 * 60);
});

test("the calendar page carries both buttons for a managed phone", () => {
  const page = render();
  assert.match(page, /action="\/f\/fam1\/devices\/dev1\/commands"/);
  assert.match(page, /name="kind" value="day_override"/);
  assert.match(page, /name="day" value="snow_day"/);
  assert.match(page, /name="day" value="sick_day"/);
  assert.match(page, /name="csrf" value="csrf-token"/);
  assert.match(page, /Snow day today/);
  assert.match(page, /Sick day today/);
});

test("the buttons explain that the override ends tomorrow", () => {
  const page = render();
  assert.match(page, /Today is not a school day/);
  assert.match(page, /starts again tomorrow/);
  assert.match(page, /calendar is left alone/);
});

test("a phone with no managed block is offered no day override", () => {
  const page = render({ deviceOwner: false });
  assert.doesNotMatch(page, /name="kind" value="day_override"/);
});

test("an unknown day is refused in words a parent can act on", () => {
  const sentence = formErrorSentence("day-override-unknown");
  assert.match(sentence, /snow day/i);
  assert.match(sentence, /sick day/i);
  assert.match(sentence, /nothing was sent/i);
});

test("the page still tells the truth about precedence", () => {
  const page = render();
  assert.match(page, /one-tap snow or sick day first/);
});

test("the command route refuses a third word and sends its own TTL", () => {
  const commands = route("/f/:familyId/devices/:deviceId/commands", "post");
  assert.match(commands, /dayOverridePayload\(formValue\(c, "day"\)\)/, "the route parses the posted word");
  assert.match(commands, /dayOverride === null[\s\S]{0,160}formErrorPath/, "an unknown word is refused before the RPC");
  assert.match(commands, /day-override-no-policy/, "a phone with no managed block is refused, as its page hides the control");
  assert.match(commands, /p_payload:[\s\S]{0,120}dayOverride/, "the day travels in the payload");
  assert.match(commands, /p_ttl_seconds:[\s\S]{0,200}DAY_OVERRIDE_TTL_SECONDS/, "a day has its own queue TTL");
});

test("a phone with no managed block is refused in words, not silence", () => {
  const sentence = formErrorSentence("day-override-no-policy");
  assert.match(sentence, /no school day to override/i);
  assert.match(sentence, /nothing|Turn on managed-device controls/i);
});
