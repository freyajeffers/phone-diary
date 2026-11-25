import assert from "node:assert/strict";
import test from "node:test";

import { deviceOwnerPage } from "../src/views.js";

const device = { id: "d1", nickname: "Maddie phone", info: {} };
const family = { id: "f1", name: "Household" };

// Reaching Device Owner costs a factory reset, so the page leads with the cost and only then
// with the steps. A parent who reads it and stops has lost nothing; one who starts without
// reading has lost their photographs.
test("an unmanaged phone is told the cost before the steps", () => {
  const html = deviceOwnerPage({ device, family, email: "p@example.com", isOwner: false });
  assert.match(html, /factory reset/i);
  assert.match(html, /skip adding a Google account/i);
  assert.match(html, /dpm set-device-owner com\.jeffers\.phonediary\/\.admin\.PhoneDiaryAdmin/);
  assert.match(html, /cannot tell whether it worked/i);
  assert.doesNotMatch(html, /This phone is managed by Phone Diary/);
});

test("a managed phone says so, and what that buys", () => {
  const html = deviceOwnerPage({ device, family, email: "p@example.com", isOwner: true });
  assert.match(html, /This phone is managed by Phone Diary/);
  assert.match(html, /turns it back on and\s+records that it did/i);
  assert.doesNotMatch(html, /dpm set-device-owner/);
});
