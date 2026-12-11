import assert from "node:assert/strict";
import test from "node:test";

import {
  DEFAULT_ALLOWED_ORIGINS,
  corsHeaders,
  handleCors,
  parseAllowedOrigins,
} from "./cors.js";

test("default CORS policy allows the portal origin and no loopback", () => {
  assert.deepEqual(
    [...DEFAULT_ALLOWED_ORIGINS].sort(),
    ["https://portal.freyajeffers.rocks"],
    "the default allowlist is the production portal, with no wildcard and no loopback",
  );
  const defaults = parseAllowedOrigins();
  assert.ok(!defaults.has("*"), "a parsed default never yields a wildcard");
  // R12-CR-10: a page on localhost must not be able to call a deployed function
  // by default. Local development opts in through PORTAL_ALLOWED_ORIGINS.
  assert.ok(!defaults.has("http://127.0.0.1:8090"), "loopback is not a default origin");
  assert.ok(!defaults.has("http://localhost:8091"), "loopback is not a default origin");
  assert.ok(
    parseAllowedOrigins("http://127.0.0.1:8090, http://localhost:8091").has("http://127.0.0.1:8090"),
    "a developer can still allow loopback explicitly",
  );
});

test("configured CORS origins are normalized and constrained to HTTP origins", () => {
  assert.deepEqual(
    [...parseAllowedOrigins(" https://example.test/ , http://localhost:8091 ")],
    ["https://example.test", "http://localhost:8091"],
  );
  assert.throws(() => parseAllowedOrigins("https://example.test/path"), /origin/);
  assert.throws(() => parseAllowedOrigins("file:///tmp/page"), /origin/);
  assert.throws(() => parseAllowedOrigins("*"), /origin/);
});

test("allowed browser origin is reflected and varies by Origin", () => {
  const request = new Request("https://api.example.test/functions/v1/sign-policy", {
    headers: { Origin: "https://portal.freyajeffers.rocks" },
  });
  const headers = corsHeaders(request);
  assert.equal(headers.get("Access-Control-Allow-Origin"), "https://portal.freyajeffers.rocks");
  assert.equal(headers.get("Vary"), "Origin");
  assert.equal(headers.get("Access-Control-Allow-Credentials"), null);
});

test("disallowed browser origin is rejected before the function handler", async () => {
  const request = new Request("https://api.example.test/functions/v1/sign-policy", {
    method: "OPTIONS",
    headers: {
      Origin: "https://evil.example",
      "Access-Control-Request-Method": "POST",
    },
  });
  const response = handleCors(request);
  assert.equal(response.status, 403);
  assert.deepEqual(await response.json(), { error: "origin_not_allowed" });
});

test("non-browser requests keep the internal server-to-server path working", () => {
  const request = new Request("https://api.example.test/functions/v1/notify-push", {
    method: "POST",
  });
  assert.equal(handleCors(request), null);
  assert.equal(corsHeaders(request).get("Access-Control-Allow-Origin"), null);
});

test("allowed preflight advertises only the supported POST surface", async () => {
  const request = new Request("https://api.example.test/functions/v1/sign-policy", {
    method: "OPTIONS",
    headers: {
      Origin: "https://portal.freyajeffers.rocks",
      "Access-Control-Request-Method": "POST",
    },
  });
  const response = handleCors(request);
  assert.equal(response.status, 204);
  assert.equal(response.headers.get("Access-Control-Allow-Methods"), "POST, OPTIONS");
  assert.match(response.headers.get("Access-Control-Allow-Headers"), /authorization/);
  assert.equal(response.headers.get("Vary"), "Origin");
});

test("a loopback preflight is refused unless it is configured", () => {
  const request = new Request("https://api.example.test/functions/v1/sign-policy", {
    method: "OPTIONS",
    headers: {
      Origin: "http://127.0.0.1:8091",
      "Access-Control-Request-Method": "POST",
    },
  });
  const response = handleCors(request);
  assert.equal(response?.status, 403, "the default policy does not admit loopback");
  assert.equal(
    handleCors(request, new Set(["http://127.0.0.1:8091"]))?.status,
    204,
    "an explicitly configured loopback origin still works",
  );
});

test("preflight cannot expand the function to another method", async () => {
  const request = new Request("https://api.example.test/functions/v1/sign-policy", {
    method: "OPTIONS",
    headers: {
      Origin: "https://portal.freyajeffers.rocks",
      "Access-Control-Request-Method": "PUT",
    },
  });
  const response = handleCors(request);
  assert.equal(response.status, 405);
  assert.deepEqual(await response.json(), { error: "method_not_allowed" });
});

console.log("CORS tests: PASS");
