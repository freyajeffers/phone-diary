import assert from "node:assert/strict";
import test from "node:test";

import {
  CAPTURE_INTERVAL_FIELDS,
  LOCATION_INTERVAL_FIELD,
  POLICY_SIGN_TIMEOUT_MS,
  policyProblemsSentence,
  policySignFailureMessage,
  readCaptureIntervals,
  readLocationInterval,
} from "../src/lib/policy-errors.js";
import { advancedPolicyPage } from "../src/views.js";

/** A form as `c.get("formBody")` presents one: `get` returns null for what was not posted. */
const form = (entries = {}) => ({
  get: (name) => (name in entries ? entries[name] : null),
  getAll: (name) => (name in entries ? [].concat(entries[name]) : []),
});

const advancedPage = () =>
  advancedPolicyPage({
    device: { id: "d1", nickname: "Maddie phone" },
    family: { id: "f1", name: "Household" },
    policy: { current_revision: 2 },
    revision: { revision: 2, body: { rules: { capture: {}, collection: { required: [] } } } },
    email: "parent@example.com",
    csrf: "csrf",
  });

/* -------------------------------------------------------------------------- */
/* The ranges are the phone's                                                  */
/* -------------------------------------------------------------------------- */

test("the ranges are the ones the phone itself accepts", () => {
  // android/.../guard/CapturePolicy.kt refuses the same bounds; a value that passes here
  // is one the device will use, and a policy that is "saved" but not obeyed is the bug
  // this whole file exists to prevent.
  assert.deepEqual(
    CAPTURE_INTERVAL_FIELDS.map((f) => [f.key, f.min, f.max]),
    [
      ["screen_text_seconds", 5, 600],
      ["app_open_seconds", 1, 3600],
      ["usage_reseed_seconds", 60, 3600],
      ["sync_minutes", 15, 240],
    ],
  );
  // Location is typed in minutes and stored in seconds: 1–1440 minutes is 60–86400 s.
  assert.equal(LOCATION_INTERVAL_FIELD.min, 1);
  assert.equal(LOCATION_INTERVAL_FIELD.max, 1440);
  assert.equal(LOCATION_INTERVAL_FIELD.scale, 60);
});

test("the editor renders the same bounds the check enforces", () => {
  const html = advancedPage();
  const inputs = new Map(
    [...html.matchAll(/<input\b[^>]*name="([^"]+)"[^>]*min="(\d+)"[^>]*max="(\d+)"/g)].map((m) => [m[1], [Number(m[2]), Number(m[3])]]),
  );

  for (const field of CAPTURE_INTERVAL_FIELDS) {
    assert.deepEqual(inputs.get(field.field), [field.min, field.max], `${field.field} disagrees with its input`);
  }
  assert.deepEqual(inputs.get(LOCATION_INTERVAL_FIELD.field), [1, 1440], "the location field disagrees with its input");
});

/* -------------------------------------------------------------------------- */
/* Reading the form                                                            */
/* -------------------------------------------------------------------------- */

test("a section that was not edited keeps the policy's own intervals", () => {
  // The limits page posts no capture fields at all; that is not a problem and must not
  // write zeros into a policy that has real intervals.
  const read = readCaptureIntervals(form());
  assert.deepEqual(read.values, {});
  assert.deepEqual(read.problems, []);
});

test("an empty field is 'not edited', not zero", () => {
  const read = readCaptureIntervals(form({ capture_screen_text: "", capture_sync: "   " }));
  assert.deepEqual(read.values, {});
  assert.deepEqual(read.problems, []);
});

test("an interval in range is kept, rounded to a whole unit", () => {
  const read = readCaptureIntervals(form({ capture_screen_text: "30", capture_app_open: "30.6" }));
  assert.deepEqual(read.values, { screen_text_seconds: 30, app_open_seconds: 31 });
  assert.deepEqual(read.problems, []);
});

test("the bounds themselves are accepted", () => {
  const read = readCaptureIntervals(
    form({ capture_screen_text: "5", capture_app_open: "3600", capture_usage_reseed: "60", capture_sync: "240" }),
  );
  assert.deepEqual(read.values, {
    screen_text_seconds: 5,
    app_open_seconds: 3600,
    usage_reseed_seconds: 60,
    sync_minutes: 240,
  });
  assert.deepEqual(read.problems, []);
});

test("an interval outside its range is a problem that names the field and the range", () => {
  const low = readCaptureIntervals(form({ capture_screen_text: "4" }));
  assert.equal(low.problems.length, 1);
  assert.equal(low.problems[0].field, "capture_screen_text");
  assert.equal(low.problems[0].key, "screen_text_seconds");
  assert.equal(low.problems[0].message, "Screen text interval must be between 5 and 600 seconds");
  assert.deepEqual(low.values, {}, "a refused value is not half-applied");

  const high = readCaptureIntervals(form({ capture_sync: "241" }));
  assert.equal(high.problems[0].message, "Check-in interval must be between 15 and 240 minutes");
});

test("a value that is not a number is a problem, not a zero", () => {
  // `Number("abc")` is NaN and `Number("")` is 0: the first must be refused, the second
  // is the "field not posted" case handled above.
  const read = readCaptureIntervals(form({ capture_app_open: "abc" }));
  assert.equal(read.problems.length, 1);
  assert.equal(read.problems[0].message, "App open interval must be between 1 and 3600 seconds");
  assert.deepEqual(read.values, {});
});

test("location is stored in seconds and validated in minutes", () => {
  assert.deepEqual(readLocationInterval(form({ capture_location_minutes: "12" })), { seconds: 720, problem: null });
  assert.deepEqual(readLocationInterval(form({ capture_location_minutes: "0" })).seconds, null);
  assert.equal(
    readLocationInterval(form({ capture_location_minutes: "1441" })).problem.message,
    "Location interval must be between 1 and 1440 minutes",
  );
  assert.deepEqual(readLocationInterval(form()), { seconds: null, problem: null });
  assert.deepEqual(readLocationInterval(form({ capture_location_minutes: " " })), { seconds: null, problem: null });
});

/* -------------------------------------------------------------------------- */
/* The sentence                                                                */
/* -------------------------------------------------------------------------- */

test("problems are sentences, said once each", () => {
  assert.equal(policyProblemsSentence([]), "");
  assert.equal(policyProblemsSentence(["a", "b"]), "a; b");
  assert.equal(policyProblemsSentence(["a", "a", " b "]), "a; b", "the same mistake twice reads as two mistakes");
  assert.equal(policyProblemsSentence(["", null, undefined]), "", "an empty problem is not a sentence");
});

test("a wall of problems is cut to something a page can show", () => {
  const sentence = policyProblemsSentence(Array.from({ length: 40 }, (_, i) => `problem number ${i} is quite long`));
  assert.ok(sentence.length <= 400, `sentence was ${sentence.length} characters`);
  assert.match(sentence, /\.\.\.$/, "a cut sentence says it was cut");
  assert.match(sentence, /^problem number 0/);
});

/* -------------------------------------------------------------------------- */
/* A failed publish                                                            */
/* -------------------------------------------------------------------------- */

test("each signing failure has its own sentence, and none claims success", () => {
  assert.match(policySignFailureMessage("unavailable"), /temporarily unavailable/);
  assert.match(policySignFailureMessage("timeout"), /did not answer within ten seconds/);
  assert.match(policySignFailureMessage("rejected"), /could not be signed/);
  for (const reason of ["unavailable", "timeout", "rejected", ""]) {
    assert.match(policySignFailureMessage(reason), /Nothing was published/, `${reason || "(none)"} must say so`);
  }
});

test("a reason nobody wrote a sentence for is a refusal, not a success", () => {
  assert.match(policySignFailureMessage("wat"), /could not be signed/);
  // An inherited property is not a message: a lookup that walked the prototype chain
  // would return a function here and render it into the page.
  assert.equal(typeof policySignFailureMessage("constructor"), "string");
  assert.match(policySignFailureMessage("constructor"), /could not be signed/);
});

test("a publish waits ten seconds for the signing function, not forever", () => {
  assert.equal(POLICY_SIGN_TIMEOUT_MS, 10_000);
});
