import test from "node:test";
import assert from "node:assert/strict";

import { publicBaseUrl, isLoopbackUrl } from "../src/auth.js";
import { config, normaliseHost } from "../src/env.js";

// The deployed unit carried PORTAL_PUBLIC_URL=http://127.0.0.1:8090, so every magic link it
// emailed sent the parent to their own machine and signing in on the public host was
// impossible. These cases pin the rule that made it possible and the guard that stops it
// recurring.
const req = (headers) => new Request("http://internal/", { headers });

/** Runs `fn` with `config.publicUrl` set, restoring it afterwards. */
function withPublicUrl(value, fn) {
  const saved = config.publicUrl;
  const savedHosts = config.allowedHosts;
  config.publicUrl = value;
  config.allowedHosts = [...new Set([...savedHosts, normaliseHost("portal.example.org")])];
  try {
    return fn();
  } finally {
    config.publicUrl = saved;
    config.allowedHosts = savedHosts;
  }
}

test("a loopback public URL cannot capture a request that came through a tunnel", () => {
  withPublicUrl("http://127.0.0.1:8090", () => {
    const base = publicBaseUrl(
      req({ "x-forwarded-host": "portal.example.org", "x-forwarded-proto": "https" }),
    );
    assert.equal(base, "https://portal.example.org");
  });
});

test("a real public URL still wins, because it is a deliberate setting", () => {
  withPublicUrl("https://portal.example.org", () => {
    const base = publicBaseUrl(req({ "x-forwarded-host": "somewhere-else.example" }));
    assert.equal(base, "https://portal.example.org");
  });
});

test("a direct dev request with no proxy headers keeps the loopback URL", () => {
  withPublicUrl("http://127.0.0.1:8090", () => {
    const base = publicBaseUrl(req({ host: "127.0.0.1:8090" }));
    assert.equal(base, "http://127.0.0.1:8090");
  });
});

test("with nothing configured, the request's own origin is used", () => {
  withPublicUrl("", () => {
    assert.equal(publicBaseUrl(req({ host: "127.0.0.1:8090" })), "http://127.0.0.1:8090");
    assert.equal(
      publicBaseUrl(req({ "x-forwarded-host": "portal.example.org", "x-forwarded-proto": "https" })),
      "https://portal.example.org",
    );
  });
});

test("loopback detection covers the forms a setting actually takes", () => {
  for (const value of [
    "http://127.0.0.1:8090",
    "http://localhost",
    "https://localhost:8443/",
    "http://[::1]:8090",
  ]) {
    assert.equal(isLoopbackUrl(value), true, value);
  }
  for (const value of ["https://portal.example.org", "https://127.example.org", ""]) {
    assert.equal(isLoopbackUrl(value), false, value);
  }
});
