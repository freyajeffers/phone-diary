// @ts-check
// W01-05 Stream C, second half (KB-W01-05B): a POST answers on its own page.
//
// Two shapes of the same defect, both of them a page a parent saw:
//
//   * a refused capture interval was already refused rather than quietly saved, but the
//     refusal re-rendered the *limits* page even when the form was the advanced editor,
//     put every problem in one paragraph at the top instead of beside the field, and
//     rebuilt the form from the last published revision — so the number she had just
//     typed was replaced by the old one while the sentence complained about the new one
//     (`T38`);
//   * answering a child's request landed on the family overview, where neither the ask
//     nor the answer is visible, from both pages that can answer one (`T39`), and a
//     capture toggle that failed answered with a 400 page that lost the controls it was
//     about (`T46`).
//
// `index.js` starts a server at import time and cannot be imported by a test, so the
// route shapes are pinned as source contracts here. The live behaviour — a 400 that is
// the advanced page, a 303 whose Location carries the flash — is in `e2e.sh`, because a
// redirect is only true when something answers it.

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";

import { policyProblemsSentence } from "../src/lib/policy-errors.js";
import { FLASH_KEYS, flashPath, timeRequestReturnTarget } from "../src/lib/ux-helpers.js";
import {
  advancedPolicyPage,
  devicePage,
  formErrorSentence,
  policyPage,
  requestsPage,
} from "../src/views.js";
import { bundle, route as routeSource } from "./source-bundle.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const source = bundle();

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

const devicePageOf = (overrides = {}) =>
  devicePage({
    device,
    policy: { current_revision: 2 },
    revision: revision({ rules: { apps: [] } }),
    usageRows: [],
    commands: [],
    family,
    email: "parent@example.com",
    csrf: "csrf",
    capabilities: [],
    required: [],
    ...overrides,
  });

/** The text of one route handler, from its registration to the closing `});`. */
/** @param {string} marker */
function route(marker) {
  const match = /^app\.(get|post)\("([^"]+)"/.exec(marker);
  assert.ok(match, `${marker} should name a route`);
  return routeSource(match[2], match[1]);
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
  assert.match(html, /aria-describedby="capture_screen_text-error(\s|")/);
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
      always_on_vpn: {
        package: "com.example.vpn",
        lockdown: true,
        allowlist: ["com.example.sync"],
        signer_sha256: "AB:CD:EF",
      },
      frp_account_ids: ["parent@example.test"],
    },
  };
  const html = advanced({ draftBody, draft: form({ section: "collection" }) });

  assert.match(html, /Managed device controls/);
  assert.match(html, /name="device_owner_lock_tethering"/);
  assert.match(html, /name="device_owner_lock_factory_reset"/);
  assert.match(html, /com\.example\.vpn/);
  assert.match(html, /parent@example\.test/);
  // Opaque tokens, never the category names, and both boxes are ticked from the draft.
  assert.match(html, /value="collection_6" checked/);
  assert.match(html, /value="collection_7" checked/);

  // Focus schedule now lives on the Schedules tab and preserves its draft there.
  const schedulesHtml = limits({ tab: "schedules", draftBody, draft: form({ section: "schedules" }) });
  assert.match(schedulesHtml, /value="08:30"/);
  assert.match(schedulesHtml, /com\.example\.study/);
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
  // 9999 is not one of the presets, so the row reopens on Exact carrying the number she
  // typed. Losing it would re-render the old limit beside a sentence about the new one.
  assert.match(html, /name="minutes_com_example_app" value="exact" checked/);
  assert.match(html, /name="minutes_exact_com_example_app"[^>]*value="9999"/);
  assert.match(html, /id="minutes_com_example_app-error"/);
  assert.match(html, /Publish these limits/);
});

test("a page that was not refused renders the stored document and no field errors", () => {
  const html = limits();
  // 1800 seconds is half an hour, and half an hour is the chip the page opens on.
  assert.match(html, /name="minutes_com_example_app" value="30" checked/);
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

test("the policy route re-renders the tab it was posted to, with the draft", () => {
  const handler = route('app.post("/f/:familyId/devices/:deviceId/policy"');
  assert.match(handler, /const activeTab = rawMode \? "collection" : normalizePolicyTab\(section\)/);
  assert.match(handler, /advancedPolicyPage\(shared\)/);
  assert.match(handler, /policyPage\(\{ \.\.\.shared, installedApps, usageOnlyApps: usedPackages, tab: activeTab \}\)/);
  assert.match(handler, /draftBody: parsed, draft: form, problems/);
  assert.match(handler, /policySignFailureMessage\(signResult\.reason\), draftBody: parsed, draft: form/);
  assert.match(handler, /c\.redirect\(appendQuery\(pagePath, "ok", "published"\), 303\)/);
});

test("a raw publish that fails to sign cannot take the editor down", () => {
  // `parsed` is whatever the raw box contained, and JSON.parse accepts null, a string
  // and an array as readily as an object. A sign failure re-renders the page from it,
  // so every shape has to render rather than answer 500 on top of the failure.
  const shapes = [null, "hello", [], { rules: null }, {
    rules: { apps: "x", capture: { location_providers: "gps" }, exceptions: "y", collection: { required: "z" } },
  }];
  for (const draftBody of shapes) {
    const draft = form({ raw_body: "{}" });
    assert.doesNotThrow(() => advanced({ draftBody, draft }), `advanced page threw for ${JSON.stringify(draftBody)}`);
    assert.doesNotThrow(() => limits({ draftBody, draft }), `limits page threw for ${JSON.stringify(draftBody)}`);
  }
});

/* -------------------------------------------------------------------------- */
/* T39: an answer goes back to the page it was given on                       */
/* -------------------------------------------------------------------------- */

const asks = [
  {
    id: "r1",
    device_id: "d1",
    package_name: "com.example.app",
    minutes_requested: 15,
    note: "one more video",
    created_at: "2026-12-05T11:55:00.000Z",
  },
];

test("the Requests form says it came from Requests", () => {
  const html = requestsPage({
    family, commands: [], devices: [device], email: "parent@example.com", csrf: "csrf", asks,
  });
  assert.match(html, /name="return_to" value="\/f\/f1\/requests"/);
});

test("the phone's own ask form says it came from the phone's page", () => {
  const html = devicePageOf({ timeRequests: asks });
  assert.match(html, /name="return_to" value="\/f\/f1\/devices\/d1"/);
});

test("an answered request comes back with the answer it got", () => {
  assert.equal(
    flashPath(timeRequestReturnTarget({ returnTo: "/f/f1/requests", familyId: "f1" }), {
      notice: FLASH_KEYS.timeRequestApproved,
    }),
    "/f/f1/requests?notice=time-request-approved",
  );
  assert.equal(
    flashPath(timeRequestReturnTarget({ returnTo: "/f/f1/devices/d1", familyId: "f1" }), {
      notice: FLASH_KEYS.timeRequestDenied,
    }),
    "/f/f1/devices/d1?notice=time-request-denied",
  );
});

test("a page that cannot show the answer is not where the answer goes", () => {
  // The overview now lists the ask and confirms the answer, so it is a destination. The
  // reports page is not: it would take a confirmation the parent needs to read somewhere
  // it is never shown.
  assert.equal(
    timeRequestReturnTarget({ returnTo: "/f/f1/reports", familyId: "f1" }),
    "/f/f1/requests",
  );
  assert.equal(
    timeRequestReturnTarget({ returnTo: "https://evil.example/f/f1/requests", familyId: "f1" }),
    "/f/f1/requests",
  );
});

test("Requests announces an approval and a refusal in different words", () => {
  const approved = requestsPage({
    family, commands: [], devices: [device], email: "parent@example.com", csrf: "csrf", asks: [], notice: FLASH_KEYS.timeRequestApproved,
  });
  assert.match(approved, /Time granted/);
  assert.match(approved, /role="status"/);

  const denied = requestsPage({
    family, commands: [], devices: [device], email: "parent@example.com", csrf: "csrf", asks: [], notice: FLASH_KEYS.timeRequestDenied,
  });
  assert.match(denied, /No time added/);
});

test("a notice nobody wrote a sentence for is not an empty green box", () => {
  const html = requestsPage({
    family, commands: [], devices: [device], email: "parent@example.com", csrf: "csrf", asks: [], notice: "not-a-key",
  });
  assert.doesNotMatch(html, /role="status"/);
});

test("every flash key a POST writes has words on the page that receives it", () => {
  // A key without a sentence renders nothing: the redirect says "done" and the page
  // says nothing at all, which is this whole file one level down. The pages are asked
  // for the sentence, not for their own status regions (the device page always has one).
  const pages = [
    [FLASH_KEYS.commandSent, devicePageOf({ notice: FLASH_KEYS.commandSent })],
    [FLASH_KEYS.captureSaved, devicePageOf({ notice: FLASH_KEYS.captureSaved })],
    [FLASH_KEYS.timeRequestApproved, requestsPage({
      family, commands: [], devices: [device], email: "parent@example.com", csrf: "csrf", asks: [], notice: FLASH_KEYS.timeRequestApproved,
    })],
    [FLASH_KEYS.timeRequestDenied, requestsPage({
      family, commands: [], devices: [device], email: "parent@example.com", csrf: "csrf", asks: [], notice: FLASH_KEYS.timeRequestDenied,
    })],
  ];
  for (const [key, html] of pages) {
    assert.match(html, /class="notice ok" role="status"/, `${key} rendered no confirmation`);
  }
  assert.match(formErrorSentence(FLASH_KEYS.captureFailed), /./);
});

/* -------------------------------------------------------------------------- */
/* T46: a capture toggle says whether it saved                                */
/* -------------------------------------------------------------------------- */

test("the phone's page announces a saved capture setting", () => {
  const html = devicePageOf({ notice: FLASH_KEYS.captureSaved });
  assert.match(html, /Capture settings saved/);
  assert.match(html, /role="status"/);
});

test("a failed capture setting says nothing changed", () => {
  assert.equal(
    formErrorSentence(FLASH_KEYS.captureFailed),
    "That capture setting was not saved. Nothing changed; try again.",
  );
  const html = devicePageOf({ error: formErrorSentence(FLASH_KEYS.captureFailed) });
  assert.match(html, /That capture setting was not saved/);
  assert.match(html, /role="alert"/);
});

/* -------------------------------------------------------------------------- */
/* The routes that write those flashes                                        */
/* -------------------------------------------------------------------------- */

test("the time-request route decides its destination from the form, not from habit", () => {
  const handler = route('app.post("/f/:familyId/time-requests/:requestId"');
  assert.match(handler, /timeRequestReturnTarget\(/);
  assert.match(handler, /flashPath\(target, \{ notice: approve \? FLASH_KEYS\.timeRequestApproved : FLASH_KEYS\.timeRequestDenied \}\)/);
  // The old target: the family overview, which lists nothing and confirms nothing.
  assert.doesNotMatch(handler, /c\.redirect\(`\/f\/\$\{family\.id\}`, 303\)/);
});

test("the capture route answers with a flash on the page it came from", () => {
  const handler = route('app.post("/f/:familyId/devices/:deviceId/capture"');
  assert.match(handler, /flashPath\(back, \{ notice: FLASH_KEYS\.captureSaved \}\)/);
  assert.match(handler, /flashPath\(back, \{ error: FLASH_KEYS\.captureFailed \}\)/);
  // A refused setting is a sentence, not a 400 page that loses the controls.
  assert.doesNotMatch(handler, /,\s*400\)/);
});
