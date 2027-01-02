// @ts-check
// Existing-device recovery is continuity, not a second pairing path.

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";

import { PORTAL_COUNTDOWN_JS } from "../src/assets.js";
import {
  decodeRecoveryCode,
  encodeRecoveryCode,
  recoveryCodeIsFresh,
} from "../src/lib/portal-controls.js";
import { recoverySection, recoveryStateCopy, recoveryTargetChooser, restoreSection } from "../src/views/device-danger.js";
import { COUNTDOWN_SCRIPT_URL, countdownScript } from "../src/views/live-refresh.js";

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

  // The posted target is resolved against this family before the RPC sees it, and the
  // RPC is called with the chosen device, never with an id straight from the form.
  assert.match(handler, /deviceInFamily\(client, family, c\.req\.param\("deviceId"\)\)/);
  assert.match(handler, /const targetId = String\(formValue\(c, "target"\)/);
  assert.match(handler, /await deviceInFamily\(client, family, targetId\)/);
  assert.match(handler, /createDeviceRecoveryCode\(client, family\.id, target\.id, replace\)/);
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
  assert.match(view, /timeElement\(expires, t\("deviceDanger\.exactExpiry"\)\)/);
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

// ---------------------------------------------------------------------------
// The self-service flow: choose the exact device, then read the one code
// ---------------------------------------------------------------------------

const secondDevice = { id: "dev-other", nickname: "Spare phone", model: "Pixel 7a", enrollment_state: "active" };

test("the chooser lists every device with the four facts that tell them apart", () => {
  const html = recoveryTargetChooser([device, secondDevice], family.id);

  // One radio per device, named by id: the POST can only ever name one row.
  assert.match(html, /<input type="radio" name="target" value="dev-recovery" required>/);
  assert.match(html, /<input type="radio" name="target" value="dev-other" required>/);
  assert.equal((html.match(/name="target"/g) ?? []).length, 2);
  // Each row carries the family, the device id, the model and the nickname.
  assert.match(html, /Freya phone/);
  assert.match(html, /SM-F741U/);
  assert.match(html, /device dev-recovery · family fam-recovery/);
  assert.match(html, /Spare phone/);
  assert.match(html, /Pixel 7a/);
  assert.match(html, /device dev-other · family fam-recovery/);
  // No free-text field: there is no way to recover from a code alone.
  assert.doesNotMatch(html, /<input(?![^>]*type="radio")/);
});

test("a family with no phones says so instead of drawing an empty list", () => {
  const html = recoveryTargetChooser([], family.id);
  assert.match(html, /no phone to recover/);
  assert.doesNotMatch(html, /<fieldset/);
});

test("the section is a form over the selected device, not a code entry box", () => {
  const html = recoverySection(device, null, family.id, "csrf-token", { devices: [device, secondDevice] });

  assert.match(html, /data-recovery-form/);
  assert.match(html, /name="target"/);
  assert.doesNotMatch(html, /name="code"/, "a parent never types the code in: the phone does");
  // The target list is the family's, so the select can name a phone that is not this page's.
  assert.match(html, /value="dev-other"/);
});

test("issuance never offers a destructive control", () => {
  const html = recoverySection(device, null, family.id, "csrf-token");
  assert.doesNotMatch(html, /reset_device|remove|unenroll_device_owner/);
});

test("an issued code shows its expiry, its target and the single-use warning", () => {
  const html = recoverySection(device, code, family.id, "csrf-token");

  assert.match(html, /data-expires-at="2099-01-02T03:04:05\.000Z"/);
  assert.match(html, /<dl class="facts recovery-target-facts">/);
  assert.match(html, /<dd>fam-recovery<\/dd>/);
  assert.match(html, /<dd>dev-recovery<\/dd>/);
  assert.match(html, /<dd>SM-F741U<\/dd>/);
  assert.match(html, /<dd>Freya phone<\/dd>/);
  assert.match(html, /single-use/);
});

test("the countdown is an enhancement over a sentence that is already there", () => {
  const html = recoverySection(device, code, family.id, "csrf-token");
  const countdown = html.match(/<p class="meta recovery-countdown"[^>]*>([\s\S]*?)<\/p>/)?.[0] ?? "";

  // The server's own sentence is readable text, not something the script supplies.
  assert.match(countdown, /expires in [0-9]+ days/);
  // The script's slot ships hidden and empty, so scripts-off loses the ticking only.
  assert.match(countdown, /<span data-countdown data-enhance-only hidden><\/span>/);
  // And the exact moment is machine-readable.
  assert.match(countdown, /<time datetime="2099-01-02T03:04:05\.000Z" title="[^"]+ UTC">/);
});

test("a reused code and a new code say different things", () => {
  const reused = recoverySection(device, { ...code, reused: true }, family.id, "csrf-token");
  const minted = recoverySection(device, { ...code, reused: false }, family.id, "csrf-token");

  assert.match(reused, /This is the code you already had/);
  assert.match(reused, /Nothing new was created/);
  assert.match(minted, /A new code for the phone you selected/);
  assert.doesNotMatch(minted, /This is the code you already had/);
});

test("each server state has its own sentence and tone", () => {
  const cases = [
    ["reused", "ok", /code you already had/],
    ["minted", "ok", /Recovery code issued/],
    ["expired", "warn", /expired/],
    ["revoked", "warn", /revoked/],
    ["superseded", "warn", /replaced/],
    ["cross-family", "bad", /another family/],
    ["refused", "bad", /refused/],
  ];
  for (const [status, tone, sentence] of cases) {
    const copy = recoveryStateCopy({ status });
    assert.equal(copy.tone, tone, status);
    assert.match(copy.heading, sentence, status);
    assert.notEqual(copy.detail, "", status);
  }
  // An unknown or absent state renders nothing rather than a generic "ok".
  assert.deepEqual(recoveryStateCopy({}), { tone: "", heading: "", detail: "" });
  assert.deepEqual(recoveryStateCopy({ status: "made-up" }), { tone: "", heading: "", detail: "" });
});

test("a refused state is drawn on the page with its own tone", () => {
  const html = recoverySection(device, null, family.id, "csrf-token", { state: { status: "cross-family" } });
  assert.match(html, /id="device-recovery-code" class="notice bad"/);
  assert.match(html, /another family/);
});

test("the copy names recovery as distinct from pairing and from a reset", () => {
  const html = recoverySection(device, null, family.id, "csrf-token");
  assert.match(html, /This is not pairing/);
  assert.match(html, /does not clear app data/);
  assert.match(html, /Start over/);
});

test("a replace form and a revoke form exist only beside a code", () => {
  const withCode = recoverySection(device, code, family.id, "csrf-token");
  assert.match(withCode, /data-recovery-replace/);
  assert.match(withCode, /name="replace" value="1"/);
  assert.match(withCode, /data-recovery-revoke/);
  assert.match(withCode, /action="\/f\/fam-recovery\/devices\/dev-recovery\/recovery-code\/revoke"/);
  assert.match(withCode, /name="confirm" value="revoke"/);

  const without = recoverySection(device, null, family.id, "csrf-token");
  assert.doesNotMatch(without, /data-recovery-replace/);
  assert.doesNotMatch(without, /data-recovery-revoke/);
});

test("the revoke route requires the posted confirmation and never mints", () => {
  const route = source("routes/device-data.js");
  const handler = route.slice(route.indexOf("export async function postDeviceRecoveryRevoke"));

  assert.match(handler, /formValue\(c, "confirm"\)/);
  assert.match(handler, /revokeDeviceRecoveryCode\(client, family\.id, device\.id/);
  assert.doesNotMatch(handler, /createDeviceRecoveryCode/);
  assert.match(source("index.js"), /app\.post\("\/f\/:familyId\/devices\/:deviceId\/recovery-code\/revoke", postDeviceRecoveryRevoke\)/);
});

test("the one-shot cookie payload is filtered, timestamped and readable back", () => {
  const raw = encodeRecoveryCode({ ...code, seconds_remaining: 900, recovery_id: "rec-1", secret_extra: "drop me" });
  assert.doesNotMatch(raw, /secret_extra/);

  const decoded = decodeRecoveryCode(raw);
  assert.equal(decoded.code, code.code);
  assert.equal(decoded.device_id, device.id);
  assert.equal(decoded.seconds_remaining, 900);
  assert.equal(decoded.reused, false);

  // A tampered payload is dropped whole, not half-rendered.
  assert.equal(decodeRecoveryCode(JSON.stringify({ ...JSON.parse(raw), code: "" })), null);
  assert.equal(decodeRecoveryCode(JSON.stringify({ ...JSON.parse(raw), expires_at: "tomorrow" })), null);
  assert.equal(decodeRecoveryCode("not json"), null);
});

test("an expired code is never shown, even if the cookie survives", () => {
  const past = "2020-01-01T00:00:00.000Z";
  const issued = decodeRecoveryCode(encodeRecoveryCode({ ...code, expires_at: past }));
  assert.equal(recoveryCodeIsFresh(issued, Date.parse("2020-01-02T00:00:00.000Z")), false);
  assert.equal(recoveryCodeIsFresh(decodeRecoveryCode(encodeRecoveryCode(code)), Date.now()), true);
});

test("the countdown script writes only into its declared slot and stops at zero", () => {
  const js = PORTAL_COUNTDOWN_JS;
  assert.match(js, /querySelectorAll\("\[data-expires-at\]"\)/);
  assert.match(js, /querySelector\("\[data-countdown\]"\)/);
  assert.doesNotMatch(js, /innerHTML|outerHTML|insertAdjacentHTML|document\.write/);
  assert.doesNotMatch(js, /localStorage|sessionStorage/);
  assert.match(js, /seconds <= 0/);
});

test("the countdown script is served only where a code with an expiry is drawn", () => {
  assert.equal(countdownScript(null), "");
  assert.match(countdownScript(code), /<script src="\/assets\/recovery-countdown\.js" defer><\/script>/);
  assert.equal(COUNTDOWN_SCRIPT_URL, "/assets/recovery-countdown.js");
});
