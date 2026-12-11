// @ts-check
// The break-glass section and its result page, as markup.
//
// The a11y gates render both through `test/a11y/pages.mjs`; what is checked here is the
// contract a browser gate cannot see: the CSRF token travels with every form, the digits
// are the only thing that gets to be large, a phone without a seed is told so instead of
// being offered a form that would fail, and the route renders the code instead of putting
// it in a URL.

import { readFileSync } from "node:fs";
import { test } from "node:test";
import assert from "node:assert/strict";

import { breakglassPage, breakGlassSection } from "../src/views/breakglass.js";

const family = { id: "fam1", name: "Winslow household" };
const device = { id: "dev1", nickname: "Freya's phone" };
const registered = {
  registered: true,
  created_at: "2026-12-06T17:00:00Z",
  rotated_at: null,
  digits: 8,
  period_seconds: 30,
};

/** @param {string} path */
const source = (path) => readFileSync(new URL(`../src/${path}`, import.meta.url), "utf8");

test("the section offers every scope with a label, and carries the CSRF token", () => {
  const html = breakGlassSection({ device, family, csrf: "csrf-token", status: registered });

  assert.match(html, /<input type="hidden" name="csrf" value="csrf-token">/);
  assert.match(html, /<label for="breakglass_scope">What the code is for<\/label>/);
  assert.match(html, /<select id="breakglass_scope" name="scope">/);
  for (const scope of ["bonus_30m", "dns_pause_15m", "exit_focus", "unenroll"]) {
    assert.match(html, new RegExp(`<option value="${scope}">`), `${scope} is not offered`);
  }
  assert.match(html, /action="\/f\/fam1\/devices\/dev1\/breakglass"/);
});

test("a phone without a seed says so and offers no form", () => {
  const html = breakGlassSection({ device, family, csrf: "csrf-token", status: { registered: false } });

  assert.match(html, /has not set up an offline code yet/);
  assert.doesNotMatch(html, /<form/, "a form that can only fail is worse than a sentence");
});

test("a refusal appears beside the form that caused it", () => {
  const html = breakGlassSection({
    device,
    family,
    csrf: "csrf-token",
    status: registered,
    error: "That phone has not set up an offline code yet.",
  });

  assert.match(html, /role="alert"/);
  assert.ok(html.indexOf("role=\"alert\"") < html.indexOf("<form"), "the refusal comes before the form");
});

test("a removed phone takes no codes", () => {
  const html = breakGlassSection({ device, family, csrf: "csrf-token", status: registered, readOnly: true });

  assert.match(html, /takes no new codes/);
  assert.doesNotMatch(html, /<form/);
});

test("the result page leads with the digits and names what they are for", () => {
  const html = breakglassPage({
    device,
    family,
    csrf: "csrf-token",
    scope: "dns_pause_15m",
    code: "29611199",
    digits: 8,
    expiresAt: new Date().toISOString(),
  });

  assert.match(html, /<h1>Parent code for Freya&#39;s phone<\/h1>/);
  assert.match(html, /<p class="breakglass-code" aria-label="Parent code, 8 digits">29611199<\/p>/);
  assert.match(html, /Pause the phone for 15 minutes/);
  assert.match(html, /<input type="hidden" name="csrf" value="csrf-token">/);
  assert.match(html, /Get a fresh code/);
});

test("the result page does not wrap itself in a second main", () => {
  const html = breakglassPage({
    device,
    family,
    csrf: "csrf-token",
    scope: "bonus_30m",
    code: "36230274",
    expiresAt: new Date().toISOString(),
  });

  assert.doesNotMatch(html, /<main/, "layout() already supplies the only main");
  assert.equal((html.match(/<h1>/g) ?? []).length, 1);
});

test("the route derives, renders, and never redirects with a code", () => {
  const route = source("routes/device.js");

  assert.match(route, /deriveBreakglassCode\(client, device\.id, scope\)/);
  assert.match(route, /c\.header\("Cache-Control", "no-store"\)/);
  assert.match(route, /body: breakglassPage\(/);
  assert.doesNotMatch(route, /redirect\([^)]*code/, "a one-use code must not travel in a query string");
});

test("the route derives only after the one central CSRF guard has passed", () => {
  const route = source("routes/device.js");
  const handler = route.slice(route.indexOf("export async function postDeviceBreakglass"));

  // The token comparison is not in this handler: `csrfGuard` in routes/middleware.js
  // decides every mutating request before routing, which is what makes a route unable to
  // forget it. A second, weaker copy is what this forbids coming back.
  assert.doesNotMatch(handler, /formValue\(c, "csrf"\)/);
  assert.doesNotMatch(handler, /getCookie\(c, config\.csrfCookie\)/);
  assert.match(handler, /deviceInFamily\(client, family/);
  assert.match(handler, /deriveBreakglassCode\(client, device\.id, scope\)/);
});

test("the device page draws the section only when it knows whether a seed exists", () => {
  const page = source("views/pages-device.js");

  assert.match(page, /breakglass \? breakGlassSection\(\{/);
});

test("the route is registered on the app", () => {
  const index = source("index.js");
  assert.match(index, /app\.post\("\/f\/:familyId\/devices\/:deviceId\/breakglass", postDeviceBreakglass\)/);
});
