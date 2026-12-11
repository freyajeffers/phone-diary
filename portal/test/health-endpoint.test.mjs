import assert from "node:assert/strict";
import test from "node:test";

import { healthDetailAllowed, publicHealth } from "../src/lib/http-security.js";

// The live timeout and route behaviour are exercised by tools/check-ux.sh against
// a running portal. These pin the contract that script cannot assert on its own.
test("the public body has no build or deployment metadata", () => {
  const body = publicHealth(true);
  assert.deepEqual(Object.keys(body), ["status"]);
  for (const leaked of ["commit", "version", "target", "started_at", "supabase"]) {
    assert.equal(Object.hasOwn(body, leaked), false, `${leaked} must not be public`);
  }
});

test("a Cloudflare client is never treated as loopback", () => {
  for (const ip of ["203.0.113.4", "198.51.100.9"]) {
    assert.equal(
      healthDetailAllowed({ remoteIp: "127.0.0.1", cfConnectingIp: ip }),
      false,
    );
  }
});

test("any forwarding header disqualifies a loopback peer, not only Cloudflare's", () => {
  // A proxy that is not Cloudflare leaves the peer address as loopback and forgets
  // CF-Connecting-IP. The header is what says the connection came through one.
  for (const header of ["xForwardedFor", "xRealIp", "forwarded"]) {
    assert.equal(
      healthDetailAllowed({ remoteIp: "127.0.0.1", [header]: "203.0.113.4" }),
      false,
      `${header} must disqualify loopback`,
    );
    assert.equal(
      healthDetailAllowed({ remoteIp: "::1", [header]: "203.0.113.4" }),
      false,
      `${header} must disqualify IPv6 loopback too`,
    );
  }
  // And the honest loopback request still works.
  assert.equal(healthDetailAllowed({ remoteIp: "127.0.0.1" }), true);
});

test("IPv6 loopback works", () => {
  assert.equal(healthDetailAllowed({ remoteIp: "::1" }), true);
});
