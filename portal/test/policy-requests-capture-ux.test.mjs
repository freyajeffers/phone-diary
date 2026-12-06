// @ts-check
// W01-05 Stream C, second half (KB-W01-05B): a refused policy is a page you can fix.
//
// The defect this half pins down: a capture interval outside its range was already
// refused rather than quietly saved, but the refusal itself was wrong three ways. It
// re-rendered the *limits* page even when the form was the advanced collection editor;
// it put every problem in one paragraph at the top of the page instead of beside the
// field; and it rebuilt the form from the last published revision, so the number she had
// just typed was replaced by the old one while the sentence complained about the new one.
//
// `index.js` starts a server at import time and cannot be imported by a test, so the
// route shape is pinned as a source contract here. The live behaviour — a 400 that is
// the advanced page, with her value still in it and nothing published — is in `e2e.sh`,
// because a status code is only true when something answers it.

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";

import { policyProblemsSentence } from "../src/lib/policy-errors.js";
import { advancedPolicyPage, policyPage } from "../src/views.js";

const here = dirname(fileURLToPath(import.meta.url));
const source = readFileSync(join(here, "../src/index.js"), "utf8");

const family = { id: "f1", name: "Household" };
const device = {
  id: "d1",
  family_id: "f1",
  nickname: "Maddie phone",
  model: "Pixel 7a",
  policy_state: "active",
  last_seen_at: "2026-12-05T12:00:00.000Z",
};

/** A form as `c.get("formBody")` presents one: `get` answers null for what was not posted. */
/** @param {Record<string, string | string[]>} [entries] */
const form = (entries = {}) => ({
  get: (/** @type {string} */ name) => (name in entries ? entries[name] : null),
  getAll: (/** @type {string} */ name) => {
    if (!(name in entries)) return [];
    const value = entries[name];
    return Array.isArray(value) ? value : [value];
  },
  has: (/** @type {string} */ name) => name in entries,
});

const revision = (body = {}) => ({
  revision: 2,
  body,
  published_at: "2026-12-05T11:00:00.000Z",
  signing_key_id: "local-dev-1",
});

const storedCapture = {
  screen_text_seconds: 10,
  app_open_seconds: 10,
  usage_reseed_seconds: 600,
  sync_minutes: 15,
  location_seconds: 900,
};

const advanced = (overrides = {}) =>
  advancedPolicyPage({
    device,
    family,
    policy: { current_revision: 2 },
    revision: revision({ rules: { capture: storedCapture, collection: { required: [] } } }),
    email: "parent@example.com",
    csrf: "csrf",
    ...overrides,
  });

const limits = (overrides = {}) =>
  policyPage({
    device,
    family,
    policy: { current_revision: 2 },
    revision: revision({ rules: { apps: [{ package: "com.example.app", daily_budget_seconds: 1800 }] } }),
    email: "parent@example.com",
    csrf: "csrf",
    installedApps: [{ package: "com.example.app", label: "Example" }],
    ...overrides,
  });

/** The text of one route handler, from its registration to the closing `});`. */
/** @param {string} marker */
function route(marker) {
  const start = source.indexOf(marker);
  assert.ok(start >= 0, `${marker} should exist`);
  const end = source.indexOf("\n});", start);
  assert.ok(end > start, `${marker} should end with });`);
  return source.slice(start, end + 4);
}

/* -------------------------------------------------------------------------- */
/* T38: a refused publish comes back as the page it was submitted from        */
/* -------------------------------------------------------------------------- */

test("a refused interval returns the advanced page, not the limits page", () => {
  const problems = [
    { field: "capture_screen_text", key: "screen_text_seconds", message: "Screen text interval must be between 5 and 600 seconds" },
  ];
  const html = advanced({
    draftBody: { rules: { capture: { screen_text_seconds: 10 }, collection: { required: [] } } },
    draft: form({ capture_screen_text: "4", capture_sync: "15", capture_location_minutes: "15" }),
    problems,
    error: policyProblemsSentence(problems),
  });

  // The page she was using: the interval fieldset is there, the limits button is not.
  assert.match(html, /How often the phone reports/);
  assert.doesNotMatch(html, /Publish these limits/);
  // The number she typed, not the stored 10 beside a sentence about her 4.
  assert.match(html, /name="capture_screen_text"[^>]*value="4"/);
  // The sentence stays, and it is also beside the field it is about.
  assert.match(html, /Screen text interval must be between 5 and 600 seconds/);
  assert.match(html, /id="capture_screen_text-error"/);
  assert.match(html, /aria-describedby="capture_screen_text-error"/);
});

test("a refused value does not hide the values that were fine", () => {
  // The route re-renders from the draft document, so a valid interval is in the body;
  // this checks the page reads it rather than the stored revision (15 → 30).
  const html = advanced({
    draftBody: { rules: { capture: { ...storedCapture, sync_minutes: 30 }, collection: { required: [] } } },
    draft: form({ capture_sync: "30" }),
  });
  assert.match(html, /name="capture_sync"[^>]*value="30"/);
});

test("the location interval keeps the minutes she typed, and says what is wrong", () => {
  const problems = [
    { field: "capture_location_minutes", key: "location_seconds", message: "Location interval must be between 1 and 1440 minutes" },
  ];
  const html = advanced({
    draftBody: { rules: { capture: { ...storedCapture }, collection: { required: [] } } },
    draft: form({ capture_location_minutes: "0" }),
    problems,
  });
  assert.match(html, /name="capture_location_minutes"[^>]*value="0"/);
  assert.match(html, /id="capture_location_minutes-error"/);
  assert.match(html, /Location interval must be between 1 and 1440 minutes/);
});

test("the device-owner block survives the refusal, with the choices she made", () => {
  // v0.5.8: `deviceOwnerFieldsHtml` and the opaque collection tokens are the contract.
  const draftBody = {
    rules: {
      capture: storedCapture,
      collection: { required: ["screen_text", "location_precise"] },
    },
    device_owner: {
      hardening_profile: "strict",
      lock_tethering: true,
      lock_factory_reset: true,
      focus_lock_task: { enabled: true, packages: ["com.example.study"], schedule: { start: "08:30", end: "10:15" } },
      always_on_vpn: { package: "com.example.vpn", lockdown: true, allowlist: ["com.example.sync"] },
      frp_account_ids: ["parent@example.test"],
    },
  };
  const html = advanced({ draftBody, draft: form({ section: "advanced" }) });

  assert.match(html, /Managed device controls/);
  assert.match(html, /name="device_owner_lock_tethering"/);
  assert.match(html, /name="device_owner_lock_factory_reset"/);
  assert.match(html, /value="08:30"/);
  assert.match(html, /com\.example\.vpn/);
  assert.match(html, /parent@example\.test/);
  // Opaque tokens, never the category names, and both boxes are ticked from the draft.
  assert.match(html, /value="collection_6" checked/);
  assert.match(html, /value="collection_7" checked/);
});

test("the raw box keeps the text that would not parse", () => {
  // HTML-escaped, which the browser decodes back into the box: what matters is that the
  // pasted document is still there to edit rather than a blank textarea.
  const html = advanced({ draft: form({ raw_body: '{"rules": {"apps": [}' }) });
  assert.match(html, /<textarea name="raw_body"[^>]*>\{&quot;rules&quot;: \{&quot;apps&quot;: \[\}<\/textarea>/);
});

test("a refused app limit keeps the minutes on the row, ticked", () => {
  const problems = [
    { field: "minutes_com_example_app", message: "minutes for com.example.app must be between 0 and 1440" },
  ];
  const html = limits({
    draftBody: { rules: { apps: [] } },
    draft: form({ pick_com_example_app: "on", minutes_com_example_app: "9999" }),
    problems,
    error: policyProblemsSentence(problems),
  });

  assert.match(html, /id="app-com_example_app"/);
  assert.match(html, /name="pick_com_example_app" checked/);
  assert.match(html, /name="minutes_com_example_app"[^>]*value="9999"/);
  assert.match(html, /id="minutes_com_example_app-error"/);
  assert.match(html, /Publish these limits/);
});

test("a page that was not refused renders the stored document and no field errors", () => {
  const html = limits();
  assert.match(html, /name="minutes_com_example_app"[^>]*value="30"/);
  assert.match(html, /name="pick_com_example_app" checked/);
  assert.doesNotMatch(html, /field-error/);
  assert.doesNotMatch(html, /aria-invalid/);
});

test("a field problem is a sentence in the summary, never [object Object]", () => {
  const sentence = policyProblemsSentence([
    { field: "capture_sync", key: "sync_minutes", message: "Check-in interval must be between 15 and 240 minutes" },
    "minutes for com.example.app must be between 0 and 1440",
    { field: "capture_sync", key: "sync_minutes", message: "Check-in interval must be between 15 and 240 minutes" },
  ]);
  assert.equal(sentence, "Check-in interval must be between 15 and 240 minutes; minutes for com.example.app must be between 0 and 1440");
  assert.doesNotMatch(sentence, /object Object/);
});

/* -------------------------------------------------------------------------- */
/* The route that renders it                                                  */
/* -------------------------------------------------------------------------- */

test("the policy route re-renders the half it was posted to, with the draft", () => {
  const handler = route('app.post("/f/:familyId/devices/:deviceId/policy"');
  assert.match(handler, /const advanced = section === "advanced" \|\| rawBody\.length > 0/);
  assert.match(handler, /advancedPolicyPage\(shared\)/);
  assert.match(handler, /draftBody: parsed, draft: form, problems/);
  assert.match(handler, /policySignFailureMessage\(signResult\.reason\), draftBody: parsed, draft: form/);
  assert.match(handler, /c\.redirect\(`\$\{pagePath\}\?ok=published`, 303\)/);
});
