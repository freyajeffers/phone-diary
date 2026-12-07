import assert from "node:assert/strict";
import test from "node:test";

// A deployment with no attestation secret must say so. This file does not set
// PORTAL_ATTESTATION_SECRET, and the route reads its configuration at module load, so the
// unconfigured branch is the one under test — it is a separate file from
// attest-route.test.mjs for exactly that reason.
//
// The failure this pins: the helper used to write `c.json(...)` and return `true`, the
// handler returned that boolean, and @hono/node-server answered an empty 200. A phone read
// "no challenge in the body" from a success status, and the e2e saw a 200 where its contract
// is 200-or-503.
delete process.env.PORTAL_ATTESTATION_SECRET;

const { Hono } = await import("hono");
const { postAttest, postAttestChallenge } = await import("../src/routes/attest.js");

const app = new Hono();
app.post("/attest/challenge", postAttestChallenge);
app.post("/attest", postAttest);

/** @param {string} path */
function post(path) {
  return app.request(path, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: "{}",
  });
}

for (const path of ["/attest/challenge", "/attest"]) {
  test(`${path} answers 503 attestation_not_configured, as a real response`, async () => {
    const response = await post(path);
    assert.equal(response.status, 503);
    assert.deepEqual(await response.json(), { error: "attestation_not_configured" });
  });
}
