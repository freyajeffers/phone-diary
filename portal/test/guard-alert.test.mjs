import assert from "node:assert/strict";
import test from "node:test";

import { overviewPage } from "../src/views.js";

// A limit that is not being enforced is the one thing a parent must not have to find by
// opening a device page. The overview says it, with the settings path.
const family = { id: "f1", name: "Household" };
const devices = [{ id: "d1", nickname: "Maddie phone", model: "Pixel 7a", policy_state: "active", last_seen_at: new Date().toISOString() }];

const render = (guardOff) =>
  overviewPage({
    devices,
    usage: { d1: { seconds: 600, basis: "today" } },
    topByDevice: { d1: [] },
    family,
    email: "p@example.com",
    csrf: "t",
    guardOff,
  });

test("a phone with blocking switched off is called out on the overview", () => {
  const html = render([{ id: "d1", nickname: "Maddie phone", checkedAt: new Date().toISOString() }]);
  assert.match(html, /Time limits are not being enforced/);
  assert.match(html, /accessibility service is switched off/);
  assert.match(html, /Fix on this phone/);
});

test("with blocking on, the overview stays quiet", () => {
  const html = render([]);
  assert.doesNotMatch(html, /not being enforced/);
});

test("two phones are counted, not listed as one", () => {
  const html = render([
    { id: "d1", nickname: "Maddie phone" },
    { id: "d2", nickname: "Sam phone" },
  ]);
  assert.match(html, /not being enforced on 2 phones/);
});
