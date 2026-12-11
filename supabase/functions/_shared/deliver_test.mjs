// Delivery test: exercises the real POST path through the injectable fetch.
//
//   node supabase/functions/_shared/deliver_test.mjs
//
// The RFC 8291 vector proves the encryption; this proves the request that
// carries it — headers, body shape, auth, and failure handling. The endpoint is
// a public HTTPS URL: the SSRF policy test covers rejection of private ones,
// and a local HTTP server would no longer be a valid distributor endpoint.

import assert from "node:assert/strict";
import { deliverWake, WAKE_PAYLOAD } from "./deliver.js";

const seen = [];
let nextStatus = 200;

const fakeFetch = async (_url, init) => {
  seen.push({
    headers: new Headers(init.headers),
    body: Buffer.from(/** @type {Uint8Array} */ (init.body)),
    init,
  });
  return new Response(null, { status: nextStatus });
};
const url = "https://push.example.org/up/device";
// The endpoint is a name, so delivery resolves it first (R12-CR-06); a fixed
// public answer keeps this test about headers and bodies, not about DNS.
const resolveHost = async () => ["93.184.216.34"];

// --- plain delivery (ntfy-style distributor) -------------------------------
const plain = await deliverWake({ endpoint: url, fetchImpl: fakeFetch, resolveHost });
assert.equal(plain.ok, true, "plain delivery should succeed");
assert.equal(seen.length, 1);

let last = seen.at(-1);
assert.equal(last.init.method, "POST");
assert.equal(last.headers.get("content-type"), "application/json");
assert.equal(last.headers.get("ttl"), "900");
assert.equal(last.headers.get("urgency"), "high");
assert.equal(last.headers.get("authorization"), null, "no auth header without a secret");
assert.deepEqual(JSON.parse(last.body.toString()), { v: 1, t: "sync" });
assert.deepEqual(
  JSON.parse(last.body.toString()),
  JSON.parse(new TextDecoder().decode(WAKE_PAYLOAD)),
  "payload matches the exported constant",
);
console.log("plain delivery     : PASS", JSON.stringify(JSON.parse(last.body.toString())));

// --- with a distributor bearer token --------------------------------------
const withAuth = await deliverWake({
  endpoint: url,
  authSecret: "tk_secret_value",
  fetchImpl: fakeFetch,
  resolveHost,
});
assert.equal(withAuth.ok, true);
last = seen.at(-1);
assert.equal(last.headers.get("authorization"), "Bearer tk_secret_value");
console.log("auth header        : PASS");

// --- encrypted delivery ---------------------------------------------------
const UA_PUBLIC = "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4";
const AUTH = "BTBZMqHH6r4Tts7J_aSIgg";
const encrypted = await deliverWake({
  endpoint: url,
  p256dh: UA_PUBLIC,
  auth: AUTH,
  fetchImpl: fakeFetch,
  resolveHost,
});
assert.equal(encrypted.ok, true);
last = seen.at(-1);
assert.equal(last.headers.get("content-encoding"), "aes128gcm");
assert.equal(last.headers.get("content-type"), "application/octet-stream");
// 86-byte header + plaintext + 0x02 delimiter + 16-byte GCM tag
assert.equal(last.body.length, 86 + WAKE_PAYLOAD.length + 1 + 16);
assert.notEqual(last.body.toString().includes("sync"), true, "ciphertext must not leak the marker");
console.log("encrypted delivery : PASS", last.body.length, "bytes");

// --- distributor rejects --------------------------------------------------
nextStatus = 500;
const rejected = await deliverWake({ endpoint: url, fetchImpl: fakeFetch, resolveHost });
assert.equal(rejected.ok, false);
assert.equal(rejected.status, 500);
assert.match(rejected.detail, /HTTP 500/);
console.log("5xx reported       : PASS", rejected.detail);

nextStatus = 410;
const gone = await deliverWake({ endpoint: url, fetchImpl: fakeFetch, resolveHost });
assert.equal(gone.status, 410, "410 surfaces so the caller can disable the endpoint");
console.log("410 reported       : PASS");

// --- network failure ------------------------------------------------------
const failingFetch = async () => {
  throw new TypeError("fetch failed");
};
const dead = await deliverWake({
  endpoint: url,
  fetchImpl: failingFetch,
  resolveHost,
  timeoutMs: 1500,
});
assert.equal(dead.ok, false);
assert.equal(dead.status, 0, "network failure reports status 0, not a fake HTTP code");
console.log("unreachable        : PASS", dead.detail.slice(0, 40));

console.log("\nDelivery test: PASS");
