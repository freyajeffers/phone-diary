import assert from "node:assert/strict";
import test from "node:test";

import { healthDetailAllowed, publicHealth, securityHeaders } from "../src/lib/http-security.js";

test("HSTS is emitted only for a secure deployment", () => {
  const secure = securityHeaders({ secureCookies: true });
  assert.equal(secure["Strict-Transport-Security"], "max-age=31536000; includeSubDomains");
  assert.equal(securityHeaders({ secureCookies: false })["Strict-Transport-Security"], undefined);
});

test("browser isolation headers are always present", () => {
  const headers = securityHeaders({ secureCookies: false });
  assert.equal(headers["Cross-Origin-Opener-Policy"], "same-origin-allow-popups");
  assert.match(headers["Permissions-Policy"], /camera=\(\)/);
  assert.match(headers["Permissions-Policy"], /microphone=\(\)/);
});

test("browser auth may connect to the configured Supabase origin", () => {
  const headers = securityHeaders({
    secureCookies: true,
    supabaseUrl: "https://example.supabase.co/",
  });
  assert.match(
    headers["Content-Security-Policy"],
    /connect-src 'self' https:\/\/example\.supabase\.co;/,
  );
});

test("public health carries status only", () => {
  assert.deepEqual(publicHealth(true), { status: "ok" });
  assert.deepEqual(publicHealth(false), { status: "degraded" });
});

test("loopback can read detail, but a tunneled request cannot", () => {
  assert.equal(healthDetailAllowed({ remoteIp: "127.0.0.1" }), true);
  assert.equal(
    healthDetailAllowed({ remoteIp: "127.0.0.1", cfConnectingIp: "203.0.113.4" }),
    false,
    "cloudflared connects from loopback but carries the real client IP",
  );
});

test("a non-loopback bearer token cannot unlock detail", () => {
  const base = { remoteIp: "203.0.113.4", token: "a-secret-token" };
  assert.equal(healthDetailAllowed({ ...base, authorization: "Bearer a-secret-token" }), false);
  assert.equal(healthDetailAllowed({ ...base, authorization: "Bearer wrong" }), false);
  assert.equal(healthDetailAllowed({ ...base }), false);
});
