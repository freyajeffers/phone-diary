import assert from "node:assert/strict";
import { createHash, X509Certificate } from "node:crypto";
import { readFileSync } from "node:fs";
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
import {
  FACTORY_ATTESTATION_ROOT,
  GOOGLE_ATTESTATION_ROOTS,
  PINNED_ROOT_DIGESTS,
  RKP_ATTESTATION_ROOT,
} from "../src/lib/attest-roots.js";
import { createRateLimiter } from "../src/lib/rate-limit.js";
import {
  buildAttestationChain,
  createCa,
  keyDescription,
  TEST_SIGNATURE_DIGEST,
} from "../../tools/attest/synthetic-chain.mjs";

const CHALLENGE = Buffer.from("5f0a4d3e2b1c99887766554433221100ffeeddccbbaa99887766554433221100", "hex");
const PACKAGE = "com.jeffers.phonediary";
const SIGNER = TEST_SIGNATURE_DIGEST.toString("hex");

/** A chain rooted at a CA the test pins, so nothing here depends on a network or a phone. */
function fixture(overrides = {}) {
  const ca = overrides.ca ?? createCa({ commonName: "Test Attestation Root" });
  const built = buildAttestationChain({ challenge: CHALLENGE, ca, ...overrides });
  return { ...built, ca, trustedRoots: [{ pem: ca.pem }] };
}

/** A revocation snapshot the verifier will accept as current. */
function revocation(entries = [], { fetchedAt = Date.now(), maxAgeMs = 3_600_000 } = {}) {
  return { ok: true, entries: new Set(entries), fetchedAt, maxAgeMs };
}

function verify(
  chain,
  { challenge = CHALLENGE, trustedRoots, ...rest } = {},
  fixtureTrust = [],
) {
  return verifyKeyAttestation({
    chain,
    challenge,
    packageName: PACKAGE,
    trustedRoots: trustedRoots ?? fixtureTrust,
    signerDigests: [SIGNER],
    revocation: revocation(),
    ...rest,
  });
}

/** Reads a PEM chain the way the portal does. */
function readVectors(name) {
  const dir = new URL(`../../tools/attest/vectors/`, import.meta.url);
  const pem = readFileSync(new URL(`${name}.pem`, dir), "utf8");
  const expected = JSON.parse(readFileSync(new URL(`${name}.json`, dir), "utf8"));
  const chain = pem.match(/-----BEGIN CERTIFICATE-----[\s\S]*?-----END CERTIFICATE-----/g);
  assert.ok(chain, `${name}.pem contains no certificates`);
  const leaf = new X509Certificate(chain[0]);
  const extension = extractAttestationExtension(leaf.raw);
  assert.equal(extension.present, true);
  return { chain, expected, extension };
}

// ---------------------------------------------------------------------------
// The parser, against the schema and against real hardware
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
  assert.equal(parsed.value.attestationVersion, 300);
  assert.equal(parsed.value.attestationSecurityLevel, "strongbox");
  assert.equal(parsed.value.keymasterSecurityLevel, "strongbox");
  assert.deepEqual(parsed.value.challenge, CHALLENGE);

  // These live under high-number tags ([704] rootOfTrust, [709] attestationApplicationId,
  // [710] attestationIdBrand) — the encoding a naive reader gets wrong, and the fields the
  // whole verdict depends on.
  assert.equal(parsed.value.teeEnforced.rootOfTrust.verifiedBootState, "verified");
  assert.equal(parsed.value.teeEnforced.rootOfTrust.deviceLocked, true);
  assert.equal(parsed.value.teeEnforced.osVersion, 1_700_000_000);
  assert.equal(parsed.value.teeEnforced.osPatchLevel, 202_401);
  assert.equal(parsed.value.teeEnforced.ecCurve, 1);
  assert.equal(parsed.value.teeEnforced.noAuthRequired, true);
  assert.equal(parsed.value.teeEnforced.origin, 0);
  assert.equal(parsed.value.teeEnforced.attestationIdBrand, "TestBrand");
  assert.deepEqual(parsed.value.teeEnforced.purpose, [2]);
  assert.deepEqual(parsed.value.teeEnforced.digest, [4]);

  const applicationId = parsed.value.softwareEnforced.attestationApplicationId;
  assert.equal(applicationId.packageName, PACKAGE);
  assert.equal(applicationId.versionCode, 27);
  assert.deepEqual(applicationId.signatureDigests, [SIGNER]);
});

test("a real Pixel 8a chain (KeyMint 300, TEE) parses to the values AOSP's verifier reports", () => {
  const { expected, extension } = readVectors("akita-sdk34-tee-ec");
  const parsed = parseKeyDescription(extension.value);
  assert.equal(parsed.ok, true);

  const value = parsed.value;
  assert.equal(value.attestationVersion, Number(expected.attestationVersion));
  assert.equal(value.keymasterVersion, Number(expected.keyMintVersion));
  assert.equal(
    Buffer.from(value.challenge).toString("utf8"),
    Buffer.from(expected.attestationChallenge, "base64").toString("utf8"),
  );
  assert.equal(value.attestationSecurityLevel, "tee");
  assert.equal(value.keymasterSecurityLevel, "tee");

  const application = value.softwareEnforced.attestationApplicationId;
  assert.equal(application.packages[0].packageName, expected.softwareEnforced.attestationApplicationId.packages[0].name);
  assert.equal(application.versionCode, Number(expected.softwareEnforced.attestationApplicationId.packages[0].version));
  assert.deepEqual(
    application.signatureDigests,
    [Buffer.from(expected.softwareEnforced.attestationApplicationId.signatures[0], "base64").toString("hex")],
  );

  const hardware = value.teeEnforced;
  const root = hardware.rootOfTrust;
  assert.equal(root.deviceLocked, expected.hardwareEnforced.rootOfTrust.deviceLocked);
  assert.equal(root.verifiedBootState.toLowerCase(), expected.hardwareEnforced.rootOfTrust.verifiedBootState.toLowerCase());
  assert.equal(root.verifiedBootHash, expected.hardwareEnforced.rootOfTrust.verifiedBootHash);
  assert.deepEqual(hardware.purpose, expected.hardwareEnforced.purposes.map(Number));
  assert.equal(hardware.ecCurve, Number(expected.hardwareEnforced.ecCurve));
  assert.equal(hardware.osVersion, Number(expected.hardwareEnforced.osVersion));
  assert.equal(hardware.osPatchLevel, Number(expected.hardwareEnforced.osPatchLevel));
  assert.equal(hardware.vendorPatchLevel, Number(expected.hardwareEnforced.vendorPatchLevel));
  assert.equal(hardware.bootPatchLevel, Number(expected.hardwareEnforced.bootPatchLevel));
  assert.equal(hardware.noAuthRequired, expected.hardwareEnforced.noAuthRequired);
});

test("a real Pixel 9 Pro StrongBox chain parses with its RKP-shaped hardware fields", () => {
  const { expected, extension } = readVectors("caiman-sdk36-strongbox-ec");
  const parsed = parseKeyDescription(extension.value);
  assert.equal(parsed.ok, true);

  const hardware = parsed.value.teeEnforced;
  assert.equal(parsed.value.attestationSecurityLevel, "strongbox");
  assert.deepEqual(hardware.purpose, expected.hardwareEnforced.purposes.map(Number));
  assert.deepEqual(hardware.digest, expected.hardwareEnforced.digests.map(Number));
  assert.equal(hardware.rootOfTrust.deviceLocked, true);
  assert.equal(hardware.rootOfTrust.verifiedBootState, "verified");
  assert.equal(hardware.attestationIdBrand, expected.hardwareEnforced.attestationIdBrand);
  assert.equal(hardware.attestationIdDevice, expected.hardwareEnforced.attestationIdDevice);
  assert.equal(hardware.attestationIdManufacturer, expected.hardwareEnforced.attestationIdManufacturer);
  assert.equal(hardware.attestationIdModel, expected.hardwareEnforced.attestationIdModel);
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

test("the OID this module reads is the one the schema names", () => {
  assert.equal(ATTESTATION_OID, "1.3.6.1.4.1.11129.2.1.17");
});

// ---------------------------------------------------------------------------
// The verdict: accepted
// ---------------------------------------------------------------------------

test("a valid TEE chain for this package, signer and challenge is accepted", () => {
  const built = fixture();
  const verdict = verify(built.chain, { trustedRoots: built.trustedRoots });

  assert.deepEqual(verdict.reasons, []);
  assert.equal(verdict.accepted, true);
  assert.equal(verdict.security_level, "tee");
  assert.equal(verdict.verified_boot_state, "verified");
  assert.equal(verdict.device_locked, true);
  assert.equal(verdict.package_name, PACKAGE);
  assert.equal(verdict.app_version, 27);
  assert.equal(verdict.challenge_matches, true);
  assert.equal(verdict.chain.length, 3);
  assert.equal(verdict.chain.anchored, true);
  assert.equal(verdict.chain.signatures_valid, true);
  assert.equal(verdict.chain.issued_by_cas, true);
  assert.equal(verdict.chain.revoked, false);
  assert.match(verdict.key_fp, /^[0-9a-f]{64}$/);
});

test("a chain that omits the root is accepted when the intermediate reaches a pinned anchor", () => {
  const built = fixture();
  const verdict = verify(built.chain.slice(0, 2), { trustedRoots: built.trustedRoots });
  assert.equal(verdict.accepted, true);
  assert.equal(verdict.chain.length, 2);
});

test("a five-certificate chain — what a real phone sends — is within the limit", () => {
  // leaf, then three issuers, then the root: the shape a real chain has.
  const ca = createCa({ commonName: "Five Deep Root" });
  const built = buildAttestationChain({ challenge: CHALLENGE, ca, intermediateDepth: 3 });
  assert.equal(built.chain.length, 5);
  const verdict = verify(built.chain, { trustedRoots: [{ pem: ca.pem }] });
  assert.equal(verdict.chain.length, 5);
  assert.deepEqual(verdict.reasons, []);
  assert.equal(verdict.accepted, true);
});

// ---------------------------------------------------------------------------
// The verdict: refusals
// ---------------------------------------------------------------------------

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
  const verdict = verifyKeyAttestation({
    chain: built.chain,
    challenge: CHALLENGE,
    signerDigests: [SIGNER],
    revocation: revocation(),
  });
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

test("a verdict with no challenge at all is refused: it can be replayed forever", () => {
  const built = fixture();
  const verdict = verify(built.chain, { trustedRoots: built.trustedRoots, challenge: null });
  assert.equal(verdict.accepted, false);
  assert.deepEqual(verdict.reasons, ["challenge_missing"]);
});

test("an attestation for another package is refused", () => {
  const built = fixture({ packageName: "com.example.repackaged" });
  const verdict = verify(built.chain, { trustedRoots: built.trustedRoots });
  assert.equal(verdict.accepted, false);
  assert.deepEqual(verdict.reasons, ["package_mismatch"]);
  assert.equal(verdict.package_name, "com.example.repackaged");
});

test("an attestation with no application id is refused, not read as 'probably ours'", () => {
  const built = fixture({ withApplicationId: false });
  const verdict = verify(built.chain, { trustedRoots: built.trustedRoots });
  assert.equal(verdict.accepted, false);
  assert.ok(verdict.reasons.includes("package_mismatch"));
  assert.equal(verdict.package_name, null);
});

test("a chain signed for a certificate we did not pin is refused", () => {
  const built = fixture({ signatureDigest: createHash("sha256").update("some other signer").digest() });
  const verdict = verify(built.chain, { trustedRoots: built.trustedRoots });
  assert.equal(verdict.accepted, false);
  assert.deepEqual(verdict.reasons, ["signer_not_pinned"]);
});

test("a caller with no pinned signer cannot verify anything", () => {
  const built = fixture();
  const verdict = verifyKeyAttestation({
    chain: built.chain,
    challenge: CHALLENGE,
    trustedRoots: built.trustedRoots,
    revocation: revocation(),
  });
  assert.equal(verdict.accepted, false);
  assert.deepEqual(verdict.reasons, ["signer_pins_missing"]);
});

test("a chain with no attestation extension is refused: it proves nothing", () => {
  const built = fixture({ withExtension: false });
  const verdict = verify(built.chain, { trustedRoots: built.trustedRoots });
  assert.equal(verdict.accepted, false);
  assert.deepEqual(verdict.reasons, ["extension_missing"]);
});

test("a chain whose extension cannot be decoded is refused, not accepted with a shrug", () => {
  // The old behaviour was `accepted: true, security_level: 'unknown'`, which is how a
  // fabricated 8-byte extension passed for evidence (R12-CR-01).
  const built = fixture({ extensionValue: Buffer.from([0x30, 0x01, 0x00]) });
  const verdict = verify(built.chain, { trustedRoots: built.trustedRoots });
  assert.equal(verdict.accepted, false);
  assert.deepEqual(verdict.reasons, ["extension_unreadable"]);
  assert.equal(verdict.security_level, "unknown");
});

test("a chain whose extension an attacker extended past the buffer is refused", () => {
  const built = fixture({ extensionValue: Buffer.from([0x30, 0x82, 0x7f, 0xff, 0x00]) });
  const verdict = verify(built.chain, { trustedRoots: built.trustedRoots });
  assert.equal(verdict.accepted, false);
  assert.deepEqual(verdict.reasons, ["extension_unreadable"]);
});

test("an expired certificate is refused", () => {
  const built = fixture({ leafNotAfter: new Date(Date.now() - 86_400_000) });
  const verdict = verify(built.chain, { trustedRoots: built.trustedRoots });
  assert.equal(verdict.accepted, false);
  assert.ok(verdict.reasons.includes("expired"));
  assert.equal(verdict.chain.within_validity, false);
});

test("a software security level is refused, and only an explicit opt-in accepts it", () => {
  const built = fixture({ securityLevel: 0 });
  const refused = verify(built.chain, { trustedRoots: built.trustedRoots });
  assert.equal(refused.accepted, false);
  assert.ok(refused.reasons.includes("security_level_software"));

  const allowed = verify(built.chain, { trustedRoots: built.trustedRoots, allowSoftware: true });
  assert.equal(allowed.accepted, true);
  assert.equal(allowed.security_level, "software");
});

test("an unlocked or unverified bootloader is refused, not merely recorded", () => {
  const unlocked = fixture({ bootState: 2, deviceLocked: false });
  const verdict = verify(unlocked.chain, { trustedRoots: unlocked.trustedRoots });
  assert.equal(verdict.accepted, false);
  assert.deepEqual(verdict.reasons, ["device_unlocked", "boot_not_verified"]);
  assert.equal(verdict.verified_boot_state, "unverified");
  assert.equal(verdict.device_locked, false);

  const selfSigned = fixture({ bootState: 1 });
  const selfSignedVerdict = verify(selfSigned.chain, { trustedRoots: selfSigned.trustedRoots });
  assert.equal(selfSignedVerdict.accepted, false);
  assert.deepEqual(selfSignedVerdict.reasons, ["boot_not_verified"]);
});

test("a root of trust in the software list is refused and does not stand in for the TEE one", () => {
  const built = fixture({ rootOfTrustInSoftware: true });
  const verdict = verify(built.chain, { trustedRoots: built.trustedRoots });
  assert.equal(verdict.accepted, false);
  assert.deepEqual(verdict.reasons, ["root_of_trust_software", "root_of_trust_missing"]);
});

test("a chain that omits the root of trust is refused", () => {
  const built = fixture({ withRootOfTrust: false });
  const verdict = verify(built.chain, { trustedRoots: built.trustedRoots });
  assert.equal(verdict.accepted, false);
  assert.deepEqual(verdict.reasons, ["root_of_trust_missing"]);
});

test("an attestation version with no rootOfTrust (Android 7 / v1) is refused", () => {
  const built = fixture({ attestationVersion: 1, withRootOfTrust: false });
  const verdict = verify(built.chain, { trustedRoots: built.trustedRoots });
  assert.equal(verdict.accepted, false);
  assert.ok(verdict.reasons.includes("attestation_version_unsupported"));
});

// ---------------------------------------------------------------------------
// The verdict: X.509 CA rules and revocation (R12-CR-03)
// ---------------------------------------------------------------------------

test("an intermediate without BasicConstraints is not an issuer and is refused", () => {
  const built = fixture({ intermediateBasicConstraints: false });
  const verdict = verify(built.chain, { trustedRoots: built.trustedRoots });
  assert.equal(verdict.accepted, false);
  assert.deepEqual(verdict.reasons, ["chain_not_ca"]);
  assert.equal(verdict.chain.issued_by_cas, false);
});

test("an intermediate that may not sign certificates is refused", () => {
  const built = fixture({ intermediateKeyUsage: false });
  const verdict = verify(built.chain, { trustedRoots: built.trustedRoots });
  assert.equal(verdict.accepted, false);
  assert.deepEqual(verdict.reasons, ["chain_usage_not_cert_sign"]);
});

test("a revoked certificate is refused", () => {
  const built = fixture({ leafSerial: 0x4d });
  const verdict = verify(built.chain, {
    trustedRoots: built.trustedRoots,
    revocation: revocation(["4d"]),
  });
  assert.equal(verdict.accepted, false);
  assert.deepEqual(verdict.reasons, ["cert_revoked"]);
  assert.equal(verdict.chain.revoked, true);
});

test("a serial is matched the way the CRL spells it: hex, no leading zeros", () => {
  const built = fixture({ leafSerial: 0x004d });
  const verdict = verify(built.chain, {
    trustedRoots: built.trustedRoots,
    revocation: revocation(["4d"]),
  });
  assert.equal(verdict.accepted, false);
  assert.deepEqual(verdict.reasons, ["cert_revoked"]);
});

test("with no revocation list at all there is no 'not revoked', so the chain is refused", () => {
  const built = fixture();
  const verdict = verify(built.chain, { trustedRoots: built.trustedRoots, revocation: null });
  assert.equal(verdict.accepted, false);
  assert.deepEqual(verdict.reasons, ["crl_unavailable"]);
});

test("a stale revocation snapshot is refused", () => {
  const built = fixture();
  const verdict = verify(built.chain, {
    trustedRoots: built.trustedRoots,
    revocation: revocation([], { fetchedAt: Date.now() - 2 * 3_600_000 }),
  });
  assert.equal(verdict.accepted, false);
  assert.deepEqual(verdict.reasons, ["crl_stale"]);
});

test("empty, oversized and unparsable chains are refused with distinct reasons", () => {
  const built = fixture();
  const roots = built.trustedRoots;

  assert.deepEqual(
    verifyKeyAttestation({ chain: [], trustedRoots: roots }).reasons,
    ["chain_empty"],
  );
  assert.deepEqual(
    verifyKeyAttestation({ chain: new Array(9).fill(built.chain[0]), trustedRoots: roots })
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
// The real vectors, through the whole verdict
// ---------------------------------------------------------------------------

test("a real unlocked test device parses perfectly and is still refused", () => {
  const { chain } = readVectors("akita-sdk34-tee-ec");
  const verdict = verifyKeyAttestation({ chain, challenge: Buffer.from("challenge"), packageName: PACKAGE, signerDigests: [SIGNER], revocation: revocation() });

  assert.equal(verdict.accepted, false);
  assert.equal(verdict.security_level, "tee");
  assert.equal(verdict.device_locked, false);
  assert.deepEqual(verdict.reasons, ["device_unlocked", "boot_not_verified", "package_mismatch", "signer_not_pinned"]);
  // The chain itself is sound: five certificates to the pinned factory root, all CAs
  // allowed to issue, nothing revoked.
  assert.equal(verdict.chain.length, 5);
  assert.equal(verdict.chain.anchored, true);
  assert.equal(verdict.chain.factory_root, true);
  assert.equal(verdict.chain.signatures_valid, true);
  assert.equal(verdict.chain.issued_by_cas, true);
  assert.equal(verdict.chain.revoked, false);
});

test("a real StrongBox chain passes every chain check and fails only on identity", () => {
  const { chain } = readVectors("caiman-sdk36-strongbox-ec");
  const verdict = verifyKeyAttestation({ chain, challenge: Buffer.from("7ccac1ea-4845-482e-858d-f6fa9aa8c295"), packageName: PACKAGE, signerDigests: [SIGNER], revocation: revocation() });

  assert.equal(verdict.accepted, false);
  assert.deepEqual(verdict.reasons, ["package_mismatch", "signer_not_pinned"]);
  assert.equal(verdict.security_level, "strongbox");
  assert.equal(verdict.device_locked, true);
  assert.equal(verdict.verified_boot_state, "verified");
  assert.equal(verdict.challenge_matches, true);
  assert.equal(verdict.package_name, "com.google.android.attestation");
  assert.equal(verdict.chain.anchored, true);
  assert.equal(verdict.chain.issued_by_cas, true);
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
  assert.equal(FACTORY_ATTESTATION_ROOT, GOOGLE_ATTESTATION_ROOTS[0]);
  assert.equal(RKP_ATTESTATION_ROOT, GOOGLE_ATTESTATION_ROOTS[1]);
});

test("a real chain's root is the pinned factory anchor", () => {
  const { chain } = readVectors("akita-sdk34-tee-ec");
  const root = new X509Certificate(chain[chain.length - 1]);
  const digest = createHash("sha256")
    .update(root.publicKey.export({ type: "spki", format: "der" }))
    .digest("hex");
  assert.equal(digest, FACTORY_ATTESTATION_ROOT.spki_sha256);
});

// ---------------------------------------------------------------------------
// Tokens
// ---------------------------------------------------------------------------

const SECRET = "test-attestation-secret";

test("a sealed verdict round-trips and keeps its payload", () => {
  const token = sealToken("attestation", { v: 2, lvl: "tee", exp: 2_000_000_000 }, SECRET);
  const opened = openToken(token, SECRET, { kind: "attestation", now: 1_000_000_000_000 });
  assert.equal(opened.ok, true);
  assert.equal(opened.payload.lvl, "tee");
});

test("a token whose payload was edited fails its MAC", () => {
  const token = sealToken("attestation", { v: 2, lvl: "tee", exp: 2_000_000_000 }, SECRET);
  const [prefix, , mac] = token.split(".");
  const forgedBody = Buffer.from(JSON.stringify({ v: 2, lvl: "strongbox", exp: 2_000_000_000 }))
    .toString("base64url");

  const opened = openToken(`${prefix}.${forgedBody}.${mac}`, SECRET, { kind: "attestation" });
  assert.equal(opened.ok, false);
  assert.equal(opened.reason, "bad_signature");
});

test("a token cannot be verified with another secret, another kind, or after it expires", () => {
  const token = sealToken("attestation", { v: 2, lvl: "tee", exp: 1_000 }, SECRET);

  assert.equal(openToken(token, "a different secret", { kind: "attestation" }).reason, "bad_signature");
  assert.equal(openToken(token, SECRET, { kind: "challenge" }).reason, "wrong_kind");
  assert.equal(openToken(token, SECRET, { now: 2_000_000 }).reason, "expired");
  assert.equal(openToken("one.two", SECRET).reason, "malformed");
  assert.equal(openToken("pda1.@@@.@@@", SECRET).reason, "malformed");
});

test("a challenge is 32 random bytes, carries a single-use id, and expires", () => {
  const issued = issueChallenge(SECRET, { ttlSeconds: 600, now: 1_000_000 });
  assert.equal(Buffer.from(issued.challenge, "base64url").length, 32);

  const opened = openToken(issued.challenge_token, SECRET, {
    kind: "challenge",
    now: 1_000_000,
  });
  assert.equal(opened.ok, true);
  assert.equal(opened.payload.c, issued.challenge);
  assert.equal(opened.payload.exp, 1_600);
  assert.match(String(opened.payload.j), /^[A-Za-z0-9_-]{22}$/);

  const later = openToken(issued.challenge_token, SECRET, { now: 1_600_001 });
  assert.equal(later.ok, false);
  assert.equal(later.reason, "expired");
});

test("two challenges are never equal, and neither are their identifiers", () => {
  const first = issueChallenge(SECRET);
  const second = issueChallenge(SECRET);
  assert.notEqual(first.challenge, second.challenge);
  const firstId = openToken(first.challenge_token, SECRET, { kind: "challenge" }).payload.j;
  const secondId = openToken(second.challenge_token, SECRET, { kind: "challenge" }).payload.j;
  assert.notEqual(firstId, secondId);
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
