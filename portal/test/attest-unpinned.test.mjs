import assert from "node:assert/strict";
import test from "node:test";

// A deployment that has a signing secret but no pinned signer digest cannot answer the
// only question that matters — "was this APK signed by our release key?" — so it must say
// so instead of minting a verdict. R12-CR-02. This is a separate file because the route
// reads its configuration at module load.
process.env.PORTAL_ATTESTATION_SECRET = "unpinned-test-secret";
delete process.env.PORTAL_ATTESTATION_SIGNER_SHA256;

const { Hono } = await import("hono");
const { postAttest, postAttestChallenge } = await import("../src/routes/attest.js");

const app = new Hono();
app.post("/attest/challenge", postAttestChallenge);
app.post("/attest", postAttest);

for (const path of ["/attest/challenge", "/attest"]) {
  test(`${path} answers 503 when no signer digest is pinned`, async () => {
    const response = await app.request(
      path,
      { method: "POST", headers: { "Content-Type": "application/json" }, body: "{}" },
      { attestationStore: { burnChallenge: async () => "burned" }, revocationSnapshot: null },
    );
    assert.equal(response.status, 503);
    assert.deepEqual(await response.json(), { error: "attestation_not_configured" });
  });
}
