import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import test from "node:test";

const root = path.resolve(import.meta.dirname, "../..");
const schemaPath = path.join(root, "contracts", "policy.schema.json");

test("policy contract declares every managed-device field used by all clients", () => {
  const schema = JSON.parse(fs.readFileSync(schemaPath, "utf8"));
  assert.equal(schema.$schema, "https://json-schema.org/draft/2020-12/schema");
  assert.equal(schema.type, "object");
  assert.equal(schema.properties.device_owner.$ref, "#/$defs/deviceOwner");
  assert.equal(schema.properties.rules.properties.collection.$ref, "#/$defs/collection");
  assert.equal(schema.properties.rules.properties.capture.$ref, "#/$defs/capture");

  const collection = schema.$defs.collection;
  assert.deepEqual(collection.properties.required.items.enum, [
    "usage",
    "screen",
    "notifications",
    "notification_text",
    "location",
    "location_precise",
    "screen_text",
    "file_system",
  ]);

  const capture = schema.$defs.capture;
  assert.equal(capture.properties.screen_text_seconds.minimum, 5);
  assert.equal(capture.properties.screen_text_seconds.maximum, 600);
  assert.equal(capture.properties.app_open_seconds.minimum, 1);
  assert.equal(capture.properties.app_open_seconds.maximum, 3600);
  assert.equal(capture.properties.usage_reseed_seconds.minimum, 60);
  assert.equal(capture.properties.usage_reseed_seconds.maximum, 3600);
  assert.equal(capture.properties.sync_minutes.minimum, 15);
  assert.equal(capture.properties.sync_minutes.maximum, 240);
  assert.equal(capture.properties.location_seconds.minimum, 60);
  assert.equal(capture.properties.location_seconds.maximum, 86400);
  assert.deepEqual(capture.properties.location_providers.items.enum, [
    "gps",
    "network",
    "passive",
    "fused",
  ]);

  const owner = schema.$defs.deviceOwner;
  for (const key of [
    "auto_update",
    "hardening_profile",
    "lock_debugging",
    "lock_factory_reset",
    "lock_tethering",
    "enforcement_mode",
    "system_apps",
    "focus_lock_task",
    "bedtime",
    "private_dns_host",
    "always_on_vpn",
    "frp_account_ids",
  ]) {
    assert.ok(owner.properties[key], `missing device_owner.${key}`);
  }
  assert.equal(owner.properties.hardening_profile.enum.join(","), "dev,standard,strict");
  assert.equal(owner.properties.enforcement_mode.enum.join(","), "overlay,suspend,hybrid");
  assert.equal(owner.properties.system_apps.properties.allow.items.$ref, "#/$defs/packageName");

  const focus = owner.properties.focus_lock_task.oneOf.find((entry) => entry.type === "object");
  assert.ok(focus?.properties.schedule, "focus schedule is not in the contract");
  const bedtime = owner.properties.bedtime;
  assert.equal(bedtime.oneOf[0].$ref, "#/$defs/dailyWindow");
  assert.equal(bedtime.oneOf[1].type, "null");
  assert.equal(typeof owner.properties.private_dns_host.oneOf[1].pattern, "string");
  assert.equal(owner.properties.always_on_vpn.oneOf[0].type, "null");
  assert.equal(owner.properties.always_on_vpn.oneOf[1].required[0], "package");
  assert.equal(owner.properties.frp_account_ids.maxItems, 10);
  const vpn = owner.properties.always_on_vpn.oneOf.find((entry) => entry.type === "object");
  assert.ok(vpn, "always-on VPN object is not in the contract");
  assert.equal(vpn.properties.allowlist.type, "array");
  // The signing certificate the phone checks before it hands the network to the VPN
  // (R12-AN-03), in the shapes apksigner/keytool print it.
  assert.equal(typeof vpn.properties.signer_sha256.pattern, "string");
});

test("policy contract carries the parent-pinned release gate additively and closed", () => {
  const schema = JSON.parse(fs.readFileSync(schemaPath, "utf8"));
  assert.deepEqual(schema.$defs.sha256Hex, {
    type: "string",
    pattern: "^[0-9a-f]{64}$",
  });
  const gate = schema.$defs.releaseGate;
  assert.equal(gate.type, "object");
  assert.equal(gate.additionalProperties, false);
  assert.deepEqual(gate.required, [
    "mode",
    "allowed_apk_sha256",
    "allowed_version_code",
    "allowed_signer_sha256",
    "expires_at",
  ]);
  assert.deepEqual(gate.properties.mode.enum, ["parent_pinned"]);
  assert.equal(gate.properties.allowed_apk_sha256.$ref, "#/$defs/sha256Hex");
  assert.equal(gate.properties.allowed_signer_sha256.$ref, "#/$defs/sha256Hex");
  assert.equal(gate.properties.allowed_version_code.type, "integer");
  assert.equal(gate.properties.allowed_version_code.minimum, 1);
  assert.equal(gate.properties.git_tag.pattern, "^v[0-9]+\\.[0-9]+\\.[0-9]+$");
  assert.equal(gate.properties.rekor_log_index.type, "integer");
  assert.equal(gate.properties.rekor_log_index.minimum, 0);
  assert.equal(gate.properties.expires_at.format, "date-time");
  assert.equal(gate.properties.expires_at.pattern, "^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$");

  const autoUpdate = schema.$defs.deviceOwner.properties.auto_update;
  assert.equal(autoUpdate.oneOf[0].type, "boolean");
  const objectBranch = autoUpdate.oneOf.find((entry) => entry.type === "object");
  assert.ok(objectBranch, "auto_update object branch is missing");
  assert.equal(objectBranch.additionalProperties, false);
  assert.equal(objectBranch.properties.release_gate.$ref, "#/$defs/releaseGate");
  assert.deepEqual(Object.keys(objectBranch.properties).sort(), [
    "curated_pkgs",
    "enabled",
    "release_gate",
    "repo_url",
  ]);
});

test("policy contract states the split-custody block the phone reads", () => {
  const schema = JSON.parse(fs.readFileSync(schemaPath, "utf8"));
  const custody = schema.$defs.splitCustody;
  assert.equal(custody.type, "object");
  assert.equal(custody.additionalProperties, false);
  assert.equal(custody.properties.latched.type, "boolean");
  const keys = custody.properties.parent_keys;
  assert.equal(keys.type, "array");
  assert.equal(keys.items.type, "object");
  assert.equal(keys.items.additionalProperties, false);
  assert.deepEqual(keys.items.required, ["parent_key_id", "scheme", "public_key_pem"]);
  assert.deepEqual(keys.items.properties.scheme.enum, ["ed25519", "webauthn_es256"]);
  assert.equal(keys.items.properties.rp_id.type, "string");

  const deviceOwner = schema.$defs.deviceOwner;
  assert.equal(deviceOwner.properties.split_custody.$ref, "#/$defs/splitCustody");
});

test("policy contract declares additive routines, overall daily cap, and category budgets under rules", () => {
  const schema = JSON.parse(fs.readFileSync(schemaPath, "utf8"));
  const rules = schema.properties.rules.properties;

  assert.equal(rules.daily_cap_seconds.oneOf[0].type, "integer");
  assert.equal(rules.daily_cap_seconds.oneOf[0].minimum, 0);
  assert.equal(rules.daily_cap_seconds.oneOf[0].maximum, 86400);
  assert.equal(rules.daily_cap_seconds.oneOf[1].type, "null");

  assert.equal(rules.categories.type, "array");
  assert.equal(rules.categories.items.$ref, "#/$defs/categoryBudget");
  assert.deepEqual(schema.$defs.appCategory.enum, [
    "games",
    "social",
    "video",
    "audio",
    "image",
    "news",
    "maps",
    "productivity",
    "other",
  ]);
  assert.deepEqual(schema.$defs.categoryBudget.required, ["category", "daily_budget_seconds"]);
  assert.equal(schema.$defs.categoryBudget.properties.daily_budget_seconds.minimum, 0);
  assert.equal(schema.$defs.categoryBudget.properties.daily_budget_seconds.maximum, 86400);

  assert.equal(rules.schedules.$ref, "#/$defs/policySchedules");
  assert.equal(schema.$defs.policySchedules.properties.bedtime.$ref, "#/$defs/weeklySchedule");
  assert.equal(schema.$defs.policySchedules.properties.focus.items.$ref, "#/$defs/focusRoutine");
  for (const key of ["weekdays", "weekends", "mon", "tue", "wed", "thu", "fri", "sat", "sun"]) {
    assert.equal(schema.$defs.weeklySchedule.properties[key].$ref, "#/$defs/windowList");
    assert.equal(schema.$defs.focusRoutine.properties[key].$ref, "#/$defs/windowList");
  }
  assert.equal(schema.$defs.windowList.maxItems, 4);
  assert.equal(schema.$defs.windowList.items.$ref, "#/$defs/dailyWindow");
});
