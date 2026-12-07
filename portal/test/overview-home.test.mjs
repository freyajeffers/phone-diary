import assert from "node:assert/strict";
import test from "node:test";

import { overviewPage } from "../src/views.js";

// The card answered "how long" and stayed silent on "where". With no home set it
// rendered nothing about location at all — the product's first question, unanswered by
// omission — while the control that fixes it sat at the bottom of the same page.

const family = { id: "f1", name: "Winslow household" };
const device = {
  id: "d1",
  nickname: "Freya phone",
  model: "Pixel 7a",
  policy_state: "active",
  last_seen_at: new Date().toISOString(),
};

const page = (extra) =>
  overviewPage({
    devices: [device],
    usage: { d1: { seconds: 600, basis: "today" } },
    family,
    email: "parent@example.com",
    csrf: "c",
    ...extra,
  });

test("no home yet is said out loud, and points at the control", () => {
  const html = page({ home: null, homeStatus: { devices: [] } });
  assert.match(html, /No home set/);
  assert.match(html, /href="#home"/);
  assert.match(html, /id="home"/);
});

test("a home with no fix asks for a position instead of inventing one", () => {
  const html = page({
    home: { latitude: 39.5, longitude: -119.8, radius_m: 150, set_at: new Date().toISOString() },
    homeStatus: { devices: [{ device_id: "d1", observed_at: null }] },
  });
  assert.match(html, /No location reported yet/);
  assert.doesNotMatch(html, /At home/);
});

test("a coarse fix is not turned into an answer about being home", () => {
  const html = page({
    home: { latitude: 39.5, longitude: -119.8, radius_m: 150, set_at: new Date().toISOString() },
    homeStatus: {
      devices: [{
        device_id: "d1",
        observed_at: new Date().toISOString(),
        sample_age_seconds: 60,
        distance_m: 40,
        accuracy_m: 1200,
        precision: "coarse",
      }],
    },
  });
  assert.match(html, /Can&#39;t tell|Can't tell/);
  assert.doesNotMatch(html, /<strong>At home<\/strong>/);
});

// ---------------------------------------------------------------------------
// One frame and one name for the pairing panel
// ---------------------------------------------------------------------------

test("the pairing panel is one panel with one name, and never says the family has no phone", () => {
  const withPhone = page({ pairingCode: "", pairingError: "" });
  assert.match(withPhone, /<details class="panel" id="pairing">\s*<summary>Add another phone<\/summary>/);
  // The defect this pins: the body used to render its own <div class="panel"> and say
  // "No phone is reporting to this family yet" directly above a card listing that phone.
  assert.doesNotMatch(withPhone, /No phone is reporting to this family yet/);
  assert.doesNotMatch(withPhone, /<div class="panel">/, "a panel inside a panel is two borders for one section");

  const empty = overviewPage({ devices: [], usage: {}, family, email: "parent@example.com", csrf: "c" });
  assert.match(empty, /<section class="panel" id="pairing">\s*<h2>Set up your child's phone<\/h2>/);
  assert.match(empty, /No phone is reporting to this family yet/);
  assert.doesNotMatch(empty, /<details class="panel" id="pairing"/);
});

test("a code opens the panel it is in, and travels with its spoken characters", () => {
  const expiresAt = new Date(Date.now() + 15 * 60 * 1000).toISOString();
  const html = page({ pairingCode: "7NTA9PM2", pairingExpiresAt: expiresAt });

  assert.match(html, /<details class="panel" id="pairing" open>/);
  assert.match(html, /<span class="sr-only">Pairing code: 7 N T A 9 P M 2\.<\/span>/);
  assert.match(html, new RegExp(`<time datetime="${expiresAt}" title="[^"]+ UTC">`));
  assert.match(html, /class="code">7NTA-9PM2</);
});
