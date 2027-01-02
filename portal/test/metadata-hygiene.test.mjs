// @ts-check
// The CI metadata hygiene gate: static-analysis scanner for portal UI sources and
// public repository documentation.
//
// Following the negative-control pattern in `portal/test/pii-log-linter.test.mjs`,
// synthetic leaky inputs are scanned first to prove every rule can fail before the
// real repository files are checked. Runs on Node built-ins only (zero extra packages).

import assert from "node:assert/strict";
import { readdirSync, readFileSync } from "node:fs";
import { join, relative } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

import { FORBIDDEN_UI_TOKENS } from "../src/lib/safe-copy.js";

const REPO_ROOT = fileURLToPath(new URL("../..", import.meta.url));

/**
 * Narrow, explicit allowlist for documented exceptions in public root docs and
 * non-UI technical tokens in portal templates.
 *
 * Each entry matches a specific relative file path (or prefix) and rule ID, and
 * requires the matched line to satisfy an explicit predicate so unrelated leaks
 * on other lines of the same file still fail.
 */
const ALLOWLIST = Object.freeze([
  // Server-side placeholder replaced before HTML is sent to the browser.
  Object.freeze({
    path: "portal/src/views/frame.js",
    ruleId: "view-html-comment",
    allow: (line) => line.includes('SIGN_OUT_SLOT = "<!--pd-sign-out-->"'),
  }),
  // Static client bundle script tags (not user-facing copy).
  Object.freeze({
    path: "portal/src/views/pages-auth.js",
    ruleId: "vendor-supabase-ui",
    allow: (line) => /<script\s+src="\/assets\/supabase\.js"><\/script>/.test(line),
  }),
  Object.freeze({
    path: "portal/src/views/pages-account.js",
    ruleId: "vendor-supabase-ui",
    allow: (line) => /<script\s+src="\/assets\/supabase\.js"><\/script>/.test(line),
  }),
  // Documented architecture links in PRIVACY.md (L6-L8).
  Object.freeze({
    path: "PRIVACY.md",
    ruleId: "internal-docs-path",
    allow: (line) =>
      /\[docs\/(?:01|06|15)\]\(docs\/(?:01-product-and-scope|06-security-and-integrity|15-threat-model)\.md\)/.test(
        line,
      ),
  }),
  // Public repository index/developer docs intentionally link to docs/ and tools/.
  Object.freeze({
    path: "README.md",
    ruleId: "internal-docs-path",
    allow: () => true,
  }),
  Object.freeze({
    path: "README.md",
    ruleId: "internal-tools-path",
    allow: () => true,
  }),
  Object.freeze({
    path: "supabase/README.md",
    ruleId: "internal-docs-path",
    allow: () => true,
  }),
  Object.freeze({
    path: "supabase/README.md",
    ruleId: "internal-tools-path",
    allow: () => true,
  }),
]);

/**
 * Strip JavaScript line (`//`) and block (`/* ... *\/`) comments while preserving
 * line numbers and leaving template/string literals (including HTML comments inside
 * template literals) intact.
 *
 * @param {string} source
 * @returns {string}
 */
function stripJsComments(source) {
  let out = "";
  let i = 0;
  let state = "code"; // code | single | double | template | lineComment | blockComment
  while (i < source.length) {
    const ch = source[i];
    const next = source[i + 1] ?? "";
    if (state === "lineComment") {
      if (ch === "\n") {
        state = "code";
        out += "\n";
      } else {
        out += " ";
      }
      i += 1;
      continue;
    }
    if (state === "blockComment") {
      if (ch === "*" && next === "/") {
        state = "code";
        out += "  ";
        i += 2;
      } else {
        out += ch === "\n" ? "\n" : " ";
        i += 1;
      }
      continue;
    }
    if (state === "single" || state === "double" || state === "template") {
      if (ch === "\\" && i + 1 < source.length) {
        out += ch + next;
        i += 2;
        continue;
      }
      if (
        (state === "single" && ch === "'") ||
        (state === "double" && ch === '"') ||
        (state === "template" && ch === "`")
      ) {
        state = "code";
      }
      out += ch;
      i += 1;
      continue;
    }
    // state === "code"
    if (ch === "/" && next === "/") {
      state = "lineComment";
      out += "  ";
      i += 2;
      continue;
    }
    if (ch === "/" && next === "*") {
      state = "blockComment";
      out += "  ";
      i += 2;
      continue;
    }
    if (ch === "'") state = "single";
    else if (ch === '"') state = "double";
    else if (ch === "`") state = "template";
    out += ch;
    i += 1;
  }
  return out;
}

/**
 * Determine which rule scopes apply to a relative repository path.
 *
 * @param {string} relPath
 * @returns {Set<string>}
 */
function scopesFor(relPath) {
  const scopes = new Set(["all"]);
  if (relPath.startsWith("portal/src/views/")) {
    scopes.add("views");
    scopes.add("ui");
  } else if (relPath.startsWith("portal/src/i18n/")) {
    scopes.add("ui");
  }
  return scopes;
}

/**
 * Check whether a finding is explicitly allowlisted.
 *
 * @param {string} relPath
 * @param {string} ruleId
 * @param {string} line
 * @returns {boolean}
 */
function isAllowed(relPath, ruleId, line) {
  return ALLOWLIST.some(
    (entry) => entry.path === relPath && entry.ruleId === ruleId && entry.allow(line),
  );
}

/**
 * Scan a single file's content and return structured findings with exact line numbers.
 *
 * @param {string} relPath
 * @param {string} content
 * @returns {Array<{ path: string, line: number, ruleId: string, excerpt: string }>}
 */
function scanContent(relPath, content) {
  const scopes = scopesFor(relPath);
  const rules = FORBIDDEN_UI_TOKENS.filter((rule) => scopes.has(rule.scope));
  const text = relPath.endsWith(".js") || relPath.endsWith(".mjs") ? stripJsComments(content) : content;
  const lines = text.split("\n");
  const findings = [];

  for (let idx = 0; idx < lines.length; idx += 1) {
    const line = lines[idx];
    for (const rule of rules) {
      if (!rule.pattern.test(line)) continue;
      if (isAllowed(relPath, rule.id, line)) continue;
      findings.push({
        path: relPath,
        line: idx + 1,
        ruleId: rule.id,
        excerpt: line.trim().slice(0, 120),
      });
    }
  }
  return findings;
}

/**
 * Recursively collect files under a directory.
 *
 * @param {string} dir
 * @returns {string[]}
 */
function walkFiles(dir) {
  const out = [];
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    const full = join(dir, entry.name);
    if (entry.isDirectory()) {
      out.push(...walkFiles(full));
    } else if (entry.isFile()) {
      out.push(full);
    }
  }
  return out.sort();
}

/** Target files covered by the CI metadata hygiene gate. */
function targetFiles() {
  const absolute = [
    ...walkFiles(join(REPO_ROOT, "portal", "src", "views")),
    ...walkFiles(join(REPO_ROOT, "portal", "src", "i18n")),
    join(REPO_ROOT, "README.md"),
    join(REPO_ROOT, "PRIVACY.md"),
    join(REPO_ROOT, "supabase", "README.md"),
  ];
  return absolute.map((abs) => ({
    abs,
    rel: relative(REPO_ROOT, abs).replaceAll("\\", "/"),
  }));
}

// ---------------------------------------------------------------------------
// Negative controls: every rule must prove it can fail
// ---------------------------------------------------------------------------

test("negative control: scanner catches GoTrue, Supabase UI copy, tools/, docs/, env vars, HTML comments, and project refs", () => {
  const uiFindings = scanContent(
    "portal/src/views/synthetic-leak.js",
    [
      "export function leakyPage() {",
      "  return `<p>GoTrue matches on the address.</p>",
      "    <p>Supabase sends no link for Google accounts.</p>",
      "    <code>tools/signing/cosign-offline.mjs keygen</code>",
      "    <code>docs/13-guard-hardening.md</code>",
      "    <code>PORTAL_DPC_DOWNLOAD_URL</code>",
      "    <!-- developer note about axe and Pa11y -->`;",
      "}",
    ].join("\n"),
  );
  const uiRuleIds = new Set(uiFindings.map((f) => f.ruleId));
  for (const expected of [
    "vendor-gotrue",
    "vendor-supabase-ui",
    "internal-tools-path",
    "internal-docs-path",
    "server-env-portal-dpc",
    "view-html-comment",
  ]) {
    assert.ok(uiRuleIds.has(expected), `expected scanner to catch ${expected} in view template`);
  }

  const localeFindings = scanContent(
    "portal/src/i18n/locales/en.js",
    [
      "export default {",
      '  "bad.supabase": "Configured in Supabase",',
      '  "bad.tools": "Run tools/verify-standalone/verify.html",',
      '  "bad.env": "Set PORTAL_DPC_SIGNER_CHECKSUM",',
      "};",
    ].join("\n"),
  );
  const localeRuleIds = new Set(localeFindings.map((f) => f.ruleId));
  assert.ok(localeRuleIds.has("vendor-supabase-ui"));
  assert.ok(localeRuleIds.has("internal-tools-path"));
  assert.ok(localeRuleIds.has("server-env-portal-dpc"));

  const docFindings = scanContent(
    "supabase/README.md",
    [
      "| Ref | `abcdefghijabcdefghij` |",
      "| API URL | `https://abcdefghijabcdefghij.supabase.co` |",
      "| Legacy | `raqtetzymzzqskhukgzp` |",
    ].join("\n"),
  );
  const docRuleIds = new Set(docFindings.map((f) => f.ruleId));
  assert.ok(docRuleIds.has("hosted-supabase-url"), "must catch 20-char hosted supabase.co URL");
  assert.ok(docRuleIds.has("supabase-project-ref"), "must catch 20-char project ref");

  const privacyFindings = scanContent(
    "PRIVACY.md",
    [
      "Valid ref: [docs/01](docs/01-product-and-scope.md)",
      "Self-hosted Supabase backend (`supabase/`)",
      "Leaked script: tools/generate_device_owner_qr.py",
      "Leaked doc: docs/99-secret-internal-runbook.md",
      "Leaked ref: https://abcdefghijabcdefghij.supabase.co",
    ].join("\n"),
  );
  const privacyRuleIds = new Set(privacyFindings.map((f) => f.ruleId));
  assert.ok(privacyRuleIds.has("internal-tools-path"), "PRIVACY.md must reject tools/ paths");
  assert.ok(privacyRuleIds.has("internal-docs-path"), "PRIVACY.md must reject non-allowlisted docs/ paths");
  assert.ok(privacyRuleIds.has("hosted-supabase-url"), "PRIVACY.md must reject hosted project URLs");
  assert.equal(
    privacyFindings.some((f) => f.line === 1 || f.line === 2),
    false,
    "allowlisted PRIVACY.md doc link and generic self-hosting mention must not trigger false positives",
  );
});

// ---------------------------------------------------------------------------
// Live repository hygiene check
// ---------------------------------------------------------------------------

test("portal views, locales, and public docs contain zero forbidden internal metadata tokens", () => {
  const allFindings = [];
  for (const file of targetFiles()) {
    const content = readFileSync(file.abs, "utf8");
    allFindings.push(...scanContent(file.rel, content));
  }

  if (allFindings.length > 0) {
    const report = allFindings
      .map((f) => `  ${f.path}:${f.line} [${f.ruleId}] ${f.excerpt}`)
      .join("\n");
    assert.fail(`Metadata hygiene gate found ${allFindings.length} violation(s):\n${report}`);
  }
});
