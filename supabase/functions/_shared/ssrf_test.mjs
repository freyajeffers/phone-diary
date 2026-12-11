// SSRF regression tests for the UnifiedPush delivery path.
//
// A device can register a distributor endpoint. That string is attacker-controlled:
// without validation, a notification would make the Edge Function POST to
// 169.254.169.254 (cloud metadata) or to an internal service. These tests pin
// the rules before any request is made, and pin that redirects cannot turn an
// accepted public URL into a private one.
//
// R12-CR-06 adds the second half: a hostname that looks public and resolves to a
// private address. The resolver is injected here, so each case states the answer
// the delivery path is reacting to.
import assert from "node:assert/strict";
import { assertPublicResolution, deliverWake, isPrivateOrReservedAddress, validateEndpoint } from "./deliver.js";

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
  "https://[ff02::1]/path",
  "https://224.0.0.1/path",
  "https://push.internal/path",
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

// --- the shared range predicate -------------------------------------------
for (const address of ["10.1.1.1", "127.0.0.1", "169.254.169.254", "100.64.0.9", "198.18.0.1", "239.1.1.1"]) {
  assert.equal(isPrivateOrReservedAddress(address), true, `${address} is not public`);
}
for (const address of ["93.184.216.34", "8.8.8.8", "2606:4700:4700::1111", "::ffff:93.184.216.34"]) {
  assert.equal(isPrivateOrReservedAddress(address), false, `${address} is public`);
}
assert.equal(isPrivateOrReservedAddress("::ffff:10.0.0.1"), true, "a mapped private v4 is private");
console.log("address ranges       : PASS");

// --- resolution happens before the request --------------------------------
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
const publicResolver = async () => ["93.184.216.34"];

const result = await deliverWake({
  endpoint: "https://push.example.org/up/device",
  fetchImpl: fakeFetch,
  resolveHost: publicResolver,
});
assert.equal(result.ok, true);
assert.equal(calls, 1);
assert.equal(String(lastUrl), "https://push.example.org/up/device");
assert.equal(lastInit?.redirect, "error", "redirects must not be followed");
assert.equal(lastInit?.method, "POST");
console.log("redirects disabled  : PASS");

for (const endpoint of ["https://169.254.169.254/latest/meta-data/", "http://push.example.org/x"]) {
  calls = 0;
  const blocked = await deliverWake({ endpoint, fetchImpl: fakeFetch, resolveHost: publicResolver });
  assert.equal(blocked.ok, false);
  assert.match(blocked.detail, /unsupported push endpoint/i);
  assert.equal(calls, 0, `${endpoint} must be refused before any fetch`);
}
console.log("no request to private endpoints: PASS");

// --- DNS rebinding --------------------------------------------------------
{
  calls = 0;
  let asked = "";
  const rebinding = async (host) => {
    asked = host;
    return ["169.254.169.254"];
  };
  const refused = await deliverWake({
    endpoint: "https://updates.attacker.example/up/device",
    fetchImpl: fakeFetch,
    resolveHost: rebinding,
  });
  assert.equal(refused.ok, false);
  assert.match(refused.detail, /resolves to a private address/i);
  assert.equal(asked, "updates.attacker.example", "the hostname itself is what is resolved");
  assert.equal(calls, 0, "nothing may be fetched when the name resolves privately");
}
console.log("rebinding to metadata: PASS");

{
  // A split answer is refused rather than filtered: fetch would pick an address
  // itself, so "one of them is public" says nothing about the one contacted.
  calls = 0;
  const split = await deliverWake({
    endpoint: "https://split.example/up/device",
    fetchImpl: fakeFetch,
    resolveHost: async () => ["93.184.216.34", "127.0.0.1"],
  });
  assert.equal(split.ok, false);
  assert.match(split.detail, /resolves to a private address/i);
  assert.equal(calls, 0);
}
console.log("split-horizon answer : PASS");

{
  calls = 0;
  const empty = await deliverWake({
    endpoint: "https://gone.example/up/device",
    fetchImpl: fakeFetch,
    resolveHost: async () => [],
  });
  assert.equal(empty.ok, false);
  assert.match(empty.detail, /does not resolve/i);
  assert.equal(calls, 0);

  const broken = await deliverWake({
    endpoint: "https://gone.example/up/device",
    fetchImpl: fakeFetch,
    resolveHost: async () => {
      throw new Error("NXDOMAIN");
    },
  });
  assert.equal(broken.ok, false);
  assert.match(broken.detail, /does not resolve/i);
  assert.equal(calls, 0);
}
console.log("unresolvable refused : PASS");

{
  // A literal public address needs no DNS, and must not be refused because a
  // resolver is unreachable.
  calls = 0;
  const literal = await deliverWake({
    endpoint: "https://93.184.216.34/up/device",
    fetchImpl: fakeFetch,
    resolveHost: async () => {
      throw new Error("the resolver must not be asked about a literal address");
    },
  });
  assert.equal(literal.ok, true);
  assert.equal(calls, 1);
}
console.log("literal public v4    : PASS");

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
    resolveHost: publicResolver,
  });
  assert.equal(refused.ok, false);
  assert.match(refused.detail, /unsupported push endpoint/i);
  assert.equal(calls, 0);
}
console.log("refused before encryption   : PASS");

{
  calls = 0;
  const refused = await deliverWake({
    endpoint: "https://rebind.example/up/device",
    p256dh: "not-a-key",
    auth: "not-a-secret",
    fetchImpl: fakeFetch,
    resolveHost: async () => ["10.0.0.7"],
  });
  assert.equal(refused.ok, false);
  assert.match(refused.detail, /resolves to a private address/i);
  assert.equal(calls, 0);
}
console.log("rebinding refused before encryption: PASS");

// --- the resolver check is exported and usable on its own -----------------
await assert.doesNotReject(() => assertPublicResolution(new URL("https://push.example.org/x"), publicResolver));
await assert.rejects(
  () => assertPublicResolution(new URL("https://push.example.org/x"), async () => ["192.168.0.1"]),
  /resolves to a private address/i,
);
console.log("resolver guard       : PASS");

console.log("\nSSRF policy test: PASS");
