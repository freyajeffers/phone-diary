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
