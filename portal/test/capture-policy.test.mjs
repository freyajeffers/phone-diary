import assert from "node:assert/strict";
import test from "node:test";

import { capturePolicyEdit, captureFromSignedRevision } from "../src/lib/capture-policy.js";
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

test("blocking into a list that already holds duplicates does not repeat them", () => {
  const edited = capturePolicyEdit(
    { rules: { capture: { blocked_apps: ["com.example.a", "com.example.a", "com.example.b"] } } },
    "block",
    "com.example.c",
  );
  assert.deepEqual(edited.rules.capture.blocked_apps, [
    "com.example.a",
    "com.example.b",
    "com.example.c",
  ]);
});

test("a no-op edit still normalizes the list rather than adding a duplicate", () => {
  const edited = capturePolicyEdit(
    { rules: { capture: { blocked_apps: ["com.example.a", "com.example.a"] } } },
    "block",
    "com.example.a",
  );
  assert.deepEqual(edited.rules.capture.blocked_apps, ["com.example.a"]);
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

test("a policy-owned block names the revision and digest it came from", () => {
  const sha = "abcdef0123456789abcdef0123456789abcdef01";
  const html = captureSection(
    { id: "d1" },
    { id: "f1" },
    "csrf",
    {
      retention_days: 7,
      blocked: ["com.example.old"],
      policy_revision: 3,
      policy_sha256: sha,
      policy_source: "signed policy",
    },
    [],
  );
  assert.match(html, new RegExp(`from policy rev 3 · ${sha.slice(0, 12)}`));
  assert.match(html, /These blocks come from signed policy revision 3/);
});

test("a reconcile carries its counts next to the list it reconciled", () => {
  const html = captureSection(
    { id: "d1" },
    { id: "f1" },
    "csrf",
    {
      retention_days: 7,
      blocked: ["com.example.old"],
      policy_revision: 4,
      policy_sha256: "b".repeat(64),
      policy_source: "signed policy",
    },
    [],
    false,
    { ok: true, failed: false, revision: 4, applied: 2, added: 1, removed: 1 },
  );
  assert.match(html, /Reconciled from signed policy revision 4: applied 2, added 1, removed 1\./);
});

test("a failed reconcile offers a retry that re-pushes the policy without publishing", () => {
  const html = captureSection(
    { id: "d1" },
    { id: "f1" },
    "csrf",
    {
      retention_days: 7,
      blocked: ["com.example.old"],
      policy_revision: 3,
      policy_sha256: "c".repeat(64),
      policy_source: "signed policy",
    },
    [],
    false,
    { ok: false, failed: true, revision: null, applied: null, added: null, removed: null },
  );
  assert.match(html, /action="\/f\/f1\/devices\/d1\/capture\/apply"/);
  assert.match(html, /The signed policy is live, but this list has not caught up with it yet\./);
  assert.match(html, /Reconcile now/);
  assert.match(html, /It does not publish a new policy\./);
});

test("a device with no signed policy renders the projection and keeps the direct write", () => {
  const html = captureSection(
    { id: "d1" },
    { id: "f1" },
    "csrf",
    {
      retention_days: 7,
      blocked: ["com.example.old"],
      policy_revision: null,
      policy_source: "projection",
    },
    [
      { package: "com.example.old", label: "Old" },
      { package: "com.example.game", label: "Game" },
    ],
  );
  assert.match(html, /This list is the server projection until this phone has a signed policy\./);
  assert.match(html, /direct write \(not from policy\)/);
  // No revision to send as the optimistic lock: the direct RPC owns this path.
  assert.doesNotMatch(html, /expected_revision/);
  // The blocked package is not offered again for a second block.
  assert.doesNotMatch(html, /<option value="com\.example\.old">/);
  assert.match(html, /name="action" value="block"/);
});

test("the signed revision supplies the list and its digest, not the projection", () => {
  const rendered = captureFromSignedRevision(
    {
      revision: 5,
      body_sha256: "d".repeat(64),
      body: { rules: { capture: { blocked_apps: ["com.example.policy"] } } },
    },
    { retention_days: 7, blocked: ["com.example.stale"], policy_source: "projection" },
  );
  assert.deepEqual(rendered.blocked, ["com.example.policy"]);
  assert.equal(rendered.policy_revision, 5);
  assert.equal(rendered.policy_sha256, "d".repeat(64));
  assert.equal(rendered.policy_source, "signed policy");
});
