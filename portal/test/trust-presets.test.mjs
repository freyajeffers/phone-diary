// @ts-check
// Trust levels: the ladder, the preview, and what a rung is allowed to touch.
//
// The dangerous failure of a preset is a silent edit to something the parent did not ask
// about — her bedtime, her app limits, the collection categories she consented to. Half of
// these assertions exist to prove a rung does not reach those fields.

import assert from "node:assert/strict";
import { test } from "node:test";

import {
  STARTER_TEMPLATES,
  TRUST_LEVELS,
  applyStarterTemplate,
  applyTrustPreset,
  starterTemplate,
  trustLevel,
  trustLevelChanges,
  trustPresetLede,
} from "../src/lib/trust-presets.js";
import { CARRIED_OWNER_BLOCKS } from "../src/lib/policy-editor.js";
import { blockingFindings, lintPolicyChange } from "../src/lib/policy-linter.js";
import { postPolicy, postPolicyPreset } from "../src/routes/policy.js";
import { policyPage } from "../src/views/pages-policy.js";
import { starterTemplatesSection, trustLevelSection } from "../src/views/trust-presets.js";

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

test("balanced and autonomous return distinct settings and list changes when switching between them", () => {
  const balancedChanges = trustLevelChanges("balanced");
  const autonomousChanges = trustLevelChanges("autonomous");
  assert.ok(balancedChanges && autonomousChanges);
  assert.notDeepEqual(balancedChanges, autonomousChanges);
  assert.equal(balancedChanges.quarantine_enabled, true);
  assert.equal(autonomousChanges.quarantine_enabled, false);

  const uniqueShapes = new Set(TRUST_LEVELS.map((level) => JSON.stringify(trustLevelChanges(level.id))));
  assert.equal(uniqueShapes.size, TRUST_LEVELS.length);

  const fromBalanced = policy({
    rules: { trust_level: "balanced" },
    device_owner: { quarantine: { enabled: true, approved: ["com.example.reader"] } },
  });
  const toAutonomous = applyTrustPreset(fromBalanced, "autonomous");
  assert.ok(toAutonomous);
  assert.equal(toAutonomous.body.rules.trust_level, "autonomous");
  assert.equal(toAutonomous.body.device_owner.quarantine.enabled, false);
  assert.deepEqual(toAutonomous.body.device_owner.quarantine.approved, ["com.example.reader"]);
  assert.deepEqual(toAutonomous.changes.map((c) => c.path), [
    "rules.trust_level",
    "device_owner.quarantine.enabled",
  ]);
  assert.match(toAutonomous.changes[1].sentence, /no longer held for approval/i);

  const backToBalanced = applyTrustPreset(toAutonomous.body, "balanced");
  assert.ok(backToBalanced);
  assert.equal(backToBalanced.body.device_owner.quarantine.enabled, true);
  assert.deepEqual(backToBalanced.changes.map((c) => c.path), [
    "rules.trust_level",
    "device_owner.quarantine.enabled",
  ]);
  assert.match(backToBalanced.changes[1].sentence, /held for parent approval/i);
});

test("starter templates populate non-system app limits, optional managed bedtime, and trust level while preserving carried blocks", () => {
  assert.deepEqual(STARTER_TEMPLATES.map((t) => t.id), ["guided", "balanced", "autonomous"]);
  assert.equal(starterTemplate("unknown"), null);

  const carried = Object.fromEntries(CARRIED_OWNER_BLOCKS.map((key) => [key, { v: 1, marker: key }]));
  const existing = {
    rules: {
      apps: [{ package: "com.offphone.app", daily_budget_seconds: 900 }],
      exceptions: [{ kind: "emergency_calling" }, { kind: "custom_exception" }],
      collection: { required: ["usage", "location"] },
      capture: { screen_text_seconds: 30, sync_minutes: 15 },
    },
    device_owner: {
      ...carried,
      quarantine: { enabled: true, approved: ["com.example.reader"] },
      auto_update: { enabled: true, repo_url: "https://fdroid.freyajeffers.rocks/repo/" },
    },
  };

  const installedApps = [
    { package: "com.example.chat", label: "Chat", is_system: false, removed: false },
    { package: "com.example.game", label: "Game", is_system: false, removed: false },
    { package: "com.android.settings", label: "Settings", is_system: true, removed: false },
    { package: "com.example.removed", label: "Old", is_system: false, removed: true },
  ];

  for (const tmpl of STARTER_TEMPLATES) {
    const preview = applyStarterTemplate(existing, tmpl.id, { installedApps, managed: true });
    assert.ok(preview, tmpl.id);
    assert.equal(preview.noAppsYet, false);
    assert.equal(preview.body.rules.trust_level, tmpl.id);
    assert.deepEqual(preview.body.rules.exceptions, existing.rules.exceptions);
    assert.deepEqual(preview.body.rules.collection, existing.rules.collection);
    assert.deepEqual(preview.body.rules.capture, existing.rules.capture);
    for (const key of CARRIED_OWNER_BLOCKS) {
      assert.deepEqual(preview.body.device_owner[key], carried[key], `${tmpl.id}: ${key}`);
    }
    assert.deepEqual(preview.body.device_owner.quarantine.approved, ["com.example.reader"]);
    assert.equal(preview.body.device_owner.auto_update.repo_url, "https://fdroid.freyajeffers.rocks/repo/");
    assert.deepEqual(preview.body.device_owner.bedtime, tmpl.bedtime);

    const byPkg = new Map(preview.body.rules.apps.map((a) => [a.package, a.daily_budget_seconds]));
    assert.equal(byPkg.get("com.example.chat"), tmpl.dailyBudgetMinutes * 60);
    assert.equal(byPkg.get("com.example.game"), tmpl.dailyBudgetMinutes * 60);
    assert.equal(byPkg.get("com.offphone.app"), 900);
    assert.equal(byPkg.has("com.android.settings"), false);
    assert.equal(byPkg.has("com.example.removed"), false);

    // Starter templates must pass the safety linter with zero blocking findings.
    const findings = blockingFindings(lintPolicyChange(preview.body, existing));
    assert.deepEqual(findings, [], `${tmpl.id} must not introduce blocking lint findings`);
  }
});

test("starter templates handle newly paired phones with no reported apps yet", () => {
  const preview = applyStarterTemplate({}, "guided", { installedApps: [], managed: true });
  assert.ok(preview);
  assert.equal(preview.noAppsYet, true);
  assert.equal(preview.body.rules.trust_level, "guided");
  assert.deepEqual(preview.body.rules.apps, []);
  assert.deepEqual(preview.body.rules.exceptions, [{ kind: "emergency_calling" }]);
  assert.deepEqual(preview.body.device_owner.bedtime, { start: "20:00", end: "07:00" });
  assert.deepEqual(blockingFindings(lintPolicyChange(preview.body, null)), []);

  const unmanaged = applyStarterTemplate({}, "balanced", { installedApps: [], managed: false });
  assert.ok(unmanaged);
  assert.equal(unmanaged.noAppsYet, true);
  assert.equal(unmanaged.bedtime, null);
  assert.equal(unmanaged.body.device_owner, undefined);
});

test("policyPage expands Starter templates when rules.apps is empty and collapses them when limits exist", () => {
  const baseOpts = {
    device: { id: "d1", nickname: "Scout", info: { device_owner: "true" } },
    family: { id: "f1", name: "Household" },
    policy: { current_revision: 0 },
    email: "parent@example.test",
    csrf: "tok",
    installedApps: [{ package: "com.example.chat", label: "Chat", is_system: false, removed: false }],
  };

  const emptyHtml = policyPage({
    ...baseOpts,
    revision: { revision: 0, body: { rules: { apps: [] } } },
  });
  assert.match(emptyHtml, /<section class="card stack" aria-labelledby="starter-templates-heading">/);
  assert.doesNotMatch(emptyHtml, /<details class="card"/);

  const existingHtml = policyPage({
    ...baseOpts,
    policy: { current_revision: 2 },
    revision: { revision: 2, body: { rules: { apps: [{ package: "com.example.chat", daily_budget_seconds: 1800 }] } } },
  });
  assert.match(existingHtml, /<details class="card">\s*<summary>Starter templates<\/summary>/);
  assert.doesNotMatch(existingHtml, /<details class="card" open>/);
});

test("starterTemplatesSection renders zero-JS form, preview summary, and no-apps message", () => {
  const preview = applyStarterTemplate({}, "guided", { installedApps: [], managed: true });
  const html = starterTemplatesSection({
    familyId: "f1",
    deviceId: "d1",
    csrf: "tok",
    collapsed: false,
    preview,
  });
  assert.match(html, /action="\/f\/f1\/devices\/d1\/policy\/preset"/);
  assert.match(html, /name="section" value="limits"/);
  assert.match(html, /Nothing has been published yet/);
  assert.match(html, /first check-in/i);
  assert.equal((html.match(/<form /g) ?? []).length, 1);
});
