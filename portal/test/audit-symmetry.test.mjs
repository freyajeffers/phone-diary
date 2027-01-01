// @ts-check
// Audit symmetry (W12-02F): the child can see and check everything the parent can.
//
// The threat here is not a leak — it is the opposite. A "proof" page that only the owner
// can open, or a sensitive-read ledger that shows a child a different list than it shows a
// parent, turns split custody into a promise. These tests pin the symmetry: the same
// sections, from the same bundle, for every role, and one download route that any member
// can use.

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

import { verificationBundle } from "../src/lib/queries.js";
import { integrityPage } from "../src/views/pages-audit.js";

const here = dirname(fileURLToPath(import.meta.url));
const root = join(here, "..");
const source = (/** @type {string} */ path) => readFileSync(join(root, path), "utf8");

const family = { id: "fam1", name: "Winslow household" };

const bundle = {
  v: 1,
  kind: "phone-diary-verification-bundle",
  family: { id: "fam1", name: "Winslow household", deletion_state: "active" },
  role: "viewer",
  audit: {
    chain: { seq: 412, head_hash: `${"a1".repeat(20)}` },
    total_entries: 412,
    truncated: false,
    entries: [],
    sensitive_reads: [
      {
        id: "r1",
        action: "READ_SENSITIVE_DATA",
        actor_id: "u1",
        target_id: "dev1",
        detail: { category: "diary", rows: 3 },
        created_at: "2026-12-14T18:04:22Z",
      },
    ],
  },
  devices: [
    {
      id: "dev1",
      nickname: "Freya's phone",
      key_fingerprint: "sha256:0123456789abcdef",
      public_key_pem: "-----BEGIN PUBLIC KEY-----",
      attestation_level: "strongbox",
      enrollment_state: "active",
      created_at: "2026-12-01T09:00:00Z",
    },
  ],
  device_chains: [],
  sync_proofs: [],
  policies: [
    { device_id: "dev1", revision: 11, signing_key_id: "local-dev-1", parent_cosignature: null },
    { device_id: "dev1", revision: 12, signing_key_id: "local-dev-1", parent_cosignature: { scheme: "ed25519" } },
  ],
  parent_keys: [],
  custody: { enforced: true },
  witness: { checkpoints: [{ seq: 7, checkpoint_sha256: "b2".repeat(20), created_text: "2026-12-14T17:00:00Z" }] },
};

/** The parts of the page that are facts rather than the greeting. */
function factsOf(/** @type {string} */ html) {
  const dl = html.slice(html.indexOf("<dl class=\"facts\">"), html.indexOf("</dl>"));
  const cards = [...html.matchAll(/<h3>([\s\S]*?)<\/h3>[\s\S]*?<p>([\s\S]*?)<\/p>/g)].map((m) => `${m[1]}|${m[2]}`);
  return { dl, cards: cards.sort() };
}

test("every role sees the same facts, the same reads and the same download link", () => {
  const owner = integrityPage({ family, role: "owner", bundle });
  const viewer = integrityPage({ family, role: "viewer", bundle });
  assert.deepEqual(factsOf(owner), factsOf(viewer), "the facts and cards are role-blind");

  for (const html of [owner, viewer]) {
    assert.match(html, /href="\/f\/fam1\/audit\/verify-bundle"/, "the bundle is downloadable from the page");
    assert.match(html, /sha256:0123456789abcdef/, "the phone's key fingerprint is shown");
    assert.match(html, /1 entry in the family's chain|412 entries in the family's chain|412 entries/);
    assert.match(html, /diary/, "the sensitive-read ledger is rendered");
    assert.match(html, /href="\/verify\.html"/, "the browser verifier is linked");
    assert.match(html, /href="\/verify-offline\.html"/, "the offline verifier download is linked");
    assert.match(html, /<details>[\s\S]*node tools\/verify-family-chain\.mjs bundle\.json[\s\S]*<\/details>/, "the CLI command lives in a secondary disclosure");
    assert.ok(
      html.indexOf('href="/verify.html"') < html.indexOf("node tools/verify-family-chain.mjs bundle.json"),
      "browser verification steps appear before the optional CLI command",
    );
  }
});

test("the page does not talk down to a child or hide anything from one", () => {
  const viewer = integrityPage({ family, role: "viewer", bundle });
  assert.match(viewer, /Everything on this page is what a parent sees as well/);
  assert.doesNotMatch(viewer, /not available to you|ask a parent to|only a parent can (see|view)/i);
});

test("a household with no witnesses and no reads says so instead of looking verified", () => {
  const bare = {
    ...bundle,
    audit: { ...bundle.audit, sensitive_reads: [], chain: { seq: 0, head_hash: "0".repeat(64) } },
    witness: { checkpoints: [] },
    custody: { enforced: false },
    policies: [],
  };
  const html = integrityPage({ family, role: "owner", bundle: bare });
  assert.match(html, /no checkpoint has been taken yet/, "an unwitnessed chain is named as one");
  assert.match(html, /Nothing in this household's diary, location or screen text has been read/);
  assert.match(html, /not enforced/, "a single-parent household says so");
});

test("the page is static markup: no inline script, no inline handler, no inline style", () => {
  const html = integrityPage({ family, role: "viewer", bundle });
  assert.doesNotMatch(html, /<script/i);
  assert.doesNotMatch(html, /\son[a-z]+=/i);
  assert.doesNotMatch(html, /style=/i);
});

test("the bundle route is registered for GET, after the family guard", () => {
  const index = source("src/index.js");
  const guard = index.indexOf('app.use("/f/*", familyGuard)');
  const page = index.indexOf('app.get("/f/:familyId/audit", getIntegrityPage)');
  const download = index.indexOf('app.get("/f/:familyId/audit/verify-bundle", getVerificationBundle)');
  assert.ok(guard > 0, "the family guard is registered");
  assert.ok(page > guard, "the page is registered after the family guard");
  assert.ok(download > guard, "the bundle is registered after the family guard");
  assert.doesNotMatch(index, /app\.(post|put|patch|delete)\("\/f\/:familyId\/audit/, "the audit routes are reads only");
});

test("the route asks for no role: any member may export the bundle", () => {
  const route = source("src/routes/audit.js");
  assert.doesNotMatch(
    route,
    /require_family_role|has_family_role|family_role_of|\.role\s*===|role\s*!==|if\s*\([^)]*\brole\b/,
    "the handler does not branch on a role",
  );
  assert.match(route, /verificationBundle\(\s*c\.get\("client"\)/, "it calls the RPC through the signed-in client");
  const query = source("src/lib/queries.js");
  assert.match(query, /rpc\("rpc_verification_bundle_v1"/, "the RPC is the only reader");
  assert.match(query, /if \(error\) throw new Error/, "an RPC refusal is thrown, never rendered as an empty bundle");
});

test("an RPC error becomes an error, not an empty chain", async () => {
  const failing = { rpc: async () => ({ data: null, error: { message: "PT404 NOT_FOUND" } }) };
  await assert.rejects(() => verificationBundle(failing, "fam1"), /PT404/);

  const empty = { rpc: async () => ({ data: null, error: null }) };
  await assert.rejects(() => verificationBundle(empty, "fam1"), /empty/);

  const ok = { rpc: async (/** @type {string} */ name) => ({ data: { v: 1, kind: name }, error: null }) };
  assert.equal((await verificationBundle(ok, "fam1")).v, 1);
});

test("the bundle download is an attachment the verifier can read", async () => {
  const { getVerificationBundle } = await import("../src/routes/audit.js");
  /** @type {any} */
  let captured = null;
  const c = {
    get: (/** @type {string} */ key) =>
      key === "family" ? { id: "fam1", name: "Winslow household" } : { rpc: async () => ({ data: bundle, error: null }) },
    body: (/** @type {string} */ data, /** @type {number} */ status, /** @type {any} */ headers) => {
      captured = { data, status, headers };
      return captured;
    },
  };
  await getVerificationBundle(c);
  assert.equal(captured.status, 200);
  assert.match(captured.headers["content-type"], /application\/json/);
  assert.match(captured.headers["content-disposition"], /attachment; filename="phone-diary-verify-fam1\.json"/);
  assert.equal(captured.headers["cache-control"], "no-store");
  const parsed = JSON.parse(captured.data);
  assert.equal(parsed.kind, "phone-diary-verification-bundle");
  assert.equal(parsed.audit.chain.seq, bundle.audit.chain.seq);
});
