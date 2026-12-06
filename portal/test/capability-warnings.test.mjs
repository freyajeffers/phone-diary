import assert from "node:assert/strict";
import test from "node:test";

import { devicePage } from "../src/views.js";

// What this file pins: the same missing category has three different fixes, and the page
// used to print one sentence for all of them.
//
// - the app was never allowed ("denied") -> the app's permission page;
// - the phone's own Location switch is off ("unavailable") -> the phone's settings;
// - the grant covers only "while using the app" ("location_background" denied) -> the
//   permission page's "Allow all the time" option, which nothing mentioned at all.
//
// The first two are what T49 called "distinguish permission missing from switch off"; the
// third is the silent gap that made a phone look broken while its permission page said
// location was allowed.

const base = (overrides = {}) => ({
  device: { id: "d1", nickname: "Freya phone", model: "Pixel 7a", policy_state: "active", last_seen_at: new Date().toISOString() },
  policy: { id: "p1", current_revision: 1, status: "active" },
  revision: {
    revision: 1,
    body: { rules: { apps: [] } },
    published_at: new Date().toISOString(),
    signing_key_id: "local-dev-1",
  },
  usageRows: [],
  commands: [],
  family: { id: "f1", name: "Household" },
  email: "parent@example.com",
  csrf: "csrf",
  capabilities: [],
  required: [],
  ...overrides,
});

const gapsFor = (permissionGaps, required = ["location"]) => ({
  required,
  consent_gaps: [],
  permission_gaps: permissionGaps,
  unsatisfied: permissionGaps,
  awaiting: [],
});

test("a phone whose Location switch is off is told apart from one with no permission", () => {
  const html = devicePage(
    base({
      required: ["location"],
      capabilities: [{ capability: "location", state: "unavailable" }],
      collectionGaps: gapsFor(["location"]),
    }),
  );

  // The fix is the phone's own switch, so the sentence and the remedy both say so.
  assert.match(html, /location switch is turned off for the whole phone/);
  assert.match(html, /Turn Location on for the phone itself/);
  // ...and the permission-page instruction is not offered for it.
  assert.doesNotMatch(html, /Nothing is recorded until the permission is on/);
});

test("a phone with no location permission keeps the permission-page sentence", () => {
  const html = devicePage(
    base({
      required: ["location"],
      capabilities: [{ capability: "location", state: "denied" }],
      collectionGaps: gapsFor(["location"]),
    }),
  );

  assert.match(html, /the location permission is switched off for this app/);
  assert.match(html, /Ask the child to open/);
  assert.doesNotMatch(html, /location switch is turned off/);
});

test("the switch-off sentence survives when the gap RPC is unavailable", () => {
  const html = devicePage(
    base({
      required: ["location"],
      capabilities: [{ capability: "location", state: "unavailable" }],
      collectionGapsUnavailable: true,
    }),
  );

  assert.match(html, /location — Android&#39;s location switch is turned off for the whole phone/);
});

test("a foreground-only grant is named, with the setting that fixes it", () => {
  const html = devicePage(
    base({
      required: ["location"],
      capabilities: [
        { capability: "location", state: "granted" },
        { capability: "location_background", state: "denied" },
      ],
      collectionGaps: gapsFor([]),
    }),
  );

  assert.match(html, /Android only lets this app use location while it is open/);
  assert.match(html, /allow “All the time”/);
  // The permission itself is fine, so it must not be reported as missing — and the
  // summary line must not claim full collection over a foreground-only grant.
  assert.doesNotMatch(html, /the location permission is switched off/);
  assert.doesNotMatch(html, /Everything required is being collected/);
  assert.match(html, /collected while the app is open/);
});

test("a family that collects no location is not warned about a location setting", () => {
  const html = devicePage(
    base({
      required: ["usage"],
      capabilities: [
        { capability: "location", state: "granted" },
        { capability: "location_background", state: "denied" },
        { capability: "usage_access", state: "granted" },
      ],
      collectionGaps: gapsFor([], ["usage"]),
    }),
  );

  assert.doesNotMatch(html, /Android only lets this app use location while it is open/);
});

test("a phone with no location permission gets one sentence, not two", () => {
  const html = devicePage(
    base({
      required: ["location"],
      capabilities: [
        { capability: "location", state: "denied" },
        { capability: "location_background", state: "denied" },
      ],
      collectionGapsUnavailable: true,
    }),
  );

  assert.match(html, /the location permission is switched off for this app/);
  assert.doesNotMatch(html, /Android only lets this app use location while it is open/);
});
