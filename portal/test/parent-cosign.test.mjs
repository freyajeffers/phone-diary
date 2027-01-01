// Split custody: the parent key registry and the second signature.
//
// `R6-04`. Three actions in this product are too large for one adult acting alone — publishing
// a policy, taking Device Owner off a phone, and deleting a household — so a household in
// split custody requires two parents' keys for each of them. This file holds the portal half:
// the rules the pages and routes share, the markup that carries a co-sign step, and the one
// agreement that makes the whole thing work — that the card `tools/signing/cosign-offline.mjs`
// prints is a key the Edge Function accepts.
//
// It is deliberately offline. The verify half of the ceremony lives in
// `supabase/functions/sign-policy/cosign_test.mjs` against `crypto.subtle`, and the SQL half in
// `supabase/tests/68_parent_cosigning.sql`; what is proved here is the part a browser and a
// printer produce.

import assert from "node:assert/strict";
import test from "node:test";
import { execFileSync } from "node:child_process";
import { mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

process.env.SUPABASE_ANON_KEY ||= "test-anon-key-for-the-custody-cases";
process.env.SUPABASE_URL ||= "http://127.0.0.1:54321";

const {
  REQUIRED_PARENT_HOLDERS,
  canManageKeys,
  coSignRequired,
  cosignReturnPath,
  custodyStanding,
  keyDescription,
  keyProblemSentence,
  readCarriedBody,
  readCosignature,
} = await import("../src/lib/custody.js");
const { publishRequest } = await import("../src/lib/policy-envelope.js");
const { coSignPage, custodyPage, layout } = await import("../src/views.js");
const { verifyParentCosignature } = await import("../../supabase/functions/sign-policy/cosign.mjs");

const family = { id: "fam1", name: "Winslow household" };
const csrf = "csrf-token";
const KEY_A = "a".repeat(64);
const KEY_B = "b".repeat(64);

/** @param {string} body */
const frame = (body) => layout({ title: "Phone Diary", body, email: "parent@example.com", familyId: family.id });

/**
 * A form value reader over a plain object, the shape both `readCosignature` and the pages use.
 *
 * @param {Record<string, string>} values
 */
const formReader = (values) => (name) => values[name] ?? "";

// ---------------------------------------------------------------------------
// When a second signature is required
// ---------------------------------------------------------------------------

test("a household is in split custody when the server says so, not when a field is missing", () => {
  // `rpc_list_parent_keys_v1` answers `split_custody_latched`, which is the derived
  // predicate (latch column OR two parents with active keys). Reading a `latched` field that
  // the RPC does not send would make every gate false — the failure this card exists to stop.
  assert.equal(coSignRequired({ split_custody_latched: true }), true);
  assert.equal(coSignRequired({ split_custody_latched: false }), false);
  // An unread listing must not silently mean "no second signature required".
  assert.equal(coSignRequired({ split_custody_latched: false, latched: true }), false);
  // The account-level custody shape (`accountCustody`) is still understood.
  assert.equal(coSignRequired({ latched: true }), true);
  assert.equal(coSignRequired(null), false);
  assert.equal(coSignRequired(undefined), false);
});

test("two keys held by one person are one person", () => {
  const listing = {
    split_custody_latched: false,
    keys: [
      { status: "active", user_id: "u1" },
      { status: "active", user_id: "u1" },
      { status: "retired", user_id: "u2" },
    ],
  };
  const standing = custodyStanding(listing);
  assert.equal(standing.active, 2);
  assert.equal(standing.holders, 1);
  assert.equal(standing.ready, false, "2-of-2 is about people, not key material");
  assert.equal(standing.missingHolders, REQUIRED_PARENT_HOLDERS - 1);
});

test("a latched household with one remaining key still shows what it is missing", () => {
  const standing = custodyStanding({
    split_custody_latched: true,
    keys: [{ status: "active", user_id: "u1", mine: true }],
  });
  assert.equal(standing.latched, true);
  assert.equal(standing.ready, false);
  assert.equal(standing.missingKeys, 1);
  assert.equal(standing.missingHolders, 1);
  assert.equal(standing.myKeys.length, 1);
});

test("an unreadable listing is reported as unreadable, not as a household with no keys", () => {
  const standing = custodyStanding(null);
  assert.equal(standing.active, 0);
  assert.equal(standing.ready, false);
  assert.deepEqual(standing.myKeys, []);
});

// ---------------------------------------------------------------------------
// What counts as a posted signature
// ---------------------------------------------------------------------------

test("an offline signature needs only its key, scheme and value", () => {
  const read = readCosignature(formReader({
    cosign_key_id: KEY_A,
    cosign_scheme: "ed25519",
    cosign_signature: "c2lnbmF0dXJl",
  }));
  assert.deepEqual(read, { parent_key_id: KEY_A, scheme: "ed25519", signature_b64: "c2lnbmF0dXJl" });
});

test("a hardware assertion without its two ceremony fields is not a signature", () => {
  const partial = readCosignature(formReader({
    cosign_key_id: KEY_A,
    cosign_scheme: "webauthn_es256",
    cosign_signature: "c2lnbmF0dXJl",
  }));
  assert.equal(partial, null, "the authenticator data and client data are the message");

  const complete = readCosignature(formReader({
    cosign_key_id: KEY_A,
    cosign_scheme: "webauthn_es256",
    cosign_signature: "c2lnbmF0dXJl",
    cosign_authenticator_data: "YXV0aA",
    cosign_client_data: "Y2xpZW50",
  }));
  assert.equal(complete?.scheme, "webauthn_es256");
  assert.equal(complete?.authenticator_data_b64url, "YXV0aA");
});

test("an empty form is no signature rather than an empty one", () => {
  assert.equal(readCosignature(formReader({})), null);
  assert.equal(readCosignature(formReader({ cosign_key_id: KEY_A, cosign_scheme: "", cosign_signature: "" })), null);
});

test("a co-sign step cannot be turned into an open redirect", () => {
  assert.equal(cosignReturnPath("/f/fam1/devices/dev1", "/f/fam1"), "/f/fam1/devices/dev1");
  assert.equal(cosignReturnPath("//evil.example/", "/f/fam1"), "/f/fam1");
  assert.equal(cosignReturnPath("https://evil.example/", "/f/fam1"), "/f/fam1");
  assert.equal(cosignReturnPath("/f/fam1\\@evil.example", "/f/fam1"), "/f/fam1");
  assert.equal(cosignReturnPath("", "/f/fam1"), "/f/fam1");
  assert.equal(cosignReturnPath(null, "/f/fam1"), "/f/fam1");
});

test("a carried policy body is a document or nothing", () => {
  assert.deepEqual(readCarriedBody('{"rules":{}}'), { ok: true, value: { rules: {} } });
  assert.equal(readCarriedBody("").ok, false);
  assert.equal(readCarriedBody("[]").ok, false, "an array is not a policy");
  assert.equal(readCarriedBody("null").ok, false);
  assert.equal(readCarriedBody("{").ok, false);
  assert.equal(readCarriedBody("x".repeat(200_001)).ok, false);
});

test("only an owner or a parent may change a household's keys", () => {
  // The registry is readable by every member; the forms and the RPCs are not.
  assert.equal(canManageKeys({ role: "owner" }), true);
  assert.equal(canManageKeys({ role: "parent" }), true);
  assert.equal(canManageKeys({ role: "viewer" }), false);
  assert.equal(canManageKeys({}), false);
  assert.equal(canManageKeys(null), false);
  assert.match(keyProblemSentence("not_allowed"), /owner or a parent/);
});

test("a key without a label still has a name a parent can recognise", () => {
  assert.equal(keyDescription({ scheme: "webauthn_es256", label: "YubiKey", holder: "Ada" }), "YubiKey");
  assert.equal(keyDescription({ scheme: "webauthn_es256", holder: "Ada" }), "Hardware key · Ada");
  assert.equal(keyDescription({ scheme: "ed25519" }), "Offline key card");
  assert.match(keyProblemSentence("step_up_required"), /passkey/);
  assert.match(keyProblemSentence("credential_user_verification"), /fingerprint/);
});

// ---------------------------------------------------------------------------
// The pages
// ---------------------------------------------------------------------------

test("the custody page offers both keys, and the card form works without JavaScript", () => {
  const html = frame(custodyPage({
    family,
    csrf,
    rpId: "portal.example.test",
    listing: {
      split_custody_latched: true,
      isOwner: true,
      keys: [{ parent_key_id: KEY_A, scheme: "webauthn_es256", status: "active", user_id: "u1", mine: true, created_at: "2026-12-06T18:00:00Z" }],
    },
    standing: custodyStanding({ split_custody_latched: true, keys: [{ status: "active", user_id: "u1", mine: true }] }),
  }));

  // The offline path is a real form: a textarea for the PEM, a csrf token, and no script
  // needed to submit it.
  assert.match(html, /<form method="post" action="\/f\/fam1\/custody\/keys"/);
  assert.match(html, /<textarea id="key-pem" name="public_key_pem"[^>]*required/);
  assert.match(html, /name="csrf" value="csrf-token"/);
  assert.match(html, /<noscript>/);
  // The hardware path is enhancement only: its regions ship hidden or empty.
  assert.match(html, /id="pd-custody-status" data-enhance-only role="status"><\/p>/);
  assert.match(html, /id="pd-custody-error" data-enhance-only hidden/);
  // External script, never inline: the CSP is `script-src 'self'`.
  assert.match(html, /<script src="\/assets\/portal-cosign\.js"><\/script>/);
  assert.doesNotMatch(html, /onclick=|onload=|style="/);
  // The retire control is wrapped in a native confirmation disclosure with key-specific labels.
  assert.match(html, /<details class="confirm">[\s\S]*?<summary aria-label="Retire this key: Hardware key">Retire this key<\/summary>/);
  assert.match(html, /<details class="confirm">[\s\S]*?<p class="meta">[^<]*permanent[^<]*<\/p>[\s\S]*?<form method="post" action="\/f\/fam1\/custody\/keys\/[^"]+\/retire"/);
  assert.match(html, new RegExp(`action="/f/fam1/custody/keys/${KEY_A}/retire"`));
  assert.match(html, /<button type="submit" class="secondary" aria-label="Confirm retiring key: Hardware key">Confirm retiring key<\/button>/);
});

test("custody key retirement disclosures give every key a distinct, escaped accessible name", () => {
  const html = frame(custodyPage({
    family,
    csrf,
    rpId: "portal.example.test",
    listing: {
      split_custody_latched: true,
      isOwner: true,
      keys: [
        { parent_key_id: KEY_A, scheme: "webauthn_es256", label: "Ada's \"Primary\" <Key>", status: "active", user_id: "u1", mine: true, created_at: "2026-12-06T18:00:00Z" },
        { parent_key_id: KEY_B, scheme: "ed25519", label: null, status: "active", user_id: "u2", mine: false, created_at: "2026-12-01T10:00:00Z" },
        { parent_key_id: "c".repeat(64), scheme: "ed25519", label: null, status: "active", user_id: "u2", mine: false, created_at: "2026-12-07T10:00:00Z" },
        { parent_key_id: "d".repeat(64), scheme: "ed25519", label: null, status: "active", user_id: "u2", mine: false, created_at: "2026-12-07T14:00:00Z" },
      ],
    },
    standing: custodyStanding({
      split_custody_latched: true,
      keys: [
        { status: "active", user_id: "u1", mine: true },
        { status: "active", user_id: "u2", mine: false },
      ],
    }),
  }));

  // Special characters in custom labels are escaped in both summary and button aria-labels.
  assert.match(html, /<summary aria-label="Retire this key: Ada&#39;s &quot;Primary&quot; &lt;Key&gt;">Retire this key<\/summary>/);
  assert.match(html, /<button type="submit" class="secondary" aria-label="Confirm retiring key: Ada&#39;s &quot;Primary&quot; &lt;Key&gt;">Confirm retiring key<\/button>/);
  // Duplicate fallback descriptions get date (and short id if created on the same day).
  assert.match(html, /<summary aria-label="Retire this key: Offline key card \(2026-12-01\)">Retire this key<\/summary>/);
  assert.match(html, /<summary aria-label="Retire this key: Offline key card \(2026-12-07\) · cccccccc">Retire this key<\/summary>/);
  assert.match(html, /<summary aria-label="Retire this key: Offline key card \(2026-12-07\) · dddddddd">Retire this key<\/summary>/);
  // Every retire form keeps its CSRF token and avoids inline handlers or styles.
  const retireForms = html.match(/<form method="post" action="\/f\/fam1\/custody\/keys\/[^"]+\/retire"[\s\S]*?<\/form>/g) ?? [];
  assert.equal(retireForms.length, 4);
  for (const form of retireForms) {
    assert.match(form, /name="csrf" value="csrf-token"/);
  }
  assert.doesNotMatch(html, /onclick=|onload=|style="/);
});

test("the co-sign page shows the exact bytes and posts them back to the page that owns them", () => {
  const canonical = '{"action":"publish_policy","device_id":"dev1"}';
  const html = frame(coSignPage({
    family,
    csrf,
    action: "publish_policy",
    title: "Co-sign this policy",
    summary: "Publishing it needs the other parent's key as well as yours.",
    challenge: "A".repeat(43),
    sha256: "d".repeat(64),
    offline: canonical,
    keys: [{ parent_key_id: KEY_B, scheme: "ed25519", label: "Kitchen card" }],
    returnPath: "/f/fam1/devices/dev1/policy",
    postPath: "/f/fam1/devices/dev1/policy",
    intent: { pd_body: canonical },
  }));

  // The destination is the caller's, not a hard-coded custody route: a policy signature has
  // to finish on the policy page or the publish never happens.
  assert.match(html, /<form method="post" action="\/f\/fam1\/devices\/dev1\/policy"/);
  assert.match(html, /name="pd_body"/);
  assert.match(html, /d{64}/, "the sha256 is on the page so a parent can compare it");
  assert.ok(html.includes('id="pd-cosign-canonical"'));
  // The signature field is required, and the two ceremony fields ride along invisibly.
  assert.match(html, /<textarea id="cosign_signature" name="cosign_signature"[^>]*required/);
  assert.match(html, /name="cosign_authenticator_data" id="cosign_authenticator_data"/);
  assert.match(html, /name="cosign_scheme" id="cosign_scheme" value="ed25519"/);
  assert.match(html, /<script src="\/assets\/portal-cosign\.js"><\/script>/);
  assert.doesNotMatch(html, /onclick=|onload=|style="/);
});

test("a co-sign step with nothing prepared says so instead of offering a signature", () => {
  const html = frame(coSignPage({
    family,
    csrf,
    action: "delete_family",
    title: "Cannot co-sign yet",
    summary: "",
    challenge: "",
    sha256: "",
    offline: "",
    keys: [],
    returnPath: `/f/${family.id}`,
    intent: {},
    error: "There is nothing to co-sign yet.",
  }));
  assert.match(html, /There is nothing to co-sign yet\./);
  // The bytes region is still drawn — with nothing in it — because the page's shape does not
  // change when the preparation fails, and a QR of the empty string would be a scannable
  // code that stands for nothing.
  assert.match(html, /<pre id="pd-cosign-canonical"><\/pre>/);
  assert.ok(!html.includes("cosign-qr"));
});

// ---------------------------------------------------------------------------
// Which entry point a publish uses
// ---------------------------------------------------------------------------

test("a co-signed publish goes to the entry point that stores the signature", () => {
  const body = { rules: { apps: [] } };
  const v1 = { key_id: "k1", signature: "s".repeat(64) };
  const v2 = {
    key_id: "k1",
    signature: "s".repeat(64),
    envelope_version: 2,
    expected_revision: 3,
    signed_payload: Buffer.from("PD_POLICY_V2").toString("base64"),
    sha256: "d".repeat(64),
  };
  const cosignature = { parent_key_id: KEY_A, scheme: "ed25519", signature_b64: "sig" };

  // Wave S0-2B: a v1 signature has no publish path left — the phone refuses v1, so
  // writing one would be a successful-looking freeze.
  assert.throws(
    () => publishRequest({ deviceId: "dev1", expectedRevision: 3, body, signed: v1 }),
    /retired v1 envelope/,
  );
  assert.throws(
    () => publishRequest({ deviceId: "dev1", expectedRevision: 3, body, signed: v1, cosignature }),
    /retired v1 envelope/,
  );

  const plainV2 = publishRequest({ deviceId: "dev1", expectedRevision: 3, body, signed: v2 });
  assert.equal(plainV2.rpc, "rpc_publish_policy_v2");
  assert.equal("p_parent_cosignature" in plainV2.args, false, "a single-custody publish is unchanged");

  const coSignedV2 = publishRequest({ deviceId: "dev1", expectedRevision: 3, body, signed: v2, cosignature });
  assert.equal(coSignedV2.rpc, "rpc_publish_policy_v3");
  assert.equal(coSignedV2.args.p_envelope_version, 2);
  assert.deepEqual(coSignedV2.args.p_parent_cosignature, cosignature);
});

// ---------------------------------------------------------------------------
// The card and the server agree
// ---------------------------------------------------------------------------

test("a signature made by the offline key card verifies against the key the portal registered", async () => {
  const directory = mkdtempSync(join(tmpdir(), "pd-cosign-"));
  const tool = new URL("../../tools/signing/cosign-offline.mjs", import.meta.url).pathname;

  execFileSync(process.execPath, [tool, "keygen", "--name", "kitchen-drawer", "--dir", directory], { stdio: "pipe" });

  // The card's private half is nobody else's to read. keygen() chmods the file to
  // 0o400 explicitly, so the owner-read/no-owner-write and no-group/other bits are
  // umask-independent; AUD-02 changed this from exact equality on the full mode word
  // (statSync().mode & 0o777 includes the file-type bits, which also vary by platform)
  // to a mask that still fails if the key ever becomes group/world-readable.
  const { statSync } = await import("node:fs");
  const keyMode = statSync(join(directory, "kitchen-drawer.key")).mode & 0o777;
  assert.equal(keyMode & 0o400, 0o400, `private key owner-readable, got 0o${keyMode.toString(8)}`);
  assert.equal(keyMode & 0o377, 0, `private key no owner-write and no group/other access, got 0o${keyMode.toString(8)}`);

  const canonical = '{"action":"delete_family","family_id":"fam1","nonce":"n1"}';
  const canonicalPath = join(directory, "action.txt");
  writeFileSync(canonicalPath, canonical);

  const signature = execFileSync(
    process.execPath,
    [tool, "sign", "--key", join(directory, "kitchen-drawer.key"), "--file", canonicalPath],
    { stdio: ["ignore", "pipe", "ignore"] },
  ).toString().trim();
  assert.match(signature, /^[A-Za-z0-9_-]{86}$/, "64 bytes of Ed25519, base64url without padding");

  const publicPem = readFileSync(join(directory, "kitchen-drawer.pub"), "utf8");
  const verified = await verifyParentCosignature({
    cosignature: { parent_key_id: KEY_A, scheme: "ed25519", signature_b64: signature },
    key: { parent_key_id: KEY_A, scheme: "ed25519", public_key_pem: publicPem },
    canonical,
  });
  assert.equal(verified.ok, true);

  // The same signature over one changed byte is not a signature over this action.
  const tampered = await verifyParentCosignature({
    cosignature: { parent_key_id: KEY_A, scheme: "ed25519", signature_b64: signature },
    key: { parent_key_id: KEY_A, scheme: "ed25519", public_key_pem: publicPem },
    canonical: canonical.replace("fam1", "fam2"),
  });
  assert.deepEqual(tampered, { ok: false, error: "cosignature_invalid" });

  // And a keygen refuses to overwrite a card, because an overwritten card is a key lost.
  assert.throws(() =>
    execFileSync(process.execPath, [tool, "keygen", "--name", "kitchen-drawer", "--dir", directory], { stdio: "pipe" }),
  );
});
