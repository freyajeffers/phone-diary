// Proof-surface closures (KB-W12-02G): cooling-off banner, witness heartbeat, standalone route,
// and the retired server-held unenroll code sentence.

import assert from "node:assert/strict";
import test from "node:test";

process.env.SUPABASE_ANON_KEY ||= "test-anon-key-for-the-proof-cases";
process.env.SUPABASE_URL ||= "http://127.0.0.1:54321";

const { deletionScheduleBanner, familyDeletionPanel } = await import("../src/views.js");
const { integrityPage } = await import("../src/views/pages-audit.js");
const { breakGlassErrorKey } = await import("../src/lib/breakglass.js");
const { formErrorSentence } = await import("../src/views/copy.js");
const { getStandaloneVerifier } = await import("../src/routes/static-assets.js");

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

test("the portal serves verify.html with its own strict CSP", () => {
  const headers = {};
  const c = {
    header(name, value) {
      headers[name.toLowerCase()] = value;
    },
    body(value) {
      return value;
    },
  };
  const html = getStandaloneVerifier(c);
  assert.match(html, /<title>Phone Diary — standalone verifier<\/title>/);
  assert.match(headers["content-type"], /text\/html/);
  assert.match(headers["content-security-policy"], /default-src 'none'/);
  assert.match(headers["content-security-policy"], /script-src 'sha256-/);
  assert.match(headers["cache-control"], /no-store/);
  assert.match(html, /const SAS_WORDS = \[/);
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
