import assert from "node:assert/strict";
import { X509Certificate } from "node:crypto";
import test from "node:test";

import {
  ATTESTATION_OID,
  extractAttestationExtension,
  issueChallenge,
  openToken,
  parseKeyDescription,
  sealToken,
  verifyKeyAttestation,
} from "../src/lib/attest.js";
import { GOOGLE_ATTESTATION_ROOTS, PINNED_ROOT_DIGESTS } from "../src/lib/attest-roots.js";
import { createRateLimiter } from "../src/lib/rate-limit.js";
import {
  buildAttestationChain,
  createCa,
  keyDescription,
} from "../../tools/attest/synthetic-chain.mjs";

const CHALLENGE = Buffer.from("5f0a4d3e2b1c99887766554433221100ffeeddccbbaa99887766554433221100", "hex");
const PACKAGE = "com.jeffers.phonediary";

/** A chain rooted at a CA the test pins, so nothing here depends on a network or a phone. */
function fixture(overrides = {}) {
  const ca = overrides.ca ?? createCa({ commonName: "Test Attestation Root" });
  const built = buildAttestationChain({ challenge: CHALLENGE, ca, ...overrides });
  return { ...built, ca, trustedRoots: [{ pem: ca.pem }] };
}

function verify(chain, { challenge = CHALLENGE, trustedRoots, ...rest } = {}, fixtureTrust = []) {
  return verifyKeyAttestation({
    chain,
    challenge,
    packageName: PACKAGE,
    trustedRoots: trustedRoots ?? fixtureTrust,
    ...rest,
  });
}

// ---------------------------------------------------------------------------
// The parser
// ---------------------------------------------------------------------------

test("the KeyDescription fields keymaster writes are read back exactly", () => {
  const der = keyDescription({
    challenge: CHALLENGE,
    securityLevel: 2,
    bootState: 0,
    deviceLocked: true,
    packageName: PACKAGE,
    versionCode: 27,
    osVersion: 1_700_000_000,
  });

  const parsed = parseKeyDescription(der);
  assert.equal(parsed.ok, true);
  assert.equal(parsed.value.attestationSecurityLevel, "strongbox");
  assert.equal(parsed.value.keymasterSecurityLevel, "strongbox");
  assert.deepEqual(parsed.value.challenge, CHALLENGE);

  // These live under high-number tags ([502], [600]) — the encoding a naive reader gets
  // wrong, and the fields the whole verdict depends on.
  assert.equal(parsed.value.teeEnforced.rootOfTrust.verifiedBootState, "verified");
  assert.equal(parsed.value.teeEnforced.rootOfTrust.deviceLocked, true);
  assert.equal(parsed.value.teeEnforced.osVersion, 1_700_000_000);
  assert.deepEqual(parsed.value.teeEnforced.purpose, [2]);
  assert.deepEqual(parsed.value.teeEnforced.digest, [4]);

  const applicationId = parsed.value.softwareEnforced.attestationApplicationId;
  assert.equal(applicationId.packageName, PACKAGE);
  assert.equal(applicationId.versionCode, 27);
  assert.equal(applicationId.signatureDigests.length, 1);
});

test("a malformed KeyDescription is reported, never thrown", () => {
  const parsed = parseKeyDescription(Buffer.from([0x30, 0x03, 0x02, 0x01, 0x01]));
  assert.equal(parsed.ok, false);
  assert.match(parsed.reason, /truncated|expected/i);
});

test("the attestation extension is found by walking the certificate, not by searching bytes", () => {
  const built = buildAttestationChain({ challenge: CHALLENGE });
  const extension = extractAttestationExtension(Buffer.from(built.leaf.der));
  assert.equal(extension.present, true);
  assert.deepEqual(extension.value, built.extensionValue);
});

test("a certificate without the extension says so", () => {
  const built = buildAttestationChain({ withExtension: false });
  assert.deepEqual(extractAttestationExtension(Buffer.from(built.leaf.der)), { present: false });
});

// ---------------------------------------------------------------------------
// The verdict
// ---------------------------------------------------------------------------

test("a valid chain for this package and challenge is accepted", () => {
  const built = fixture();
  const verdict = verify(built.chain, { trustedRoots: built.trustedRoots });

  assert.equal(verdict.accepted, true);
  assert.deepEqual(verdict.reasons, []);
  assert.equal(verdict.security_level, "tee");
  assert.equal(verdict.verified_boot_state, "verified");
  assert.equal(verdict.device_locked, true);
  assert.equal(verdict.package_name, PACKAGE);
  assert.equal(verdict.app_version, 27);
  assert.equal(verdict.challenge_matches, true);
  assert.equal(verdict.chain.length, 3);
  assert.equal(verdict.chain.anchored, true);
  assert.equal(verdict.chain.signatures_valid, true);
});

test("a chain that omits the root is accepted when the intermediate reaches a pinned anchor", () => {
  const built = fixture();
  const verdict = verify(built.chain.slice(0, 2), { trustedRoots: built.trustedRoots });
  assert.equal(verdict.accepted, true);
  assert.equal(verdict.chain.length, 2);
});

test("a chain rooted anywhere else is refused", () => {
  const pinned = fixture();
  const rogue = createCa({ commonName: "Rogue Attestation Root" });
  const forged = buildAttestationChain({ challenge: CHALLENGE, ca: rogue });

  const verdict = verify(forged.chain, { trustedRoots: pinned.trustedRoots });
  assert.equal(verdict.accepted, false);
  assert.deepEqual(verdict.reasons, ["root_not_pinned"]);
  assert.equal(verdict.chain.anchored, false);
});

test("the default anchors are Google's, so a private test chain is not trusted by default", () => {
  const built = fixture();
  const verdict = verifyKeyAttestation({ chain: built.chain, challenge: CHALLENGE });
  assert.equal(verdict.accepted, false);
  assert.ok(verdict.reasons.includes("root_not_pinned"));
});

test("a challenge the key was not created with is refused", () => {
  const built = fixture();
  const verdict = verify(built.chain, {
    trustedRoots: built.trustedRoots,
    challenge: Buffer.alloc(32, 0x42),
  });
  assert.equal(verdict.accepted, false);
  assert.deepEqual(verdict.reasons, ["challenge_mismatch"]);
  assert.equal(verdict.challenge_matches, false);
});

test("an attestation for another package is refused", () => {
  const built = fixture({ packageName: "com.example.repackaged" });
  const verdict = verify(built.chain, { trustedRoots: built.trustedRoots });
  assert.equal(verdict.accepted, false);
  assert.deepEqual(verdict.reasons, ["package_mismatch"]);
  assert.equal(verdict.package_name, "com.example.repackaged");
});

test("a chain with no attestation extension is refused: it proves nothing", () => {
  const built = fixture({ withExtension: false });
  const verdict = verify(built.chain, { trustedRoots: built.trustedRoots });
  assert.equal(verdict.accepted, false);
  assert.deepEqual(verdict.reasons, ["extension_missing"]);
});

test("a chain whose extension cannot be decoded is accepted and flagged, per §19.3", () => {
  const built = fixture({ extensionValue: Buffer.from([0x30, 0x01, 0x00]) });
  const verdict = verify(built.chain, { trustedRoots: built.trustedRoots });
  assert.equal(verdict.accepted, true, "a decoder gap must not deny service");
  assert.equal(verdict.security_level, "unknown");
  assert.equal(verdict.verified_boot_state, "unknown");
  assert.equal(verdict.challenge_matches, false);
});

test("an expired certificate is refused", () => {
  const built = fixture({ leafNotAfter: new Date(Date.now() - 86_400_000) });
  const verdict = verify(built.chain, { trustedRoots: built.trustedRoots });
  assert.equal(verdict.accepted, false);
  assert.ok(verdict.reasons.includes("expired"));
  assert.equal(verdict.chain.within_validity, false);
});

test("a software security level is a signal, and can be made a refusal", () => {
  const built = fixture({ securityLevel: 0 });
  const allowed = verify(built.chain, { trustedRoots: built.trustedRoots });
  assert.equal(allowed.accepted, true);
  assert.equal(allowed.security_level, "software");

  const refused = verify(built.chain, {
    trustedRoots: built.trustedRoots,
    allowSoftware: false,
  });
  assert.equal(refused.accepted, false);
  assert.deepEqual(refused.reasons, ["security_level_software"]);
});

test("an unlocked bootloader is recorded, not refused", () => {
  // verifiedBootState 2 = unverified; the phone may be rooted, which the parent should
  // see — but the chain is genuine, so the answer is metadata rather than denial.
  const built = fixture({ bootState: 2, deviceLocked: false });
  const verdict = verify(built.chain, { trustedRoots: built.trustedRoots });
  assert.equal(verdict.accepted, true);
  assert.equal(verdict.verified_boot_state, "unverified");
  assert.equal(verdict.device_locked, false);
});

test("empty, oversized and unparsable chains are refused with distinct reasons", () => {
  const built = fixture();
  const roots = built.trustedRoots;

  assert.deepEqual(
    verifyKeyAttestation({ chain: [], trustedRoots: roots }).reasons,
    ["chain_empty"],
  );
  assert.deepEqual(
    verifyKeyAttestation({ chain: new Array(5).fill(built.chain[0]), trustedRoots: roots })
      .reasons,
    ["chain_too_long"],
  );
  assert.deepEqual(
    verifyKeyAttestation({ chain: ["not a certificate"], trustedRoots: roots }).reasons,
    ["chain_unparsable"],
  );
});

test("a leaf signed by the wrong key is refused even when the names line up", () => {
  // Same subject/issuer names as the fixture, different signing key: the name check
  // passes, the signature check must not.
  const built = fixture();
  const swapped = buildAttestationChain({ challenge: CHALLENGE, ca: built.ca });
  const chain = [swapped.chain[0], ...built.chain.slice(1)];

  const verdict = verify(chain, { trustedRoots: built.trustedRoots });
  assert.equal(verdict.accepted, false);
  assert.ok(verdict.reasons.includes("signature_invalid"));
});

// ---------------------------------------------------------------------------
// The published anchors
// ---------------------------------------------------------------------------

test("both published Google anchors parse and are pinned by SPKI digest", () => {
  assert.equal(GOOGLE_ATTESTATION_ROOTS.length, 2);
  for (const root of GOOGLE_ATTESTATION_ROOTS) {
    const certificate = new X509Certificate(root.pem);
    assert.ok(certificate.publicKey);
    assert.equal(PINNED_ROOT_DIGESTS.has(root.spki_sha256), true);
    assert.equal(root.spki_sha256.length, 64);
  }
  assert.match(GOOGLE_ATTESTATION_ROOTS[0].subject, /f92009e853b6b045/);
  assert.match(GOOGLE_ATTESTATION_ROOTS[1].subject, /Key Attestation CA1/);
});

test("the OID this module reads is the one the schema names", () => {
  assert.equal(ATTESTATION_OID, "1.3.6.1.4.1.11129.2.1.17");
});

// ---------------------------------------------------------------------------
// Tokens
// ---------------------------------------------------------------------------

const SECRET = "test-attestation-secret";

test("a sealed verdict round-trips and keeps its payload", () => {
  const token = sealToken("attestation", { v: 1, lvl: "tee", exp: 2_000_000_000 }, SECRET);
  const opened = openToken(token, SECRET, { kind: "attestation", now: 1_000_000_000_000 });
  assert.equal(opened.ok, true);
  assert.equal(opened.payload.lvl, "tee");
});

test("a token whose payload was edited fails its MAC", () => {
  const token = sealToken("attestation", { v: 1, lvl: "tee", exp: 2_000_000_000 }, SECRET);
  const [prefix, , mac] = token.split(".");
  const forgedBody = Buffer.from(JSON.stringify({ v: 1, lvl: "strongbox", exp: 2_000_000_000 }))
    .toString("base64url");

  const opened = openToken(`${prefix}.${forgedBody}.${mac}`, SECRET, { kind: "attestation" });
  assert.equal(opened.ok, false);
  assert.equal(opened.reason, "bad_signature");
});

test("a token cannot be verified with another secret, another kind, or after it expires", () => {
  const token = sealToken("attestation", { v: 1, lvl: "tee", exp: 1_000 }, SECRET);

  assert.equal(openToken(token, "a different secret", { kind: "attestation" }).reason, "bad_signature");
  assert.equal(openToken(token, SECRET, { kind: "challenge" }).reason, "wrong_kind");
  assert.equal(openToken(token, SECRET, { now: 2_000_000 }).reason, "expired");
  assert.equal(openToken("one.two", SECRET).reason, "malformed");
  assert.equal(openToken("pda1.@@@.@@@", SECRET).reason, "malformed");
});

test("a challenge is 32 random bytes and its token expires", () => {
  const issued = issueChallenge(SECRET, { ttlSeconds: 600, now: 1_000_000 });
  assert.equal(Buffer.from(issued.challenge, "base64url").length, 32);

  const opened = openToken(issued.challenge_token, SECRET, {
    kind: "challenge",
    now: 1_000_000,
  });
  assert.equal(opened.ok, true);
  assert.equal(opened.payload.c, issued.challenge);
  assert.equal(opened.payload.exp, 1_600);

  const later = openToken(issued.challenge_token, SECRET, { now: 1_600_001 });
  assert.equal(later.ok, false);
  assert.equal(later.reason, "expired");
});

test("two challenges are never equal", () => {
  const first = issueChallenge(SECRET);
  const second = issueChallenge(SECRET);
  assert.notEqual(first.challenge, second.challenge);
});

// ---------------------------------------------------------------------------
// Rate limiting
// ---------------------------------------------------------------------------

test("the limiter allows its budget, then reports how long to wait", () => {
  let clock = 0;
  const limiter = createRateLimiter({ limit: 3, windowMs: 60_000, now: () => clock });

  assert.equal(limiter.check("1.2.3.4").allowed, true);
  assert.equal(limiter.check("1.2.3.4").allowed, true);
  assert.equal(limiter.check("1.2.3.4").allowed, true);

  const refused = limiter.check("1.2.3.4");
  assert.equal(refused.allowed, false);
  assert.equal(refused.retryAfterSeconds, 60);

  // A different caller has their own budget.
  assert.equal(limiter.check("5.6.7.8").allowed, true);

  clock = 60_001;
  assert.equal(limiter.check("1.2.3.4").allowed, true);
});
