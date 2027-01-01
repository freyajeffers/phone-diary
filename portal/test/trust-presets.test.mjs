// @ts-check
// Trust levels: the ladder, the preview, and what a rung is allowed to touch.
//
// The dangerous failure of a preset is a silent edit to something the parent did not ask
// about — her bedtime, her app limits, the collection categories she consented to. Half of
// these assertions exist to prove a rung does not reach those fields.

import assert from "node:assert/strict";
import { test } from "node:test";

import {
  TRUST_LEVELS,
  applyTrustPreset,
  trustLevel,
  trustLevelChanges,
  trustPresetLede,
} from "../src/lib/trust-presets.js";
import { trustLevelSection } from "../src/views/trust-presets.js";

function policy(overrides = {}) {
  return {
    rules: {
      apps: [{ package: "com.example.game", daily_budget_seconds: 1800 }],
      exceptions: [{ kind: "emergency_calling" }],
      capture: { screen_text_seconds: 10 },
      collection: { required: ["usage"] },
      ...(overrides.rules ?? {}),
    },
    device_owner: {
      lock_debugging: false,
      enforcement_mode: "overlay",
      hardening_profile: "standard",
      auto_update: true,
      bedtime: { start: "21:00", end: "07:00" },
      ...(overrides.device_owner ?? {}),
    },
  };
}

test("the ladder runs guided to graduated, and graduated is the end of it", () => {
  assert.deepEqual(TRUST_LEVELS.map((level) => level.id), ["guided", "balanced", "autonomous", "graduated"]);
  assert.equal(TRUST_LEVELS.at(-1).managed, false);
  assert.equal(trustLevel("guided").name, "Guided");
  assert.equal(trustLevel("nope"), null);
  assert.equal(trustPresetLede("nope"), "");
});

test("guided locks debugging and records the level, and says each change in words", () => {
  const before = policy();
  const preview = applyTrustPreset(before, "guided");
  assert.ok(preview);
  assert.equal(preview.body.rules.trust_level, "guided");
  assert.equal(preview.body.device_owner.lock_debugging, true);
  assert.deepEqual(preview.changes.map((change) => change.path).sort(), [
    "device_owner.lock_debugging",
    "rules.trust_level",
  ]);
  for (const change of preview.changes) {
    assert.ok(change.sentence.length > 20, change.path);
    assert.ok(!change.sentence.includes("undefined"), change.path);
  }
});

test("balanced relaxes debugging, and a rung already in force changes nothing", () => {
  const preview = applyTrustPreset(policy({ device_owner: { lock_debugging: true } }), "balanced");
  assert.equal(preview.body.device_owner.lock_debugging, false);
  assert.deepEqual(preview.changes.map((change) => change.path), [
    "rules.trust_level",
    "device_owner.lock_debugging",
  ]);

  const again = applyTrustPreset(preview.body, "balanced");
  assert.deepEqual(again.changes, []);
  assert.equal(again.body.rules.trust_level, "balanced");
});

test("a rung never touches limits, bedtime, collection or the capture intervals", () => {
  for (const level of TRUST_LEVELS) {
    const before = policy();
    const after = applyTrustPreset(before, level.id).body;
    assert.deepEqual(after.rules.apps, before.rules.apps, level.id);
    assert.deepEqual(after.rules.exceptions, before.rules.exceptions, level.id);
    assert.deepEqual(after.rules.capture, before.rules.capture, level.id);
    assert.deepEqual(after.rules.collection, before.rules.collection, level.id);
    assert.deepEqual(after.device_owner.bedtime, before.device_owner.bedtime, level.id);
    for (const path of applyTrustPreset(before, level.id).changes.map((change) => change.path)) {
      assert.ok(!path.includes("bedtime"), level.id);
      assert.ok(!path.startsWith("rules.apps"), level.id);
    }
  }
});

test("graduation records the level and changes no device-owner setting", () => {
  const preview = applyTrustPreset(policy(), "graduated");
  assert.deepEqual(trustLevelChanges("graduated"), {});
  assert.deepEqual(preview.changes.map((change) => change.path), ["rules.trust_level"]);
  assert.equal(preview.body.device_owner.lock_debugging, false);
});

test("an auto-update object keeps its repository URL when the switch is flipped", () => {
  const preview = applyTrustPreset(
    policy({ device_owner: { auto_update: { enabled: false, repo_url: "https://fdroid.freyajeffers.rocks/repo/", curated_pkgs: ["com.jeffers.phonediary"] } } }),
    "guided",
  );
  assert.deepEqual(preview.body.device_owner.auto_update, {
    enabled: true,
    repo_url: "https://fdroid.freyajeffers.rocks/repo/",
    curated_pkgs: ["com.jeffers.phonediary"],
  });
  // The legacy boolean spelling is read the same way, and is rewritten as an object only
  // when there was something to preserve — here there is not, so it stays a boolean.
  const legacy = applyTrustPreset(policy({ device_owner: { auto_update: false } }), "balanced");
  assert.equal(legacy.body.device_owner.auto_update, true);
});

test("an unknown rung is refused rather than guessed at", () => {
  assert.equal(applyTrustPreset(policy(), "whatever"), null);
  assert.equal(applyTrustPreset(policy(), ""), null);
  assert.equal(applyTrustPreset(policy(), undefined), null);
});

test("a document with no device_owner still records the level, and cannot invent one", () => {
  const preview = applyTrustPreset({ rules: { apps: [] } }, "guided");
  assert.equal(preview.body.rules.trust_level, "guided");
  assert.equal(preview.body.device_owner, undefined);
  assert.deepEqual(preview.changes.map((change) => change.path), ["rules.trust_level"]);
});

test("the panel renders every rung as one form, with a CSRF token, and no nesting", () => {
  const html = trustLevelSection({ familyId: "f1", deviceId: "d1", csrf: "tok", currentLevel: "balanced" });
  assert.match(html, /action="\/f\/f1\/devices\/d1\/policy\/preset"/);
  assert.match(html, /name="csrf" value="tok"/);
  for (const level of TRUST_LEVELS) {
    assert.match(html, new RegExp(`name="level" value="${level.id}"`));
  }
  // One form, four submit buttons: a form per rung would nest inside the editor's form.
  assert.equal((html.match(/<form /g) ?? []).length, 1);
  assert.match(html, /Now: <strong>Balanced<\/strong>/);
});

test("the graduation panel links the archive and says the hand-back is separate", () => {
  const html = trustLevelSection({ familyId: "f1", deviceId: "d1", csrf: "tok", currentLevel: "graduated" });
  assert.match(html, /\/f\/f1\/devices\/d1\/export\?format=csv/);
  assert.match(html, /\/f\/f1\/devices\/d1\/export\?format=json/);
  assert.match(html, /Remove Device Owner/);
  // A rung that is only previewed does not claim the phone has graduated.
  const preview = trustLevelSection({ familyId: "f1", deviceId: "d1", csrf: "tok", currentLevel: "" });
  assert.doesNotMatch(preview, /Graduation archive/);
});

test("a preview lists what would change and says plainly that nothing was published", () => {
  const preview = applyTrustPreset(policy(), "guided");
  const html = trustLevelSection({
    familyId: "f1",
    deviceId: "d1",
    csrf: "tok",
    currentLevel: "",
    preview,
  });
  assert.match(html, /Nothing has been published yet/);
  assert.match(html, /device_owner\.lock_debugging/);
  assert.match(html, /Debugging is locked/);
});

test("balanced and autonomous differ on quarantine_enabled with distinct descriptions", () => {
  const balancedChanges = trustLevelChanges("balanced");
  const autonomousChanges = trustLevelChanges("autonomous");
  assert.ok(balancedChanges && autonomousChanges);
  assert.equal(balancedChanges.quarantine_enabled, true);
  assert.equal(autonomousChanges.quarantine_enabled, false);
  assert.notDeepEqual(balancedChanges, autonomousChanges);

  const toAutonomous = applyTrustPreset(
    policy({ device_owner: { quarantine: { enabled: true, approved: ["com.example.ok"] } } }),
    "autonomous",
  );
  assert.ok(toAutonomous);
  assert.equal(toAutonomous.body.device_owner.quarantine.enabled, false);
  assert.deepEqual(toAutonomous.body.device_owner.quarantine.approved, ["com.example.ok"]);
  const autoChange = toAutonomous.changes.find((c) => c.path === "device_owner.quarantine_enabled");
  assert.ok(autoChange);
  assert.match(autoChange.sentence, /open right away/i);

  const backToBalanced = applyTrustPreset(toAutonomous.body, "balanced");
  assert.ok(backToBalanced);
  assert.equal(backToBalanced.body.device_owner.quarantine.enabled, true);
  assert.deepEqual(backToBalanced.body.device_owner.quarantine.approved, ["com.example.ok"]);
  const balChange = backToBalanced.changes.find((c) => c.path === "device_owner.quarantine_enabled");
  assert.ok(balChange);
  assert.match(balChange.sentence, /wait for a parent's approval/i);
  assert.notEqual(autoChange.sentence, balChange.sentence);
});
