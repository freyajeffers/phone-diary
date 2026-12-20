// @ts-check
// Existing-device recovery is continuity, not a second pairing path.

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";

import { recoverySection, restoreSection } from "../src/views/device-danger.js";

const family = { id: "fam-recovery" };
const device = { id: "dev-recovery", nickname: "Freya phone", model: "SM-F741U" };
const future = "2099-01-02T03:04:05.000Z";
const code = {
  code: "ABCDEF0123456789ABCD",
  expires_at: future,
  family_id: family.id,
  device_id: device.id,
  nickname: device.nickname,
  model: device.model,
};

/** @param {string} path */
const source = (path) => readFileSync(new URL(`../src/${path}`, import.meta.url), "utf8");

test("recovery names the exact target and distinguishes continuity from reset", () => {
  const html = recoverySection(device, code, family.id, "csrf-token");

  assert.match(html, /Recover this existing phone/);
  assert.match(html, /id="device-recovery-code" class="notice ok" role="status"/);
  assert.match(html, /Recovery code issued for this phone/);
  assert.match(html, /Freya phone \(SM-F741U\)/);
  assert.match(html, /bound to device dev-recovery/);
  assert.match(html, /Start over/);
  assert.match(html, /single-use/);
});

test("the displayed expiry is machine-readable and exact", () => {
  const html = recoverySection(device, code, family.id, "csrf-token");

  assert.match(html, /expires in [0-9]+ days/);
  assert.match(html, /<time datetime="2099-01-02T03:04:05\.000Z" title="[^\"]+ UTC">exact expiry<\/time>/);
});

test("issuance carries CSRF, exact family/device route, and explicit replacement", () => {
  const html = recoverySection(device, code, family.id, "csrf-token");

  assert.match(html, /action="\/f\/fam-recovery\/devices\/dev-recovery\/recovery-code"/g);
  assert.match(html, /name="csrf" value="csrf-token"/g);
  assert.match(html, /name="replace" value="1"/);
  assert.match(html, /Revoke it and issue a new code/);
});

test("a fresh section offers issuance, not a fake reuse action", () => {
  const html = recoverySection(device, null, family.id, "csrf-token");

  assert.match(html, /Issue a recovery code/);
  assert.doesNotMatch(html, /Revoke it and issue a new code/);
  assert.doesNotMatch(html, /name="replace"/);
});

test("the device route consumes the one-shot cookie and supplies the result to the page", () => {
  const route = source("routes/device.js");
  assert.match(route, /DEVICE_RECOVERY_CODE_COOKIE/);
  assert.match(route, /deleteCookie\(c, DEVICE_RECOVERY_CODE_COOKIE/);
  assert.match(route, /recoveryCode,/);
});

test("the POST uses the parent session and exact device lookup before the RPC", () => {
  const route = source("routes/device-data.js");
  const handler = route.slice(route.indexOf("export async function postDeviceRecoveryCode"));

  assert.match(handler, /deviceInFamily\(client, family, c\.req\.param\("deviceId"\)\)/);
  assert.match(handler, /createDeviceRecoveryCode\(client, family\.id, device\.id, replace\)/);
  assert.match(handler, /setCookie\(c, DEVICE_RECOVERY_CODE_COOKIE/);
  assert.doesNotMatch(handler, /service_role|SERVICE_ROLE_KEY/i);
});

test("the route is registered separately from restore and pairing", () => {
  const index = source("index.js");
  assert.match(index, /app\.post\("\/f\/:familyId\/devices\/:deviceId\/recovery-code", postDeviceRecoveryCode\)/);
  assert.match(source("lib/queries.js"), /rpc_create_device_recovery_code_v1/);
});

test("the recovery renderer uses the shared time element contract", () => {
  const view = source("views/device-danger.js");
  assert.match(view, /timeElement\(expires, "exact expiry"\)/);
  assert.match(view, /timeUntil\(expires\)/);
});

test("each issued code is drawn as a scannable square beside its letters", () => {
  const recovery = recoverySection(device, code, family.id, "csrf-token");
  assert.match(recovery, /<svg [^>]*role="img"/);
  assert.match(recovery, /aria-label="Recovery code for Freya phone \(SM-F741U\)/);
  // The letters stay: a cracked lens or a code read aloud cannot use a photograph.
  assert.match(recovery, /class="restore-code">ABCDEF0123456789ABCD</);

  const restore = restoreSection(device, { code: "ABCDEFGHJK", expiresAt: future }, family.id, "csrf-token");
  assert.match(restore, /<svg [^>]*role="img"/);
  assert.match(restore, /aria-label="Restore code for Freya phone/);
  assert.match(restore, /id="device-restore-code" class="notice ok" role="status"/);
  assert.match(restore, /Restore code issued for this phone/);
  assert.doesNotMatch(restore, /Generate a restore code/);
  assert.match(restore, /class="restore-code">ABCDEFGHJK</);
});

test("a fresh section draws no square, because there is no code to draw", () => {
  const html = recoverySection(device, null, family.id, "csrf-token");
  assert.doesNotMatch(html, /<svg/);
});
