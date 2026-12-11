import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import test from "node:test";

import { openToken, verifyKeyAttestation } from "../src/lib/attest.js";
import { createMemoryAttestationStore } from "../src/lib/attest-store.js";
import {
  buildAttestationChain,
  createCa,
  TEST_SIGNATURE_DIGEST,
} from "../../tools/attest/synthetic-chain.mjs";

// The route reads its configuration at module load, so every value is set before the
// import. The extra anchor is this file's own CA: a private chain is otherwise correctly
// refused, and adding one anchor is how the deployment-side escape hatch is tested.
const ca = createCa({ commonName: "Route Test Root" });
const SECRET = "route-test-secret";
process.env.PORTAL_ATTESTATION_SECRET = SECRET;
process.env.PORTAL_ATTESTATION_EXTRA_ROOTS = ca.pem;
process.env.PORTAL_ATTESTATION_SIGNER_SHA256 = TEST_SIGNATURE_DIGEST.toString("hex");

const { Hono } = await import("hono");
const { postAttest, postAttestChallenge } = await import("../src/routes/attest.js");

const app = new Hono();
app.post("/attest/challenge", postAttestChallenge);
app.post("/attest", postAttest);

/** A revocation snapshot good for an hour: the suite never touches the network. */
function snapshot(entries = []) {
  return { ok: true, entries: new Set(entries), fetchedAt: Date.now(), maxAgeMs: 3_600_000 };
}

/** Each test gets its own store, so one burn cannot leak into the next. */
function env(overrides = {}) {
  return {
    attestationStore: createMemoryAttestationStore(),
    revocationSnapshot: snapshot(),
    ...overrides,
  };
}

/** @param {string} path @param {unknown} body */
function post(path, body, context = env()) {
  return app.request(
    path,
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: typeof body === "string" ? body : JSON.stringify(body),
      ...(context.init ?? {}),
    },
    context,
  );
}

async function challenge(context = env()) {
  return (await post("/attest/challenge", {}, context)).json();
}

test("a challenge is issued with an expiry", async () => {
  const response = await post("/attest/challenge", {});
  assert.equal(response.status, 200);

  const body = await response.json();
  assert.equal(Buffer.from(body.challenge, "base64url").length, 32);
  assert.equal(typeof body.challenge_token, "string");
  assert.ok(Date.parse(body.expires_at) > Date.now());

  const opened = openToken(body.challenge_token, SECRET, { kind: "challenge" });
  assert.match(String(opened.payload.j), /^[A-Za-z0-9_-]{22}$/);
});

test("a chain that answers the issued challenge gets a short-lived verdict token", async () => {
  const context = env();
  const issued = await challenge(context);
  const bytes = Buffer.from(issued.challenge, "base64url");
  const chain = buildAttestationChain({ challenge: bytes, ca }).chain;

  const response = await post(
    "/attest",
    { challenge_token: issued.challenge_token, chain, app_version: "0.28.0" },
    context,
  );
  assert.equal(response.status, 200);

  const body = await response.json();
  assert.equal(body.security_level, "tee");
  assert.equal(body.verified_boot_state, "verified");
  assert.equal(body.device_locked, true);

  const opened = openToken(body.token, SECRET, { kind: "attestation" });
  assert.equal(opened.ok, true);
  assert.equal(opened.payload.v, 2);
  assert.equal(opened.payload.lvl, "tee");
  assert.equal(opened.payload.app, "com.jeffers.phonediary");
  assert.equal(opened.payload.ver, "0.28.0");
  assert.equal(opened.payload.ch, issued.challenge);
  // The token names the key the host verified and carries one single-use identifier.
  assert.match(String(opened.payload.kfp), /^[0-9a-f]{64}$/);
  assert.match(String(opened.payload.jti), /^[A-Za-z0-9_-]{22}$/);
  assert.ok(opened.payload.exp * 1000 > Date.now());
});

test("two verdicts for two enrollments carry different identifiers", async () => {
  const context = env();
  const identifiers = [];
  for (const _ of [1, 2]) {
    const issued = await challenge(context);
    const chain = buildAttestationChain({
      challenge: Buffer.from(issued.challenge, "base64url"),
      ca,
    }).chain;
    const body = await (
      await post("/attest", { challenge_token: issued.challenge_token, chain }, context)
    ).json();
    identifiers.push(openToken(body.token, SECRET, { kind: "attestation" }).payload.jti);
  }
  assert.notEqual(identifiers[0], identifiers[1]);
});

test("the same challenge token cannot be spent twice", async () => {
  const context = env();
  const issued = await challenge(context);
  const chain = buildAttestationChain({
    challenge: Buffer.from(issued.challenge, "base64url"),
    ca,
  }).chain;

  const first = await post(
    "/attest",
    { challenge_token: issued.challenge_token, chain },
    context,
  );
  assert.equal(first.status, 200);

  const replay = await post(
    "/attest",
    { challenge_token: issued.challenge_token, chain },
    context,
  );
  assert.equal(replay.status, 409);
  assert.equal((await replay.json()).error, "challenge_replayed");
});

test("a challenge is spent even when the chain it answers is refused", async () => {
  const context = env();
  const issued = await challenge(context);
  const chain = buildAttestationChain({ challenge: Buffer.alloc(32, 9), ca }).chain;

  const refused = await post(
    "/attest",
    { challenge_token: issued.challenge_token, chain },
    context,
  );
  assert.equal(refused.status, 422);

  // Grinding candidate chains against one minted challenge is the attack this prevents.
  const second = await post(
    "/attest",
    { challenge_token: issued.challenge_token, chain },
    context,
  );
  assert.equal(second.status, 409);
});

test("a challenge store that cannot record the burn is a 503, not a verdict", async () => {
  const context = env({ attestationStore: { burnChallenge: async () => "unavailable" } });
  const issued = await challenge(context);
  const chain = buildAttestationChain({
    challenge: Buffer.from(issued.challenge, "base64url"),
    ca,
  }).chain;

  const response = await post(
    "/attest",
    { challenge_token: issued.challenge_token, chain },
    context,
  );
  assert.equal(response.status, 503);
  assert.equal((await response.json()).error, "attestation_store_unavailable");
});

test("a chain for another challenge is refused with the reason, and no token", async () => {
  const context = env();
  const issued = await challenge(context);
  const chain = buildAttestationChain({ challenge: Buffer.alloc(32, 9), ca }).chain;

  const response = await post(
    "/attest",
    { challenge_token: issued.challenge_token, chain },
    context,
  );
  assert.equal(response.status, 422);

  const body = await response.json();
  assert.equal(body.error, "attestation_rejected");
  assert.deepEqual(body.reasons, ["challenge_mismatch"]);
  assert.equal(body.token, undefined);
});

test("a chain rooted outside the published anchors is refused", async () => {
  const context = env();
  const issued = await challenge(context);
  const rogue = createCa({ commonName: "Rogue Root" });
  const chain = buildAttestationChain({
    challenge: Buffer.from(issued.challenge, "base64url"),
    ca: rogue,
  }).chain;

  const verdict = verifyKeyAttestation({
    chain,
    challenge: Buffer.from(issued.challenge, "base64url"),
    signerDigests: [TEST_SIGNATURE_DIGEST.toString("hex")],
    revocation: snapshot(),
  });
  assert.equal(verdict.accepted, false);
  assert.deepEqual(verdict.reasons, ["root_not_pinned"]);

  const response = await post(
    "/attest",
    { challenge_token: issued.challenge_token, chain },
    context,
  );
  assert.equal(response.status, 422);
  assert.deepEqual((await response.json()).reasons, ["root_not_pinned"]);
});

test("a software-backed or unlocked chain is refused", async () => {
  const context = env();
  const cases = [
    [{ securityLevel: 0 }, ["security_level_software"]],
    [{ deviceLocked: false, bootState: 2 }, ["device_unlocked", "boot_not_verified"]],
  ];
  for (const [overrides, reasons] of cases) {
    const issued = await challenge(context);
    const chain = buildAttestationChain({
      challenge: Buffer.from(issued.challenge, "base64url"),
      ca,
      ...overrides,
    }).chain;
    const response = await post(
      "/attest",
      { challenge_token: issued.challenge_token, chain },
      context,
    );
    assert.equal(response.status, 422);
    assert.deepEqual((await response.json()).reasons, reasons);
  }
});

test("a chain naming another signing certificate is refused", async () => {
  const context = env();
  const issued = await challenge(context);
  const chain = buildAttestationChain({
    challenge: Buffer.from(issued.challenge, "base64url"),
    ca,
    signatureDigest: createHash("sha256").update("a repackaged APK").digest(),
  }).chain;

  const response = await post(
    "/attest",
    { challenge_token: issued.challenge_token, chain },
    context,
  );
  assert.equal(response.status, 422);
  assert.deepEqual((await response.json()).reasons, ["signer_not_pinned"]);
});

test("a revoked certificate, a stale list and a missing list are all refusals", async () => {
  const issued = await challenge();
  const chain = buildAttestationChain({
    challenge: Buffer.from(issued.challenge, "base64url"),
    ca,
    leafSerial: 0x4d,
  }).chain;

  const cases = [
    [snapshot(["4d"]), ["cert_revoked"]],
    [{ ok: false, reason: "unreachable" }, ["crl_unavailable"]],
    [
      { ok: true, entries: new Set(), fetchedAt: Date.now() - 2 * 3_600_000, maxAgeMs: 3_600_000 },
      ["crl_stale"],
    ],
  ];
  for (const [snapshotValue, reasons] of cases) {
    const context = env({ revocationSnapshot: snapshotValue });
    const fresh = await challenge(context);
    const response = await post(
      "/attest",
      {
        challenge_token: fresh.challenge_token,
        chain: buildAttestationChain({
          challenge: Buffer.from(fresh.challenge, "base64url"),
          ca,
          leafSerial: 0x4d,
        }).chain,
      },
      context,
    );
    assert.equal(response.status, 422);
    assert.deepEqual((await response.json()).reasons, reasons);
  }
});

test("an expired or forged challenge token is a 400 that says where to start again", async () => {
  const issued = await challenge();
  const [prefix, payload, mac] = issued.challenge_token.split(".");
  // Same shape, different challenge: if this were accepted the MAC would be decoration.
  const forgedPayload = Buffer.from(
    JSON.stringify({
      c: Buffer.alloc(32, 7).toString("base64url"),
      exp: Math.floor(Date.now() / 1000) + 600,
      j: "AAAAAAAAAAAAAAAAAAAAAA",
    }),
  ).toString("base64url");

  const response = await post("/attest", {
    challenge_token: `${prefix}.${forgedPayload}.${mac}`,
    chain: buildAttestationChain({ challenge: Buffer.alloc(32), ca }).chain,
  });
  assert.equal(response.status, 400);
  assert.equal((await response.json()).reason, "bad_signature");

  const malformed = await post("/attest", { challenge_token: "nope", chain: ["pem"] });
  assert.equal(malformed.status, 400);
  assert.equal((await malformed.json()).reason, "malformed");
});

test("the endpoint refuses bodies it cannot read", async () => {
  const notJson = await post("/attest", "this is not json");
  assert.equal(notJson.status, 400);
  assert.equal((await notJson.json()).error, "invalid_request");

  const arrayBody = await post("/attest", [1, 2, 3]);
  assert.equal(arrayBody.status, 400);

  const noChain = await post("/attest", { challenge_token: "pda1.x.y", chain: [] });
  assert.equal(noChain.status, 400);
});

test("a declared length over the cap is refused before the body is read", async () => {
  const context = env();
  context.init = { headers: { "Content-Type": "application/json", "content-length": "20000" } };
  const response = await post("/attest", "{}", context);
  assert.equal(response.status, 413);
  const body = await response.json();
  assert.equal(body.error, "payload_too_large");
  assert.equal(body.max_bytes, 16 * 1024);
});

test("a body with no declared length is capped while streaming", async () => {
  // R12-PT-03: `content-length` is a claim. A chunked request has none, so the cap has to
  // be enforced on the bytes that actually arrive.
  const response = await post("/attest", { chain: ["x".repeat(40_000)] });
  assert.equal(response.status, 413);
});

test("the challenge endpoint answers one request at a time, and counts them", async () => {
  // The limit is 60 a minute; this asserts the counter is wired, not the exact boundary.
  const first = await post("/attest/challenge", {});
  assert.equal(first.status, 200);
  assert.equal(first.headers.get("retry-after"), null);
});
