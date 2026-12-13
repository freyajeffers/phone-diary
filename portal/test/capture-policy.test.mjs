import assert from "node:assert/strict";
import test from "node:test";

import { capturePolicyEdit } from "../src/lib/capture-policy.js";
import { captureSection } from "../src/views/device-sections.js";

const body = {
  device_owner: { mode: "none" },
  rules: {
    apps: [{ package: "com.example.chat", daily_budget_seconds: 900 }],
    capture: { screen_text_seconds: 30, blocked_apps: ["com.example.old"] },
    collection: { required: ["usage"] },
  },
};

test("a capture block edits the signed policy body without a projection write", () => {
  const edited = capturePolicyEdit(body, "block", "com.example.game");
  assert.deepEqual(edited.rules.capture.blocked_apps, ["com.example.old", "com.example.game"]);
  assert.deepEqual(capturePolicyEdit(edited, "block", "com.example.game"), edited);
});

test("unblocking removes only the requested package", () => {
  const edited = capturePolicyEdit(body, "unblock", "com.example.old");
  assert.deepEqual(edited.rules.capture.blocked_apps, []);
  assert.deepEqual(edited.rules.apps, body.rules.apps);
});

test("the capture controls post a policy edit with the optimistic revision", () => {
  const html = captureSection(
    { id: "d1" },
    { id: "f1" },
    "csrf",
    { retention_days: 7, blocked: ["com.example.old"], policy_revision: 3 },
    [{ package: "com.example.game", label: "Game" }],
  );
  assert.match(html, /name="action" value="unblock"/);
  assert.match(html, /name="expected_revision" value="3"/);
  assert.match(html, /signed policy/);
});
