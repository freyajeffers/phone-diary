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
