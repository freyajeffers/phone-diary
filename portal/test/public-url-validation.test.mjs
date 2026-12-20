import test from "node:test";
import assert from "node:assert/strict";

import {
  isAllowedHost,
  parseAllowedHosts,
  validatePublicUrl,
} from "../src/lib/public-url.js";

test("allowlisted HTTPS URL passes with an exact normalized host", () => {
  const allowed = parseAllowedHosts("Portal.Example.org");
  assert.equal(isAllowedHost("portal.example.org", allowed), true);
  assert.equal(validatePublicUrl("https://PORTAL.EXAMPLE.ORG/callback", { allowedHosts: allowed }), true);
});

test("non-allowlisted hosts and userinfo confusion are rejected", () => {
  const allowed = parseAllowedHosts("good.example.org");
  assert.equal(validatePublicUrl("https://evil.example.org/", { allowedHosts: allowed }), false);
  assert.equal(validatePublicUrl("https://evil.example.org@good.example.org/", { allowedHosts: allowed }), false);
});

test("wrong schemes, ports, malformed URLs, and empty config fail closed", () => {
  const allowed = parseAllowedHosts("good.example.org");
  assert.equal(validatePublicUrl("http://good.example.org/", { allowedHosts: allowed }), false);
  assert.equal(validatePublicUrl("https://good.example.org:8443/", { allowedHosts: allowed }), false);
  assert.equal(validatePublicUrl("not a URL", { allowedHosts: allowed }), false);
  assert.equal(validatePublicUrl("https://good.example.org/", { allowedHosts: new Set() }), false);
  assert.equal(validatePublicUrl("https://good.example.org/", { allowedHosts: undefined }), false);
});

test("allowlist parsing rejects wildcards and malformed entries", () => {
  assert.equal(parseAllowedHosts("*.example.org").size, 0);
  assert.equal(parseAllowedHosts("good.example.org, bad entry").size, 0);
  assert.equal(parseAllowedHosts("").size, 0);
});

test("IDN hostnames compare by URL-normalized ASCII form", () => {
  const allowed = parseAllowedHosts("xn--bcher-kva.example");
  assert.equal(validatePublicUrl("https://bücher.example/", { allowedHosts: allowed }), true);
});
