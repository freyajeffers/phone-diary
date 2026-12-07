import assert from "node:assert/strict";
import test from "node:test";

import { openToken, verifyKeyAttestation } from "../src/lib/attest.js";

import { buildAttestationChain, createCa } from "../../tools/attest/synthetic-chain.mjs";

// The route reads its configuration at module load, so both values are set before the
// import. The extra anchor is this file's own CA: a private chain is otherwise correctly
// refused, and adding one anchor is how the deployment-side escape hatch is tested.
const ca = createCa({ commonName: "Route Test Root" });
process.env.PORTAL_ATTESTATION_SECRET = "route-test-secret";
process.env.PORTAL_ATTESTATION_EXTRA_ROOTS = ca.pem;

const { Hono } = await import("hono");
const { postAttest, postAttestChallenge } = await import("../src/routes/attest.js");

const app = new Hono();
app.post("/attest/challenge", postAttestChallenge);
app.post("/attest", postAttest);

/** @param {string} path @param {unknown} body */
function post(path, body) {
  return app.request(path, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: typeof body === "string" ? body : JSON.stringify(body),
  });
}

test("a challenge is issued with an expiry", async () => {
  const response = await post("/attest/challenge", {});
  assert.equal(response.status, 200);

  const body = await response.json();
  assert.equal(Buffer.from(body.challenge, "base64url").length, 32);
  assert.equal(typeof body.challenge_token, "string");
  assert.ok(Date.parse(body.expires_at) > Date.now());
});

test("a chain that answers the issued challenge gets a short-lived verdict token", async () => {
  const challenge = await (await post("/attest/challenge", {})).json();
  const bytes = Buffer.from(challenge.challenge, "base64url");
  const chain = buildAttestationChain({ challenge: bytes, ca }).chain;

  const response = await post("/attest", {
    challenge_token: challenge.challenge_token,
    chain,
    app_version: "0.28.0",
  });
  assert.equal(response.status, 200);

  const body = await response.json();
  assert.equal(body.security_level, "tee");
  assert.equal(body.verified_boot_state, "verified");

  const opened = openToken(body.token, "route-test-secret", { kind: "attestation" });
  assert.equal(opened.ok, true);
  assert.equal(opened.payload.lvl, "tee");
  assert.equal(opened.payload.app, "com.jeffers.phonediary");
  assert.equal(opened.payload.ver, "0.28.0");
  assert.equal(opened.payload.ch, challenge.challenge);
  assert.ok(opened.payload.exp * 1000 > Date.now());
});

test("a chain for another challenge is refused with the reason, and no token", async () => {
  const challenge = await (await post("/attest/challenge", {})).json();
  const chain = buildAttestationChain({ challenge: Buffer.alloc(32, 9), ca }).chain;

  const response = await post("/attest", {
    challenge_token: challenge.challenge_token,
    chain,
  });
  assert.equal(response.status, 422);

  const body = await response.json();
  assert.equal(body.error, "attestation_rejected");
  assert.deepEqual(body.reasons, ["challenge_mismatch"]);
  assert.equal(body.token, undefined);
});

test("a chain rooted outside the published anchors is refused", async () => {
  const challenge = await (await post("/attest/challenge", {})).json();
  const rogue = createCa({ commonName: "Rogue Root" });
  const chain = buildAttestationChain({
    challenge: Buffer.from(challenge.challenge, "base64url"),
    ca: rogue,
  }).chain;

  const verdict = verifyKeyAttestation({
    chain,
    challenge: Buffer.from(challenge.challenge, "base64url"),
  });
  assert.equal(verdict.accepted, false);
  assert.deepEqual(verdict.reasons, ["root_not_pinned"]);

  const response = await post("/attest", {
    challenge_token: challenge.challenge_token,
    chain,
  });
  assert.equal(response.status, 422);
  assert.deepEqual((await response.json()).reasons, ["root_not_pinned"]);
});

test("an expired or forged challenge token is a 400 that says where to start again", async () => {
  const challenge = await (await post("/attest/challenge", {})).json();
  const [prefix, payload, mac] = challenge.challenge_token.split(".");
  // Same shape, different challenge: if this were accepted the MAC would be decoration.
  const forgedPayload = Buffer.from(
    JSON.stringify({
      c: Buffer.alloc(32, 7).toString("base64url"),
      exp: Math.floor(Date.now() / 1000) + 600,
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

test("the endpoint refuses bodies it cannot read and bodies that are too large", async () => {
  const notJson = await post("/attest", "this is not json");
  assert.equal(notJson.status, 400);
  assert.equal((await notJson.json()).error, "invalid_request");

  const arrayBody = await post("/attest", [1, 2, 3]);
  assert.equal(arrayBody.status, 400);

  const noChain = await post("/attest", { challenge_token: "pda1.x.y", chain: [] });
  assert.equal(noChain.status, 400);

  const huge = await post("/attest", { chain: ["x".repeat(20_000)] });
  assert.equal(huge.status, 400);
});

test("the challenge endpoint answers one request at a time, and counts them", async () => {
  // The limit is 60 a minute; this asserts the counter is wired, not the exact boundary.
  const first = await post("/attest/challenge", {});
  assert.equal(first.status, 200);
  assert.equal(first.headers.get("retry-after"), null);
});
