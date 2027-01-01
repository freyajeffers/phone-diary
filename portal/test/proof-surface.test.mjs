// Proof-surface closures (KB-W12-02G): cooling-off banner, witness heartbeat, standalone route,
// and the retired server-held unenroll code sentence.

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import { Hono } from "hono";

process.env.SUPABASE_ANON_KEY ||= "test-anon-key-for-the-proof-cases";
process.env.SUPABASE_URL ||= "http://127.0.0.1:54321";

const { deletionScheduleBanner, familyDeletionPanel } = await import("../src/views.js");
const { integrityPage } = await import("../src/views/pages-audit.js");
const { breakGlassErrorKey } = await import("../src/lib/breakglass.js");
const { securityHeaders } = await import("../src/lib/http-security.js");
const { formErrorSentence } = await import("../src/views/copy.js");
const { securityHeadersMiddleware } = await import("../src/routes/middleware.js");
const {
  getOfflineVerifier,
  getStandaloneVerifier,
  getVerifyCss,
  getVerifyJs,
} = await import("../src/routes/static-assets.js");
const { indexSource } = await import("./source-bundle.mjs");

const STANDALONE_FILE = readFileSync(
  new URL("../../tools/verify-standalone/verify.html", import.meta.url),
  "utf8",
);

const family = { id: "fam1", name: "Winslow household", deletion_state: "pending_deletion" };
const csrf = "csrf-token";
const DIGEST = "a".repeat(64);

const bundle = {
  v: 1,
  kind: "phone-diary-verification-bundle",
  family: { id: "fam1", name: "Winslow household" },
  role: "viewer",
  audit: { chain: { seq: 1, head_hash: "b".repeat(64) }, entries: [], sensitive_reads: [] },
  devices: [],
  device_chains: [],
  sync_proofs: [],
  policies: [],
  parent_keys: [],
  custody: { enforced: false },
  witness: {
    checkpoints: [
      {
        seq: 1,
        checkpoint_sha256: "c".repeat(64),
        previous_sha256: "0".repeat(64),
        catalog_canonical: "a=b",
        stamp: "2026-12-14T06:00:00.000000Z",
        created_text: "2026-12-14 06:00:00+00",
      },
    ],
  },
};

test("the cooling-off banner needs a pending deletion and a witness digest", () => {
  assert.equal(deletionScheduleBanner({ status: null }), "");
  assert.equal(deletionScheduleBanner({ status: { state: "active" } }), "");
  const html = deletionScheduleBanner({
    status: { state: "pending_deletion", execute_after: "2026-12-17T18:00:00Z", witness_digest: DIGEST },
  });
  assert.match(html, /id="deletion-cooling"/);
  assert.match(html, /scheduled for deletion/i);
  assert.match(html, /<time datetime="2026-12-17T18:00:00.000Z">/);
  assert.match(html, /aaaaaaaaaaaaaaaa/);
  assert.ok(!html.includes(DIGEST), "only the short digest is printed, not the whole thing");
  assert.ok(!/receipt_code|deletion-receipt/.test(html), "no receipt address in the role-blind banner");
});

test("the owner's panel also shows the witness receipt", () => {
  const html = familyDeletionPanel({
    family: { id: "fam1", name: "Winslow household" },
    csrf,
    isOwner: true,
    isParent: true,
    deletionState: "pending_deletion",
    status: {
      state: "pending_deletion",
      execute_after: "2026-12-17T18:00:00Z",
      approvals: 1,
      required_approvals: 2,
      receipt_code: "f".repeat(64),
      witness_digest: DIGEST,
    },
  });
  assert.match(html, /Witness receipt aaaaaaaaaaaaaaaa/);
});

test("the integrity page is role-blind for the cooling-off notice and shows the witness age", () => {
  const owner = integrityPage({ family, role: "owner", bundle });
  const viewer = integrityPage({ family, role: "viewer", bundle });
  assert.equal(owner.includes('id="deletion-cooling"'), false, "active status has no banner");
  assert.equal(viewer.includes('id="deletion-cooling"'), false);
  const status = { state: "pending_deletion", execute_after: "2026-12-17T18:00:00Z", witness_digest: DIGEST };
  const ownerPending = integrityPage({ family, role: "owner", bundle, deletion: status });
  const viewerPending = integrityPage({ family, role: "viewer", bundle, deletion: status });
  assert.match(ownerPending, /id="deletion-cooling"/);
  assert.match(viewerPending, /id="deletion-cooling"/);
  assert.ok(!viewerPending.includes("ffffffff"), "the viewer never sees the receipt code");
});

test("a stale witness heartbeat is labelled delayed rather than shown as fresh", () => {
  const html = integrityPage({ family, role: "viewer", bundle });
  // The fixture stamp is well in the past (Dec 14 2026), so any later run reads it as stale.
  assert.match(html, /delayed, not yet a failure/);
  // A checkpoint stamped now is not stale.
  const fresh = JSON.parse(JSON.stringify(bundle));
  fresh.witness.checkpoints[0].stamp = new Date().toISOString();
  fresh.witness.checkpoints[0].created_text = fresh.witness.checkpoints[0].stamp;
  const freshHtml = integrityPage({ family, role: "viewer", bundle: fresh });
  assert.ok(!freshHtml.includes("delayed, not yet a failure"));
  assert.match(freshHtml, /just now/);
});

test("the page links a Rekor entry only when one is present, and says so when it is not", () => {
  const without = integrityPage({ family, role: "viewer", bundle });
  assert.ok(!without.includes("search.sigstore.dev"), "no fabricated Rekor link");
  assert.match(without, /No Sigstore Rekor entry is attached/);
  const withEntry = JSON.parse(JSON.stringify(bundle));
  withEntry.rekor_anchors = [{ checkpoint_seq: 1, log_index: "148291044" }];
  const html = integrityPage({ family, role: "viewer", bundle: withEntry });
  assert.match(html, /href="https:\/\/search\.sigstore\.dev\/\?logIndex=148291044"/);
  assert.match(html, /rel="noopener noreferrer"/);
});

test("the portal serves hosted /verify.html with externalized assets under the default CSP and byte-identical /verify-offline.html", async () => {
  const app = new Hono();
  app.use("*", securityHeadersMiddleware);
  app.get("/verify.html", getStandaloneVerifier);
  app.get("/verify-offline.html", getOfflineVerifier);
  app.get("/assets/verify.css", getVerifyCss);
  app.get("/assets/verify.js", getVerifyJs);

  const expectedCsp = securityHeaders({
    secureCookies: false,
    supabaseUrl: process.env.SUPABASE_URL,
  })["Content-Security-Policy"];

  const pageRes = await app.request("http://127.0.0.1/verify.html");
  assert.equal(pageRes.status, 200);
  assert.match(pageRes.headers.get("content-type") ?? "", /text\/html/);
  assert.equal(pageRes.headers.get("content-security-policy"), expectedCsp);
  assert.equal(pageRes.headers.get("cache-control"), "no-store");
  const html = await pageRes.text();
  assert.match(html, /<title>Phone Diary — standalone verifier<\/title>/);
  assert.match(html, /<link rel="stylesheet" href="\/assets\/verify\.css">/);
  assert.match(html, /<script src="\/assets\/verify\.js"><\/script>/);
  assert.match(html, /href="\/verify-offline\.html"/);
  assert.doesNotMatch(html, /<style\b/i, "no inline <style> block");
  assert.doesNotMatch(html, /<script(?![^>]*\bsrc="\/assets\/verify\.js")/i, "no inline <script> block");
  assert.doesNotMatch(html, /<meta[^>]+http-equiv="Content-Security-Policy"/i, "no conflicting meta CSP");
  assert.doesNotMatch(html, /\sstyle\s*=/i, "no inline style attribute");
  assert.doesNotMatch(html, /\son[a-z]+\s*=/i, "no inline event handler");

  const extractBlock = (source, openTag, closeTag) => {
    const start = source.indexOf(openTag);
    if (start === -1) return undefined;
    const contentStart = start + openTag.length;
    const end = source.indexOf(closeTag, contentStart);
    return end === -1 ? undefined : source.slice(contentStart, end);
  };

  const cssRes = await app.request("http://127.0.0.1/assets/verify.css");
  assert.equal(cssRes.status, 200);
  assert.match(cssRes.headers.get("content-type") ?? "", /text\/css/);
  assert.equal(cssRes.headers.get("cache-control"), "no-cache");
  const css = await cssRes.text();
  const standaloneCss = extractBlock(STANDALONE_FILE, "<style>", "</style>");
  assert.equal(css, standaloneCss, "/assets/verify.css stays byte-identical to tools/verify-standalone/verify.html");

  const jsRes = await app.request("http://127.0.0.1/assets/verify.js");
  assert.equal(jsRes.status, 200);
  assert.match(jsRes.headers.get("content-type") ?? "", /text\/javascript/);
  assert.equal(jsRes.headers.get("cache-control"), "no-store");
  const js = await jsRes.text();
  const standaloneJs = extractBlock(STANDALONE_FILE, "<script>", "</script>");
  assert.equal(js, standaloneJs, "/assets/verify.js stays byte-identical to tools/verify-standalone/verify.html");
  assert.match(js, /const SAS_WORDS = \[/);
  for (const forbidden of ["fetch(", "XMLHttpRequest", "WebSocket", "sendBeacon"]) {
    assert.equal(js.includes(forbidden), false, `/assets/verify.js must not use ${forbidden}`);
  }

  const offlineRes = await app.request("http://127.0.0.1/verify-offline.html");
  assert.equal(offlineRes.status, 200);
  assert.match(offlineRes.headers.get("content-type") ?? "", /text\/html/);
  assert.equal(offlineRes.headers.get("content-disposition"), 'attachment; filename="verify.html"');
  assert.equal(offlineRes.headers.get("cache-control"), "no-store");
  assert.equal(await offlineRes.text(), STANDALONE_FILE, "/verify-offline.html is byte-identical to tools/verify-standalone/verify.html");

  const index = indexSource();
  for (const route of [
    'app.get("/verify.html", getStandaloneVerifier)',
    'app.get("/verify-offline.html", getOfflineVerifier)',
    'app.get("/assets/verify.css", getVerifyCss)',
    'app.get("/assets/verify.js", getVerifyJs)',
  ]) {
    assert.ok(index.includes(route), `index.js registers ${route}`);
  }
});

test("the retired unenroll scope maps to its own sentence", () => {
  assert.equal(breakGlassErrorKey({ message: "SCOPE_RETIRED" }), "breakglass-scope-retired");
  assert.equal(
    breakGlassErrorKey({ message: "server-held unenroll codes are disabled under split custody" }),
    "breakglass-failed",
    "only the SQLSTATE message is matched, not arbitrary detail prose",
  );
  assert.match(formErrorSentence("breakglass-scope-retired"), /split custody/);
});
