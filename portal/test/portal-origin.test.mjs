// @ts-check
import assert from "node:assert/strict";
import test from "node:test";
import { portalOrigin } from "../src/routes/portal-origin.js";

/** @param {string} url */
function ctx(url) {
  return { req: { url } };
}

test("portalOrigin returns valid config.publicUrl when host and scheme are allowed", () => {
  const httpsCfg = {
    publicUrl: "https://portal.example.org",
    publicAllowedHosts: new Set(["portal.example.org"]),
    publiclyServed: true,
    allowedHosts: ["portal.example.org", "127.0.0.1:8090"],
  };
  assert.equal(
    portalOrigin(ctx("http://127.0.0.1:8090/docs/provisioning"), httpsCfg),
    "https://portal.example.org",
  );

  const localCfg = {
    publicUrl: "http://127.0.0.1:8090",
    publicAllowedHosts: new Set(["127.0.0.1:8090"]),
    publiclyServed: false,
    allowedHosts: ["127.0.0.1:8090"],
  };
  assert.equal(
    portalOrigin(ctx("http://localhost:8090/docs/provisioning"), localCfg),
    "http://127.0.0.1:8090",
  );
});

test("portalOrigin falls back to allowed request origin when publicUrl is unset or invalid", () => {
  const unsetPublicCfg = {
    publicUrl: "",
    publicAllowedHosts: new Set(),
    publiclyServed: false,
    allowedHosts: ["127.0.0.1:8090", "portal.example.org"],
  };
  assert.equal(
    portalOrigin(ctx("http://127.0.0.1:8090/f/fam1/devices/provision-qr"), unsetPublicCfg),
    "http://127.0.0.1:8090",
  );
  assert.equal(
    portalOrigin(ctx("https://portal.example.org/docs/provisioning?x=1"), unsetPublicCfg),
    "https://portal.example.org",
  );

  // Public deployment rejects cleartext http:// publicUrl and falls back to request origin.
  const cleartextPublicCfg = {
    publicUrl: "http://portal.example.org",
    publicAllowedHosts: new Set(["portal.example.org"]),
    publiclyServed: true,
    allowedHosts: ["portal.example.org"],
  };
  assert.equal(
    portalOrigin(ctx("https://portal.example.org/docs/provisioning"), cleartextPublicCfg),
    "https://portal.example.org",
  );

  // Public URL whose host is not pinned in publicAllowedHosts falls back to request origin.
  const unpinnedPublicCfg = {
    publicUrl: "https://evil.example.org",
    publicAllowedHosts: new Set(["portal.example.org"]),
    publiclyServed: true,
    allowedHosts: ["portal.example.org"],
  };
  assert.equal(
    portalOrigin(ctx("https://portal.example.org/docs/provisioning"), unpinnedPublicCfg),
    "https://portal.example.org",
  );
});

test("portalOrigin returns empty string for disallowed hosts or malformed request URLs", () => {
  const cfg = {
    publicUrl: "https://unlisted.example.org",
    publicAllowedHosts: new Set(["portal.example.org"]),
    publiclyServed: true,
    allowedHosts: ["portal.example.org", "127.0.0.1:8090"],
  };
  assert.equal(portalOrigin(ctx("https://attacker.example.org/docs/provisioning"), cfg), "");
  assert.equal(portalOrigin(ctx("https://portal.example.org.evil.test/docs/provisioning"), cfg), "");
  assert.equal(portalOrigin(ctx("not a valid url"), cfg), "");
  assert.equal(portalOrigin(ctx("javascript:alert(1)"), cfg), "");
});

test("portalOrigin uses runtime config defaults when called with one argument", () => {
  assert.equal(portalOrigin(ctx("http://127.0.0.1:8090/docs/provisioning")), "http://127.0.0.1:8090");
  assert.equal(portalOrigin(ctx("https://disallowed.example.invalid/docs/provisioning")), "");
});
