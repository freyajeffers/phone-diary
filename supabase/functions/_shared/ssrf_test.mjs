// SSRF regression tests for the UnifiedPush delivery path.
//
// A device can register a distributor endpoint. That string is attacker-controlled:
// without validation, a notification would make the Edge Function POST to
// 169.254.169.254 (cloud metadata) or to an internal service. These tests pin
// the rules before any request is made, and pin that redirects cannot turn an
// accepted public URL into a private one.
import assert from "node:assert/strict";
import { deliverWake, validateEndpoint } from "./deliver.js";

const rejected = [
  "http://push.example.org/path",
  "https://127.0.0.1/path",
  "https://localhost/path",
  "https://10.0.0.1/path",
  "https://192.168.1.20/path",
  "https://172.16.5.4/path",
  "https://169.254.169.254/latest/meta-data/iam/security-credentials/",
  "https://0.0.0.0/path",
  "https://[::1]/path",
  "https://[fd00::1]/path",
  "https://[fe80::1]/path",
  "https://user:secret@push.example.org/path",
];

for (const endpoint of rejected) {
  assert.throws(
    () => validateEndpoint(endpoint),
    /unsupported push endpoint/i,
    `${endpoint} must be refused`,
  );
}

assert.equal(
  validateEndpoint("https://push.example.org:8443/up/device").href,
  "https://push.example.org:8443/up/device",
);
console.log("endpoint policy      : PASS (public HTTPS accepted)");

let calls = 0;
/** @type {RequestInit | undefined} */
let lastInit;
/** @type {string | URL | undefined} */
let lastUrl;
const fakeFetch = async (url, init) => {
  calls += 1;
  lastUrl = url;
  lastInit = init;
  return new Response(null, { status: 204 });
};

const result = await deliverWake({
  endpoint: "https://push.example.org/up/device",
  fetchImpl: fakeFetch,
});
assert.equal(result.ok, true);
assert.equal(calls, 1);
assert.equal(String(lastUrl), "https://push.example.org/up/device");
assert.equal(lastInit?.redirect, "error", "redirects must not be followed");
assert.equal(lastInit?.method, "POST");
console.log("redirects disabled  : PASS");

for (const endpoint of ["https://169.254.169.254/latest/meta-data/", "http://push.example.org/x"]) {
  calls = 0;
  const blocked = await deliverWake({ endpoint, fetchImpl: fakeFetch });
  assert.equal(blocked.ok, false);
  assert.match(blocked.detail, /unsupported push endpoint/i);
  assert.equal(calls, 0, `${endpoint} must be refused before any fetch`);
}
console.log("no request to private endpoints: PASS");

// --- validation before encryption ------------------------------------------
// T23: a blocked endpoint must not reach RFC 8291 at all. The keys below are
// deliberately unusable, so if encryption ran first this would fail while
// parsing the key pair; the endpoint sentence is the proof that it did not.
{
  calls = 0;
  const refused = await deliverWake({
    endpoint: "https://169.254.169.254/latest/meta-data/",
    p256dh: "not-a-key",
    auth: "not-a-secret",
    fetchImpl: fakeFetch,
  });
  assert.equal(refused.ok, false);
  assert.match(refused.detail, /unsupported push endpoint/i);
  assert.equal(calls, 0);
}
console.log("refused before encryption   : PASS");

console.log("\nSSRF policy test: PASS");
