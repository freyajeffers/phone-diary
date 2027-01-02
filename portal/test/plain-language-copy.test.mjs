// @ts-check
// Regression tests for plain-language family copy and collapsible technical details.

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import path from "node:path";
import test from "node:test";
import { Window } from "happy-dom";

process.env.SUPABASE_ANON_KEY ||= "test-anon-key";
process.env.SUPABASE_URL ||= "http://127.0.0.1:54321";

const { commandKindLabel } = await import("../src/lib/format.js");
const { custodyPage, devicePage, signInPage, updatesPage } = await import("../src/views.js");
const { custodyStanding } = await import("../src/lib/custody.js");
const { gateForCandidate, TRUSTED_SELF_SIGNER_SHA256 } = await import("../src/lib/updates.js");

const ROOT = path.resolve(import.meta.dirname, "../..");

/**
 * Parse trusted test HTML with happy-dom and return visible text after removing
 * elements matching `excludeSelector` (for example `"script"` or `"details, script"`).
 *
 * @param {string} html
 * @param {string} excludeSelector
 */
function visibleTextWithout(html, excludeSelector) {
  const window = new Window({
    settings: {
      disableCSSFileLoading: true,
      disableJavaScriptEvaluation: true,
      disableJavaScriptFileLoading: true,
    },
  });
  try {
    window.document.body.innerHTML = html;
    for (const el of window.document.body.querySelectorAll(excludeSelector)) {
      el.remove();
    }
    return window.document.body.textContent ?? "";
  } finally {
    window.happyDOM.close();
  }
}

test("commandKindLabel maps raw command tokens to plain family labels", () => {
  assert.equal(commandKindLabel("pause"), "Pause the phone");
  assert.equal(commandKindLabel("resume"), "Resume now");
  assert.equal(commandKindLabel("lost_mode"), "Lost mode");
  assert.equal(commandKindLabel("bonus_time"), "Grant bonus time");
  assert.equal(commandKindLabel("override_allow"), "Allow app temporarily");
  assert.equal(commandKindLabel("check_update"), "Check for app update");
  assert.equal(commandKindLabel("unenroll_device_owner"), "Stop managing this phone");
  assert.equal(commandKindLabel("UNENROLL_DEVICE_OWNER"), "Stop managing this phone");
  assert.equal(commandKindLabel("custom_action"), "Custom action");
  assert.equal(commandKindLabel(""), "Unknown command");
});

test("sign-in page does not mention Supabase in visible copy", () => {
  const html = signInPage({ csrf: "csrf-1", emailSignIn: true });
  const visible = visibleTextWithout(html, "script");
  assert.doesNotMatch(visible, /Supabase/i);
  assert.match(visible, /Accounts created with Google/);
});

test("updates page shows version, readable expiry, and release notes first and moves hashes into details", () => {
  const apkSha = "ab".repeat(32);
  const candidate = {
    versionCode: 2026121301,
    versionName: "0.29.0",
    sha256: apkSha,
    signerDigests: [TRUSTED_SELF_SIGNER_SHA256],
    size: 41852911,
    fileName: "com.jeffers.phonediary_2026121301.apk",
  };
  const gate = gateForCandidate({
    ...candidate,
    expiresAt: "2026-12-21T16:00:00Z",
    gitTag: "v0.29.0",
    rekorLogIndex: 148291044,
  });
  const html = updatesPage({
    family: { id: "f1", name: "Winslow household" },
    device: { id: "d1", nickname: "Phone" },
    email: "parent@example.test",
    csrf: "csrf-1",
    gate,
    candidate,
    repository: { ok: true },
    policyBody: { rules: {} },
    canApprove: true,
    policyRevision: 3,
  });

  const primary = visibleTextWithout(html, "details, script");
  assert.match(primary, /v0\.29\.0/);
  assert.match(primary, /Dec 21, 2026, 4:00 PM UTC/);
  assert.match(primary, /Release notes for v0\.29\.0/);
  assert.doesNotMatch(primary, /APK SHA-256|Signer SHA-256|Rekor log index|automatic-update object/);
  assert.doesNotMatch(primary, new RegExp(apkSha));

  // All cryptographic fields remain verbatim inside collapsed <details>.
  assert.match(html, new RegExp(apkSha));
  assert.match(html, new RegExp(TRUSTED_SELF_SIGNER_SHA256));
  assert.match(html, /148291044/);
});

test("custody page moves CLI keygen command and PEM headers into collapsed Technical details", () => {
  const html = custodyPage({
    family: { id: "f1", name: "Winslow household" },
    csrf: "csrf-1",
    rpId: "portal.example.test",
    listing: { split_custody_latched: false, isOwner: true, keys: [] },
    standing: custodyStanding({ split_custody_latched: false, keys: [] }),
  });

  const primary = visibleTextWithout(html, "details, script");
  assert.doesNotMatch(primary, /cosign-offline\.mjs|BEGIN PUBLIC KEY/);
  assert.match(html, /<details>[\s\S]*?tools\/signing\/cosign-offline\.mjs keygen[\s\S]*?-----BEGIN PUBLIC KEY-----[\s\S]*?<\/details>/);
});

test("device page renders plain command labels and moves signing_key_id into collapsed Technical details", () => {
  const html = devicePage({
    device: { id: "d1", nickname: "Sam phone", last_seen_at: "2026-12-14T18:00:00Z", info: { device_owner: "true" } },
    policy: { current_revision: 4 },
    revision: { revision: 4, body: { rules: { apps: [] } }, published_at: "2026-12-14T17:00:00Z", signing_key_id: "key-prod-2026" },
    usageRows: [],
    commands: [
      { kind: "bonus_time", state: "applied", issued_at: "2026-12-14T17:30:00Z", applied_at: "2026-12-14T17:31:00Z" },
      { kind: "check_update", state: "queued", issued_at: "2026-12-14T17:40:00Z" },
    ],
    family: { id: "f1", name: "Winslow household" },
    email: "parent@example.test",
    csrf: "csrf-1",
  });

  const primary = visibleTextWithout(html, "details, script");
  assert.match(primary, /Grant bonus time/);
  assert.match(primary, /Check for app update/);
  assert.doesNotMatch(primary, /\b(bonus_time|check_update)\b/);
  assert.doesNotMatch(primary, /key-prod-2026/);
  assert.match(html, /<details>[\s\S]*?<summary>Technical details<\/summary>[\s\S]*?key-prod-2026[\s\S]*?<\/details>/);
});

test("standalone verify.html introduces six verification words in plain language and collapses SAS formula", () => {
  const html = readFileSync(path.join(ROOT, "tools/verify-standalone/verify.html"), "utf8");
  const mainBody = html.match(/<main>([\s\S]*?)<\/main>/i)?.[1] ?? "";
  const primary = visibleTextWithout(mainBody, "details, script");
  assert.match(primary, /Six verification words/);
  assert.doesNotMatch(primary, /Operation SAS|PBKDF2-HMAC-SHA256|PD_COSIGN_V1/);
  assert.match(mainBody, /<details><summary>Technical details<\/summary>[\s\S]*?Operation SAS[\s\S]*?PBKDF2-HMAC-SHA256[\s\S]*?PD_COSIGN_V1[\s\S]*?<\/details>/);
});
