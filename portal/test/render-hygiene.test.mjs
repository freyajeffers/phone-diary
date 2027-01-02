// @ts-check
// Render hygiene & error-allowlist regression gate.
//
// Ensures user-facing HTML never leaks raw RPC error strings, raw deletion-receipt
// reason codes, internal vendor names, repository script/doc paths, server env var
// names, or developer HTML comments.

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";

process.env.SUPABASE_ANON_KEY ||= "test-anon-key-for-render-hygiene";
process.env.SUPABASE_URL ||= "http://127.0.0.1:54321";

const { runWithLocale } = await import("../src/i18n/index.js");
const { SIGN_OUT_SLOT } = await import("../src/views/frame.js");
const { deletionReceiptReasonSentence } = await import("../src/views/pages-deletion.js");
const {
  cosignPrepareErrorSentence,
  cosignPrepareFailure,
  getCoSignAction,
} = await import("../src/routes/custody.js");
const {
  accountPage,
  coSignPage,
  custodyPage,
  deletionReceiptPage,
  integrityPage,
  layout,
  managedPhonePage,
  policyPage,
  provisionPage,
  signInPage,
} = await import("../src/views.js");

const REPO_ROOT = new URL("../..", import.meta.url).pathname;

const FORBIDDEN_RENDER_PATTERNS = [
  { name: "Supabase vendor name", re: /\bSupabase\b/ },
  { name: "GoTrue vendor name", re: /\bGoTrue\b/ },
  { name: "internal tools/ path", re: /tools\// },
  { name: "internal docs/ path", re: /(?<!\/)docs\// },
  { name: "server env var PORTAL_DPC_", re: /PORTAL_DPC_/ },
  { name: "a11y tool name axe", re: /\baxe\b/ },
  { name: "a11y tool name Pa11y", re: /\bPa11y\b/ },
];

const FORBIDDEN_RENDER_LITERALS = [
  { name: "HTML comment start", token: "<!--" },
  { name: "HTML comment end", token: "-->" },
  { name: "HTML comment end (--!>)", token: "--!>" },
];

/** @param {string} html */
function withoutSignOutSlot(html) {
  return html.replaceAll(SIGN_OUT_SLOT, "");
}

/** @param {string} label @param {string} html */
function assertHtmlHygiene(label, html) {
  const rendered = withoutSignOutSlot(html);
  for (const { name, re } of FORBIDDEN_RENDER_PATTERNS) {
    assert.doesNotMatch(
      rendered,
      re,
      `${label} must not contain ${name}`,
    );
  }
  for (const { name, token } of FORBIDDEN_RENDER_LITERALS) {
    assert.ok(
      !rendered.includes(token),
      `${label} must not contain ${name}`,
    );
  }
}

test("assertHtmlHygiene rejects HTML comment delimiters including --!>", () => {
  assert.throws(
    () => assertHtmlHygiene("comment start", "<div><!-- note</div>"),
    (err) => err instanceof Error && err.message.includes("HTML comment start"),
  );
  assert.throws(
    () => assertHtmlHygiene("comment end", "<div>note --></div>"),
    (err) => err instanceof Error && err.message.includes("HTML comment end"),
  );
  assert.throws(
    () => assertHtmlHygiene("comment end bang", "<div>note --!></div>"),
    (err) => err instanceof Error && err.message.includes("HTML comment end (--!>)"),
  );
});

test("cosignPrepareFailure and cosignPrepareErrorSentence map RPC errors via allowlist only", () => {
  assert.equal(cosignPrepareFailure({ code: "PT409", message: "CONFLICT_STATE" }), "not_requested");
  assert.equal(cosignPrepareFailure({ code: "PT404", message: "NOT_FOUND" }), "device_not_found");
  assert.equal(cosignPrepareFailure({ code: "PT403", message: "FORBIDDEN" }), "forbidden");
  assert.equal(cosignPrepareFailure({ code: "PT400", message: "VALIDATION_FAILED" }), "invalid_action");
  assert.equal(
    cosignPrepareFailure({ code: "PGRST999", message: "relation public.deletion_jobs failed", details: "secret_col=42" }),
    "prepare_failed",
  );

  const sentence = cosignPrepareErrorSentence("prepare_failed", "delete_family");
  assert.ok(sentence.length > 0);
  assert.doesNotMatch(sentence, /PGRST|deletion_jobs|secret_col/);
});

test("getCoSignAction never reflects raw rpc_prepare_destructive_action_v1 details or message", async () => {
  const rawDetails = "pg_internal_detail: relation public.deletion_jobs does not exist";
  const rawMessage = "PGRST301: raw PostgREST failure details";

  const mockContext = {
    req: {
      query: (/** @type {string} */ key) => (key === "action" ? "delete_family" : ""),
      raw: new Request("https://portal.example.test/f/fam1/custody/cosign?action=delete_family"),
    },
    get: (/** @type {string} */ key) => {
      if (key === "client") {
        return {
          rpc: async () => ({
            data: null,
            error: {
              code: "PT409",
              message: rawMessage,
              details: rawDetails,
            },
          }),
        };
      }
      if (key === "family") return { id: "fam1", name: "Winslow household", role: "owner" };
      if (key === "session") return { user_id: "user-1", email: "parent@example.com" };
      if (key === "csrf") return "csrf-token";
      if (key === "locale") return "en";
      return undefined;
    },
    set: () => {},
    header: () => {},
    html: (/** @type {string} */ body, /** @type {number} */ status) => ({ body, status }),
  };

  const response = await getCoSignAction(mockContext);
  assert.equal(response.status, 409);
  assert.ok(!response.body.includes(rawDetails), "raw prepared.error.details must not appear in HTML");
  assert.ok(!response.body.includes(rawMessage), "raw prepared.error.message must not appear in HTML");
  assert.match(response.body, /Request the family deletion first, then return here to add the second signature\./);
  assertHtmlHygiene("getCoSignAction error page", response.body);
});

test("deletionReceiptPage maps known reasons and never echoes arbitrary receipt.reason values", () => {
  const baseReceipt = {
    receipt: {
      v: 1,
      completed_at: "2026-12-06T18:00:00Z",
      counts: { devices: 1, device_events: 12 },
      audit: { entries: 4, broken: 0, head: "a".repeat(64) },
    },
    key_id: "host-hmac-sha256-v1",
    schema_version: 1,
    payload_sha256: "b".repeat(64),
    signature: "c".repeat(64),
  };

  assert.equal(
    deletionReceiptReasonSentence("payload-changed"),
    "The stored receipt contents no longer match their recorded digest.",
  );
  assert.equal(
    deletionReceiptReasonSentence("signature-mismatch"),
    "The receipt signature did not match.",
  );
  assert.equal(
    deletionReceiptReasonSentence("fingerprint-mismatch"),
    "The receipt does not match the family record it claims to describe.",
  );

  const arbitraryReason = "INTERNAL_HMAC_KEY_MISMATCH_0xDEADBEEF";
  const page = deletionReceiptPage({
    receipt: { ...baseReceipt, valid: false, reason: arbitraryReason },
    code: "d".repeat(64),
  });
  assert.ok(!page.includes(arbitraryReason), "arbitrary receipt.reason must never be echoed");
  assert.match(page, /Its authenticity could not be confirmed\./);
  assertHtmlHygiene("deletionReceiptPage invalid", layout({ title: "Deletion receipt", body: page }));
});

test("key rendered portal pages contain no forbidden internal metadata in en or es", () => {
  const family = { id: "fam1", name: "Winslow household", role: "owner" };
  const device = { id: "dev1", nickname: "Freya's phone" };
  const csrf = "csrf-token";

  for (const locale of ["en", "es"]) {
    runWithLocale(locale, () => {
      const pages = [
        {
          name: `signInPage (${locale})`,
          body: signInPage({ csrf, emailSignIn: true, passkeysAvailable: true }),
          email: "",
        },
        {
          name: `accountPage (${locale})`,
          body: accountPage({ email: "parent@example.com", providers: ["google"], hasEmailIdentity: false }),
          email: "parent@example.com",
        },
        {
          name: `managedPhonePage (${locale})`,
          body: managedPhonePage({ device, family, email: "parent@example.com" }),
          email: "parent@example.com",
        },
        {
          name: `custodyPage (${locale})`,
          body: custodyPage({
            family,
            csrf,
            listing: { keys: [], isOwner: true },
            standing: { active: 0, holders: 0, latched: false, ready: false, missingKeys: 2, missingHolders: 2, myKeys: [] },
            rpId: "portal.example.test",
            canManage: true,
          }),
          email: "parent@example.com",
        },
        {
          name: `coSignPage (${locale})`,
          body: coSignPage({
            family,
            csrf,
            action: "delete_family",
            title: "Co-sign the deletion",
            summary: cosignPrepareErrorSentence("not_requested", "delete_family"),
            challenge: "challenge-b64url",
            sha256: "e".repeat(64),
            offline: "{\"action\":\"delete_family\"}",
            keys: [],
            returnPath: "/f/fam1",
            intent: {},
          }),
          email: "parent@example.com",
        },
        {
          name: `integrityPage (${locale})`,
          body: integrityPage({
            family,
            role: "owner",
            bundle: {
              chain: { entries: 5, head: "a".repeat(64) },
              witness: null,
              custody: { latched: true },
              policies: [],
              devices: [],
              sensitive_reads: [],
            },
          }),
          email: "parent@example.com",
        },
        {
          name: `provisionPage unconfigured (${locale})`,
          body: provisionPage({ familyId: family.id, csrf, unconfigured: true }),
          email: "parent@example.com",
        },
        {
          name: `policyPage (${locale})`,
          body: policyPage({
            family,
            device,
            csrf,
            policy: { id: "pol1", current_revision: 1, status: "active" },
            revision: { revision: 1, body: { rules: { apps: [] } } },
            knownApps: [],
          }),
          email: "parent@example.com",
        },
      ];

      for (const page of pages) {
        const fullHtml = layout({
          title: page.name,
          body: page.body,
          email: page.email,
          familyId: page.email ? family.id : "",
          locale,
        });
        assertHtmlHygiene(page.name, fullHtml);
      }
    });
  }
});

test("public README docs omit live Supabase project IDs, org IDs, paused project IDs, and remote lag notes", () => {
  const rootReadme = readFileSync(`${REPO_ROOT}/README.md`, "utf8");
  const supabaseReadme = readFileSync(`${REPO_ROOT}/supabase/README.md`, "utf8");
  const combined = `${rootReadme}\n${supabaseReadme}`;

  for (const forbidden of [
    "raqtetzymzzqskhukgzp",
    "dmmvrnkzfqbdjsrjyudl",
    "qtdxygdyvixedwcseokj",
    "20261122032217",
    "20261128140000_harden_audit_chain.sql",
    "tested locally only",
    "local hardening continues in later migrations",
  ]) {
    assert.ok(!combined.includes(forbidden), `public README docs must not expose ${forbidden}`);
  }
});
