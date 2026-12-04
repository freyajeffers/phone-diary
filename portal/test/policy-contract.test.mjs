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
});
