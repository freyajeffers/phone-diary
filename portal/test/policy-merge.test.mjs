// @ts-check
// Three-way policy merge: keep what did not collide, ask about what did.
//
// The point of these tests is the arithmetic, not the page: which of two simultaneous
// edits to one policy survives, and which ones a parent is asked to choose between. Every
// case below is a shape the editor can actually produce — an app limit, a capture
// interval, an app added on one side and limited on the other.

import assert from "node:assert/strict";
import test from "node:test";

import { resolvePolicyMerge, threeWayPolicyMerge } from "../src/lib/policy-merge.js";

/** @param {any} apps @returns {any} */
const policy = (apps, extra = {}) => ({ rules: { apps, exceptions: [{ kind: "emergency_calling" }], ...extra } });

test("a change only this parent made survives, with nobody to ask", () => {
  const base = policy([{ package: "com.example.chat", daily_budget_seconds: 3600 }]);
  const theirs = base;
  const mine = policy([{ package: "com.example.chat", daily_budget_seconds: 1800 }]);

  const { merged, conflicts } = threeWayPolicyMerge(base, theirs, mine);
  assert.deepEqual(conflicts, []);
  assert.equal(merged.rules.apps[0].daily_budget_seconds, 1800);
});

test("a change only the co-parent made is kept instead of being overwritten", () => {
  const base = policy([{ package: "com.example.chat", daily_budget_seconds: 3600 }]);
  const theirs = policy([{ package: "com.example.chat", daily_budget_seconds: 1800 }]);
  const mine = base;

  const { merged, conflicts } = threeWayPolicyMerge(base, theirs, mine);
  assert.deepEqual(conflicts, []);
  assert.equal(merged.rules.apps[0].daily_budget_seconds, 1800);
});

test("two edits to the same number are one edit", () => {
  const base = policy([{ package: "com.example.chat", daily_budget_seconds: 3600 }]);
  const changed = policy([{ package: "com.example.chat", daily_budget_seconds: 1800 }]);

  const { merged, conflicts } = threeWayPolicyMerge(base, changed, changed);
  assert.deepEqual(conflicts, []);
  assert.equal(merged.rules.apps[0].daily_budget_seconds, 1800);
});

test("two different edits to the same number are a conflict, and the base is kept until it is answered", () => {
  const base = policy([{ package: "com.example.chat", daily_budget_seconds: 3600 }]);
  const theirs = policy([{ package: "com.example.chat", daily_budget_seconds: 1800 }]);
  const mine = policy([{ package: "com.example.chat", daily_budget_seconds: 1200 }]);

  const { merged, conflicts } = threeWayPolicyMerge(base, theirs, mine);
  assert.equal(conflicts.length, 1);
  assert.deepEqual(conflicts[0].path, ["rules", "apps", "com.example.chat"]);
  assert.equal(conflicts[0].theirs.daily_budget_seconds, 1800);
  assert.equal(conflicts[0].mine.daily_budget_seconds, 1200);
  assert.equal(merged.rules.apps[0].daily_budget_seconds, 3600, "the question is not answered for her");
});

test("edits to different apps both survive, in package order", () => {
  const base = policy([{ package: "com.example.chat", daily_budget_seconds: 3600 }]);
  const theirs = policy([
    { package: "com.example.chat", daily_budget_seconds: 3600 },
    { package: "com.example.game", daily_budget_seconds: 1800 },
  ]);
  const mine = policy([{ package: "com.example.chat", daily_budget_seconds: 1800 }]);

  const { merged, conflicts } = threeWayPolicyMerge(base, theirs, mine);
  assert.deepEqual(conflicts, []);
  assert.deepEqual(
    merged.rules.apps.map((/** @type {any} */ app) => [app.package, app.daily_budget_seconds]),
    [["com.example.chat", 1800], ["com.example.game", 1800]],
  );
});

test("a rule one parent removed and the other changed is a conflict, not a silent deletion", () => {
  const base = policy([
    { package: "com.example.chat", daily_budget_seconds: 3600 },
    { package: "com.example.game", daily_budget_seconds: 1800 },
  ]);
  const theirs = policy([{ package: "com.example.chat", daily_budget_seconds: 3600 }]);
  const mine = policy([
    { package: "com.example.chat", daily_budget_seconds: 3600 },
    { package: "com.example.game", daily_budget_seconds: 2400 },
  ]);

  const { merged, conflicts } = threeWayPolicyMerge(base, theirs, mine);
  assert.equal(conflicts.length, 1);
  assert.deepEqual(conflicts[0].path, ["rules", "apps", "com.example.game"]);
  assert.equal(conflicts[0].theirs, undefined);
  assert.equal(
    merged.rules.apps.some((/** @type {any} */ app) => app.package === "com.example.game"),
    true,
    "nothing is deleted while the parent has not chosen",
  );
});

test("the same app removed by both is simply gone", () => {
  const base = policy([
    { package: "com.example.chat", daily_budget_seconds: 3600 },
    { package: "com.example.game", daily_budget_seconds: 1800 },
  ]);
  const theirs = policy([{ package: "com.example.chat", daily_budget_seconds: 3600 }]);

  const { merged, conflicts } = threeWayPolicyMerge(base, theirs, theirs);
  assert.deepEqual(conflicts, []);
  assert.deepEqual(merged.rules.apps.map((/** @type {any} */ app) => app.package), ["com.example.chat"]);
});

test("a capture interval changed on both sides is a conflict at its own path", () => {
  const base = policy([], { capture: { screen_text_seconds: 30, sync_minutes: 60 } });
  const theirs = policy([], { capture: { screen_text_seconds: 60, sync_minutes: 60 } });
  const mine = policy([], { capture: { screen_text_seconds: 45, sync_minutes: 30 } });

  const { merged, conflicts } = threeWayPolicyMerge(base, theirs, mine);
  assert.equal(conflicts.length, 1);
  assert.deepEqual(conflicts[0].path, ["rules", "capture", "screen_text_seconds"]);
  assert.equal(merged.rules.capture.sync_minutes, 30, "the field only this parent touched is kept");
  assert.equal(merged.rules.capture.screen_text_seconds, 30);
});

test("a key one side added and the other never had is taken from the side that added it", () => {
  const base = policy([]);
  const theirs = policy([], { managed: { block_packages: ["com.example.chat"] } });
  const mine = policy([]);

  const { merged, conflicts } = threeWayPolicyMerge(base, theirs, mine);
  assert.deepEqual(conflicts, []);
  assert.deepEqual(merged.rules.managed, { block_packages: ["com.example.chat"] });
});

test("choosing keeps every answer and produces one document", () => {
  const base = policy([{ package: "com.example.chat", daily_budget_seconds: 3600 }],
    { capture: { screen_text_seconds: 30 } });
  const theirs = policy([{ package: "com.example.chat", daily_budget_seconds: 1800 }],
    { capture: { screen_text_seconds: 60 } });
  const mine = policy([{ package: "com.example.chat", daily_budget_seconds: 1200 }],
    { capture: { screen_text_seconds: 45 } });

  const resolved = resolvePolicyMerge(base, theirs, mine, ["theirs", "mine"]);
  assert.equal(resolved.conflicts.length, 2);
  assert.equal(resolved.resolved, 2);
  assert.equal(resolved.body.rules.apps[0].daily_budget_seconds, 1800, "the first question took theirs");
  assert.equal(resolved.body.rules.capture.screen_text_seconds, 45, "the second kept mine");
});

test("a missing answer keeps this parent's value, never the co-parent's silently", () => {
  const base = policy([{ package: "com.example.chat", daily_budget_seconds: 3600 }]);
  const theirs = policy([{ package: "com.example.chat", daily_budget_seconds: 1800 }]);
  const mine = policy([{ package: "com.example.chat", daily_budget_seconds: 1200 }]);

  const resolved = resolvePolicyMerge(base, theirs, mine, []);
  assert.equal(resolved.body.rules.apps[0].daily_budget_seconds, 1200);
});

test("choosing to remove an app the co-parent kept removes it", () => {
  const base = policy([{ package: "com.example.chat", daily_budget_seconds: 3600 }]);
  const theirs = policy([{ package: "com.example.chat", daily_budget_seconds: 1800 }]);
  const mine = policy([]);

  // Both sides changed the app, differently: one removed it, the other changed its limit.
  const resolved = resolvePolicyMerge(base, theirs, mine, ["mine"]);
  assert.deepEqual(resolved.body.rules.apps, []);
});

test("an identical document on both sides merges to itself with nothing to ask", () => {
  const base = policy([{ package: "com.example.chat", daily_budget_seconds: 3600 }]);
  const { body, conflicts } = resolvePolicyMerge(base, base, base, []);
  assert.deepEqual(conflicts, []);
  assert.deepEqual(body, base);
});

test("key order in the posted JSON is not a change", () => {
  const base = { rules: { apps: [{ package: "com.example.chat", daily_budget_seconds: 3600 }] } };
  const theirs = { rules: { apps: [{ daily_budget_seconds: 3600, package: "com.example.chat" }] } };

  const { conflicts } = threeWayPolicyMerge(base, theirs, base);
  assert.deepEqual(conflicts, []);
});
