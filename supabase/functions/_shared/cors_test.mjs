import assert from "node:assert/strict";
import test from "node:test";

import {
  DEFAULT_ALLOWED_ORIGINS,
  corsHeaders,
  handleCors,
  parseAllowedOrigins,
} from "./cors.js";

test("default CORS policy allows exactly the documented portal origins", () => {
  assert.deepEqual(
    [...DEFAULT_ALLOWED_ORIGINS].sort(),
    [
      "http://127.0.0.1:8090",
      "http://127.0.0.1:8091",
      "http://localhost:8090",
      "http://localhost:8091",
      "https://portal.freyajeffers.rocks",
    ],
    "the default allowlist is exactly the documented origins, with no wildcard",
  );
  assert.ok(!parseAllowedOrigins().has("*"), "a parsed default never yields a wildcard");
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
      Origin: "http://127.0.0.1:8091",
      "Access-Control-Request-Method": "POST",
    },
  });
  const response = handleCors(request);
  assert.equal(response.status, 204);
  assert.equal(response.headers.get("Access-Control-Allow-Methods"), "POST, OPTIONS");
  assert.match(response.headers.get("Access-Control-Allow-Headers"), /authorization/);
  assert.equal(response.headers.get("Vary"), "Origin");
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
