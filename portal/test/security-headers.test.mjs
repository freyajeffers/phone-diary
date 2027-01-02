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

test("securityHeadersMiddleware preserves route-defined CSP on /verify.html and applies default CSP elsewhere", async () => {
  process.env.SUPABASE_ANON_KEY ||= "test-anon-key-for-security-headers";
  process.env.SUPABASE_URL ||= "http://127.0.0.1:54321";

  const { Hono } = await import("hono");
  const { securityHeadersMiddleware } = await import("../src/routes/middleware.js");
  const { getStandaloneVerifier } = await import("../src/routes/static-assets.js");

  const app = new Hono();
  app.use("*", securityHeadersMiddleware);
  app.get("/verify.html", getStandaloneVerifier);
  app.get("/standard", (c) => c.html("<!doctype html><p>ok</p>"));
  app.get("/empty-csp", (c) => {
    c.header("Content-Security-Policy", "");
    return c.text("ok");
  });
  app.get("/whitespace-csp", (c) => {
    c.header("Content-Security-Policy", "   ");
    return c.text("ok");
  });

  const verifyRes = await app.request("/verify.html");
  assert.equal(verifyRes.status, 200);
  const verifyCsp = verifyRes.headers.get("content-security-policy") ?? "";
  assert.match(verifyCsp, /default-src 'none'/);
  assert.match(verifyCsp, /script-src 'sha256-/);
  assert.match(verifyCsp, /style-src 'sha256-/);
  assert.ok(!verifyCsp.includes("script-src 'self'"), "/verify.html must not have its CSP overwritten by portal default");
  assert.equal(verifyRes.headers.get("x-frame-options"), "DENY");
  assert.equal(verifyRes.headers.get("x-content-type-options"), "nosniff");
  assert.equal(verifyRes.headers.get("referrer-policy"), "same-origin");
  assert.equal(verifyRes.headers.get("cross-origin-opener-policy"), "same-origin-allow-popups");
  assert.match(verifyRes.headers.get("permissions-policy") ?? "", /camera=\(\)/);
  assert.equal(verifyRes.headers.get("cache-control"), "no-store");

  const standardRes = await app.request("/standard");
  assert.equal(standardRes.status, 200);
  const standardCsp = standardRes.headers.get("content-security-policy") ?? "";
  assert.match(standardCsp, /default-src 'self'/);
  assert.match(standardCsp, /style-src 'self'/);
  assert.match(standardCsp, /script-src 'self'/);
  assert.match(standardCsp, /frame-ancestors 'none'/);
  assert.equal(standardRes.headers.get("x-frame-options"), "DENY");
  assert.equal(standardRes.headers.get("x-content-type-options"), "nosniff");
  assert.equal(standardRes.headers.get("cache-control"), "no-store");

  for (const path of ["/empty-csp", "/whitespace-csp"]) {
    const res = await app.request(path);
    assert.equal(res.status, 200);
    const csp = res.headers.get("content-security-policy") ?? "";
    assert.match(csp, /default-src 'self'/, `${path} must fall back to the default portal CSP`);
    assert.match(csp, /script-src 'self'/);
    assert.equal(res.headers.get("x-frame-options"), "DENY");
  }
});
