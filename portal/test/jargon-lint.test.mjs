// @ts-check
// Automated jargon-lint gate for Parent Portal primary family copy and the standalone verifier.
//
// Modeled on `pii-log-linter.test.mjs` and `ux-audit.test.mjs`:
//   1. Negative controls prove the scanner catches every forbidden jargon class and exempts
//      `<details data-technical-details>` containers so exact cryptographic strings stay intact.
//   2. Shared registry & formatter unit tests validate `contracts/plain-language-copy.json`
//      and Portal formatting helpers (`yesNo`, `formatTimestamp`, domain enum labels).
//   3. Rendered primary HTML for the cited Portal views and `tools/verify-standalone/verify.html`
//      is stripped of `<script>`, `<style>`, comments, and `data-technical-details` blocks and
//      checked for zero engineering jargon leaks.

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";

import { Window } from "happy-dom";

import {
  PLAIN_LANGUAGE_REGISTRY,
  auditTableLabel,
  commandKindLabel,
  commandStateLabel,
  custodyActionLabel,
  formatTimestamp,
  hardeningProfileLabel,
  sensitiveReadCategoryLabel,
  updateOutcomeLabel,
  yesNo,
} from "../src/lib/format.js";
import {
  coSignPage,
  custodyPage,
  devicePage,
  integrityPage,
  signInPage,
  updatesPage,
} from "../src/views.js";
import { technicalDetails } from "../src/views/primitives.js";

const VERIFY_HTML = readFileSync(new URL("../../tools/verify-standalone/verify.html", import.meta.url), "utf8");

/**
 * Parse HTML into a DOM tree (with script/CSS execution disabled), remove `<script>`,
 * `<style>`, and `<details data-technical-details>` subtrees, and return visible plain text
 * with single-pass HTML5 entity decoding.
 *
 * @param {string} html
 * @returns {string}
 */
export function extractPrimaryText(html) {
  const win = new Window({
    settings: {
      disableJavaScriptEvaluation: true,
      disableJavaScriptFileLoading: true,
      disableCSSFileLoading: true,
      disableIframePageLoading: true,
    },
  });
  try {
    const doc = new win.DOMParser().parseFromString(String(html ?? ""), "text/html");
    for (const el of doc.querySelectorAll("script, style, details[data-technical-details]")) {
      el.remove();
    }
    /** @type {string[]} */
    const parts = [];
    /** @param {import("happy-dom").Node} node */
    const collectText = (node) => {
      if (node.nodeType === 3) {
        const value = node.nodeValue?.trim();
        if (value) parts.push(value);
        return;
      }
      for (const child of node.childNodes) {
        collectText(child);
      }
    };
    if (doc.documentElement) collectText(doc.documentElement);
    return parts.join(" ").replace(/\s+/g, " ").trim();
  } finally {
    win.close();
  }
}

/** @type {ReadonlyArray<{ name: string, pattern: RegExp }>} */
const FORBIDDEN_JARGON = Object.freeze([
  { name: "backend vendor name (Supabase)", pattern: /\bSupabase\b/i },
  { name: "PBKDF2 formula", pattern: /\bPBKDF2(?:-HMAC-SHA256)?\b/i },
  { name: "Rekor transparency log jargon", pattern: /\bRekor\b/i },
  { name: "PEM block header", pattern: /BEGIN PUBLIC KEY|END PUBLIC KEY/ },
  { name: "repo signing CLI path", pattern: /tools\/signing\// },
  { name: "cosign domain separator", pattern: /\bPD_COSIGN_V1\b/ },
  { name: "Operation SAS jargon", pattern: /\bOperation SAS\b/ },
  { name: "APK/Signer SHA-256 label", pattern: /\b(?:APK|Signer) SHA-256\b/i },
  { name: "automatic-update object jargon", pattern: /\bautomatic-update object\b/i },
  { name: "F-Droid repository jargon", pattern: /\bF-Droid\b/i },
  { name: "raw signing_key_id", pattern: /\bsigning_key_id\b/ },
  {
    name: "raw snake_case domain token",
    pattern:
      /\b(?:unenroll_device_owner|bonus_time|override_allow|lost_mode|check_update|day_override|delete_family|publish_policy|reset_device|dead_letters)\b/,
  },
  {
    name: "raw ISO-8601 timestamp",
    pattern: /\b\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(?::\d{2})?(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})\b/,
  },
]);

/**
 * Find any forbidden jargon tokens in primary text outside `data-technical-details`.
 *
 * @param {string} html
 * @returns {string[]}
 */
export function findJargonLeaks(html) {
  const primary = extractPrimaryText(html);
  /** @type {string[]} */
  const leaks = [];
  for (const rule of FORBIDDEN_JARGON) {
    const hit = primary.match(rule.pattern);
    if (hit) leaks.push(`${rule.name}: ${JSON.stringify(hit[0])}`);
  }
  return leaks;
}

// ---------------------------------------------------------------------------
// Negative controls: prove the scanner bites on leaks and exempts technical details
// ---------------------------------------------------------------------------

test("negative control: jargon linter detects every forbidden token in primary HTML", () => {
  const leakyHtml = `<main>
    <p>Supabase sends no link for your account.</p>
    <p>Use PBKDF2-HMAC-SHA256 over PD_COSIGN_V1 for Operation SAS.</p>
    <p>Run tools/signing/cosign-offline.mjs keygen and paste -----BEGIN PUBLIC KEY-----.</p>
    <p>APK SHA-256 and Rekor log index for the automatic-update object in F-Droid.</p>
    <p>Command bonus_time with signing_key_id at 2026-12-21T16:00:00Z.</p>
  </main>`;
  const leaks = findJargonLeaks(leakyHtml);
  assert.equal(
    leaks.length,
    FORBIDDEN_JARGON.length,
    `expected all ${FORBIDDEN_JARGON.length} rules to fire; got ${leaks.length}: ${leaks.join("; ")}`,
  );
});

test("technical-details disclosure container exempts exact cryptographic verification strings", () => {
  const safeHtml = `<main>
    <p>Your family approved version 0.29.0.</p>
    ${technicalDetails({
      summary: "Technical details",
      body: `<p>APK SHA-256, Rekor log index 148291044, -----BEGIN PUBLIC KEY-----, tools/signing/cosign-offline.mjs, PBKDF2-HMAC-SHA256, PD_COSIGN_V1, 2026-12-21T16:00:00Z</p>`,
    })}
  </main>`;
  assert.deepEqual(findJargonLeaks(safeHtml), []);
});

test("extractPrimaryText strips non-standard script end tags and decodes HTML entities once", () => {
  const html = `<main>
    <p>Safe copy</p>
    <script>Supabase</script >
    <style>body { color: black; }</style >
    <!-- Supabase comment -->
    <p>&amp;lt;b&amp;gt;</p>
  </main>`;
  assert.equal(extractPrimaryText(html), "Safe copy &lt;b&gt;");
  assert.deepEqual(findJargonLeaks(html), []);
});

// ---------------------------------------------------------------------------
// Shared registry and formatting helper tests
// ---------------------------------------------------------------------------

test("shared plain-language copy registry matches contracts/plain-language-copy.json and defines all required domain vocabularies", () => {
  const contractUrl = new URL("../../contracts/plain-language-copy.json", import.meta.url);
  const contract = JSON.parse(readFileSync(contractUrl, "utf8"));
  assert.deepEqual(PLAIN_LANGUAGE_REGISTRY, contract);
  assert.equal(PLAIN_LANGUAGE_REGISTRY.version, 1);
  assert.equal(commandKindLabel("bonus_time"), "Grant bonus time");
  assert.equal(commandKindLabel("unenroll_device_owner"), "Stop managing this phone");
  assert.equal(commandKindLabel("UNENROLL_DEVICE_OWNER"), "Stop managing this phone");
  assert.equal(commandKindLabel("override_allow"), "Allow app temporarily");
  assert.equal(commandStateLabel("queued"), "Waiting");
  assert.equal(commandStateLabel("applied"), "Applied");
  assert.equal(sensitiveReadCategoryLabel("diary"), "Diary");
  assert.equal(sensitiveReadCategoryLabel("screen_text"), "Screen text");
  assert.equal(custodyActionLabel("delete_family"), "Deleting the family");
  assert.equal(custodyActionLabel("reset_device"), "Resetting the phone");
  assert.equal(updateOutcomeLabel("AWAITING_PARENT_PIN"), "Waiting for a parent to approve the next update");
  assert.equal(updateOutcomeLabel("NO_UPDATE"), "Up to date");
  assert.equal(auditTableLabel("dead_letters"), "Set-aside record");
  assert.equal(auditTableLabel("events"), "Activity record");
  assert.equal(hardeningProfileLabel("standard"), "Standard");

  // Unknown snake_case falls back to plain words, never raw underscores.
  assert.equal(commandKindLabel("future_action"), "Future action");
  assert.equal(yesNo(true), "Yes");
  assert.equal(yesNo(false), "No");
  assert.equal(yesNo("true"), "Yes");
  assert.equal(yesNo("false"), "No");
  assert.equal(yesNo(null), "Unknown");
  assert.match(formatTimestamp("2026-12-21T16:00:00Z", "UTC"), /Dec 21, 2026.*UTC/);
  assert.equal(formatTimestamp("", "UTC"), "Unknown");
});

// ---------------------------------------------------------------------------
// Cited Portal views and standalone verifier pass the jargon lint
// ---------------------------------------------------------------------------

test("cited Portal pages and standalone verifier contain zero jargon in primary copy", () => {
  const family = { id: "fam-1", name: "Winslow household" };
  const device = {
    id: "dev-1",
    nickname: "Child phone",
    model: "Pixel 7a",
    info: { device_owner: "true" },
  };
  const common = { family, device, email: "parent@example.test", csrf: "csrf-token" };
  const apkSha = "ab".repeat(32);
  const signerSha = "cd".repeat(32);

  const pages = [
    {
      name: "signInPage",
      html: signInPage({ csrf: "csrf-token", emailSignIn: true, passkeysAvailable: true }),
    },
    {
      name: "updatesPage (pinned + candidate)",
      html: updatesPage({
        ...common,
        gate: {
          mode: "parent_pinned",
          allowed_version_code: 2026121301,
          allowed_apk_sha256: apkSha,
          allowed_signer_sha256: signerSha,
          expires_at: "2026-12-21T16:00:00Z",
          git_tag: "v0.29.0",
          rekor_log_index: 148291044,
        },
        candidate: {
          versionCode: 2026121301,
          versionName: "0.29.0",
          sha256: apkSha,
          signerDigests: [signerSha],
          size: 41852911,
          fileName: "com.jeffers.phonediary_2026121301.apk",
        },
        repository: { ok: true },
        policyBody: { device_owner: { auto_update: { enabled: true } } },
        latched: true,
        canApprove: true,
        policyRevision: 4,
      }),
    },
    {
      name: "updatesPage (no auto-update settings)",
      html: updatesPage({
        ...common,
        gate: null,
        candidate: {
          versionCode: 2026121301,
          versionName: "0.29.0",
          sha256: apkSha,
          signerDigests: [signerSha],
          size: 41852911,
          fileName: "com.jeffers.phonediary_2026121301.apk",
        },
        repository: { ok: true },
        policyBody: { device_owner: { auto_update: true } },
        latched: false,
        canApprove: true,
        policyRevision: 4,
      }),
    },
    {
      name: "custodyPage",
      html: custodyPage({
        family,
        csrf: "csrf-token",
        listing: { keys: [], isOwner: true },
        standing: { active: 1, holders: 1, latched: false, ready: false, missingKeys: 1, missingHolders: 1, myKeys: [] },
        rpId: "portal.example.test",
        canManage: true,
      }),
    },
    {
      name: "coSignPage",
      html: coSignPage({
        family,
        csrf: "csrf-token",
        action: "delete_family",
        title: "Co-sign family deletion",
        summary: "Both parents must approve deleting the family.",
        challenge: "challenge-token",
        sha256: apkSha,
        offline: "PD_COSIGN_V1|delete_family|abc",
        keys: [{ parent_key_id: "key-1", label: "Kitchen card", scheme: "ed25519" }],
        returnPath: "/f/fam-1",
        intent: { pd_action: "delete_family" },
      }),
    },
    {
      name: "devicePage",
      html: devicePage({
        ...common,
        policy: { current_revision: 3 },
        revision: {
          revision: 3,
          published_at: "2026-12-06T17:00:00Z",
          signing_key_id: "local-dev-1",
          body: { rules: { apps: [{ package: "com.android.chrome", daily_budget_seconds: 1800 }] } },
        },
        usageRows: [],
        commands: [
          { id: "c1", kind: "bonus_time", state: "applied", issued_at: "2026-12-06T17:00:00Z", applied_at: "2026-12-06T17:05:00Z" },
          { id: "c2", kind: "override_allow", state: "queued", issued_at: "2026-12-06T17:10:00Z" },
          { id: "c3", kind: "unenroll_device_owner", state: "queued", issued_at: "2026-12-06T17:12:00Z" },
        ],
      }),
    },
    {
      name: "integrityPage",
      html: integrityPage({
        family,
        role: "owner",
        bundle: {
          audit: {
            sensitive_reads: [
              { target_id: "dev-1", detail: { category: "screen_text", rows: 4 }, created_at: "2026-12-06T17:00:00Z" },
            ],
          },
          devices: [device],
        },
      }),
    },
    {
      name: "tools/verify-standalone/verify.html",
      html: VERIFY_HTML,
    },
  ];

  /** @type {string[]} */
  const failures = [];
  for (const page of pages) {
    const leaks = findJargonLeaks(page.html);
    if (leaks.length > 0) failures.push(`${page.name}: ${leaks.join("; ")}`);
  }
  assert.deepEqual(failures, [], `jargon leaked into primary family copy:\n  ${failures.join("\n  ")}`);
});
