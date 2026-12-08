// @ts-check
// The break-glass code, computed by a third implementation.
//
// `contracts/breakglass-vectors.json` is read by the Kotlin unit test, by the SQL pgTAP
// suite (the same constants, pinned there by hand) and by this file. Three implementations
// that each test only themselves can disagree for months; one fixture all three must
// reproduce is what makes a parent's code work on a phone.

import { createHash, createHmac } from "node:crypto";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import assert from "node:assert/strict";

import {
  BREAKGLASS_SCOPES,
  breakGlassErrorKey,
  breakGlassScope,
  breakGlassSecondsLeft,
} from "../src/lib/breakglass.js";

const vectors = JSON.parse(readFileSync(new URL("../../contracts/breakglass-vectors.json", import.meta.url), "utf8"));

/** @param {string} hex */
const bytes = (hex) => Buffer.from(hex, "hex");

/**
 * HKDF-SHA256, extract + one expand block (RFC 5869).
 * @param {Buffer} ikm
 * @param {Buffer} salt
 * @param {Buffer} info
 */
function hkdf(ikm, salt, info) {
  const prk = createHmac("sha256", salt.length ? salt : Buffer.alloc(32)).update(ikm).digest();
  return createHmac("sha256", prk)
    .update(Buffer.concat([info, Buffer.from([1])]))
    .digest();
}

/**
 * RFC 6238 TOTP over HMAC-SHA256.
 * @param {Buffer} key
 * @param {number} counter
 * @param {number} digits
 */
function totp(key, counter, digits = 8) {
  const message = Buffer.alloc(8);
  message.writeBigUInt64BE(BigInt(counter));
  const mac = createHmac("sha256", key).update(message).digest();
  const offset = mac[mac.length - 1] & 0x0f;
  const binary =
    ((mac[offset] & 0x7f) << 24) | (mac[offset + 1] << 16) | (mac[offset + 2] << 8) | mac[offset + 3];
  return String(binary % 10 ** digits).padStart(digits, "0");
}

test("HKDF matches RFC 5869 test case 1", () => {
  const okm = hkdf(bytes(vectors.rfc5869.ikm_hex), bytes(vectors.rfc5869.salt_hex), bytes(vectors.rfc5869.info_hex));
  assert.equal(okm.toString("hex"), vectors.rfc5869.okm32_hex);
});

test("TOTP matches the RFC 6238 SHA-256 vectors at eight digits", () => {
  const key = Buffer.from(vectors.rfc6238.key_ascii, "utf8");
  for (const testCase of vectors.rfc6238.cases) {
    assert.equal(totp(key, testCase.counter, vectors.rfc6238.digits), testCase.code, `counter ${testCase.counter}`);
  }
});

test("every scope derives its own key and code", () => {
  const { seed_hex: seedHex, device_id: deviceId, period_seconds: period, digits } = vectors.device;
  assert.equal(period, 30);
  assert.equal(digits, 8);
  for (const entry of vectors.device.scopes) {
    const key = hkdf(bytes(seedHex), Buffer.from(deviceId, "utf8"), Buffer.from(`pd:bg:v1:${entry.scope}`, "utf8"));
    assert.equal(key.toString("hex"), entry.key_hex, `${entry.scope} key`);
    assert.equal(totp(key, entry.step, digits), entry.code, `${entry.scope} code`);
  }
});

test("no two scopes share a code at the same step", () => {
  const codes = vectors.device.scopes.map((entry) => entry.code);
  assert.equal(new Set(codes).size, codes.length);
});

test("the Kotlin verifier pins the same period, digits and info prefix", () => {
  const source = readFileSync(
    new URL("../../android/core-security/src/main/java/com/jeffers/phonediary/security/BreakGlass.kt", import.meta.url),
    "utf8",
  );
  assert.match(source, /const val DIGITS = 8\b/);
  assert.match(source, /const val PERIOD_SECONDS = 30L\b/);
  assert.match(source, /const val INFO_PREFIX = "pd:bg:v1:"/);
  for (const scope of ["bonus_30m", "dns_pause_15m", "exit_focus", "unenroll"]) {
    assert.ok(source.includes(`"${scope}"`), `${scope} is missing from the Kotlin scope list`);
  }
});

test("the SQL derivation pins the same period, digits and info prefix", () => {
  const source = readFileSync(
    new URL("../../supabase/migrations/20261207130000_breakglass_totp.sql", import.meta.url),
    "utf8",
  );
  assert.match(source, /'pd:bg:v1:' \|\| p_scope/);
  assert.match(source, /period_seconds smallint not null default 30/);
  assert.match(source, /digits smallint not null default 8/);
  for (const scope of ["bonus_30m", "dns_pause_15m", "exit_focus", "unenroll"]) {
    assert.ok(source.includes(`'${scope}'`), `${scope} is missing from the SQL scope list`);
  }
});

test("the scope list is closed and unenroll is marked owner-only", () => {
  assert.equal(breakGlassScope("make_me_a_sandwich"), null);
  assert.equal(breakGlassScope("unenroll")?.ownerOnly, true);
  // The portal cannot see the caller's role on this page; the RPC refuses a parent's
  // unenroll request, so the label — not a hidden option — is what tells them why.
  assert.match(breakGlassScope("unenroll").label, /\(owners only\)/);
  assert.equal(BREAKGLASS_SCOPES.filter((scope) => scope.ownerOnly).length, 1);
});

test("a refusal keeps its reason", () => {
  assert.equal(breakGlassErrorKey(new Error("PT404 | BREAKGLASS_NOT_SET_UP | no seed")), "breakglass-not-set-up");
  assert.equal(breakGlassErrorKey(new Error("PT500 | BREAKGLASS_KEK_MISSING")), "breakglass-unavailable");
  assert.equal(breakGlassErrorKey(new Error("PT403 | FORBIDDEN")), "breakglass-forbidden");
  assert.equal(breakGlassErrorKey(new Error("PT429 | RATE_LIMITED")), "breakglass-rate-limited");
  assert.equal(breakGlassErrorKey(new Error("boom")), "breakglass-failed");
});

test("an issued code reports how long it is worth showing", () => {
  const now = Date.parse("2026-12-07T10:00:00Z");
  assert.equal(breakGlassSecondsLeft("2026-12-07T10:00:30Z", now), 30);
  assert.equal(breakGlassSecondsLeft("2026-12-07T09:59:00Z", now), 0);
  assert.equal(breakGlassSecondsLeft("not a date", now), 0);
});
