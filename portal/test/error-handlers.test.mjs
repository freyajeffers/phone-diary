// @ts-check
// The two handlers a request falls into when no route decided: an unmatched URL and an
// uncaught throw.
//
// Both used to be the framework's defaults — a bare `404 Not Found` in a browser tab, and a
// bare 500 — which is the worst answer for the one visitor who is already confused. Both
// are wired now, and both are exercised here through a real `Hono` app rather than read as
// source text: the handlers are exported, so the request can actually be made.

import assert from "node:assert/strict";
import test from "node:test";

import { Hono } from "hono";

import { BodyTooLargeError } from "../src/lib/body.js";
import { errorHandler, notFoundHandler } from "../src/routes/errors.js";
import { indexSource } from "./source-bundle.mjs";

/**
 * A tiny app with the two handlers wired the way `index.js` wires them, plus whatever
 * throwing route a case needs.
 *
 * @param {Record<string, (c: any) => any>} [throwing]
 */
function appWith(throwing = {}) {
  const app = new Hono();
  for (const [path, handler] of Object.entries(throwing)) app.get(path, handler);
  app.notFound(notFoundHandler);
  app.onError(errorHandler);
  return app;
}

test("both handlers are registered, and registered after the routes", () => {
  const source = indexSource();
  const notFound = source.indexOf("app.notFound(notFoundHandler)");
  const onError = source.indexOf("app.onError(errorHandler)");

  assert.ok(notFound > 0, "app.notFound(notFoundHandler) is wired");
  assert.ok(onError > 0, "app.onError(errorHandler) is wired");
  assert.match(source, /import \{ errorHandler, notFoundHandler \} from "\.\/routes\/errors\.js"/);
  // Registered last so the file reads in the order a request travels: middleware, routes,
  // and the two ends. Hono resolves them per request, so this is about reading order.
  assert.ok(notFound > source.lastIndexOf("app.post("), "registered after the routes");
  assert.ok(onError > notFound);
});

test("an unmatched URL returns generic JSON without reflecting its path", async () => {
  const res = await appWith().request("http://127.0.0.1:8091/nothing-here", {
    headers: { host: "127.0.0.1:8091" },
  });

  assert.equal(res.status, 404);
  assert.match(res.headers.get("content-type") ?? "", /application\/json/);
  assert.deepEqual(await res.json(), { error: "not_found", message: "resource not found" });
});

test("the 404 never prints a message, a path or a stack", async () => {
  const body = await (
    await appWith().request("http://127.0.0.1:8091/../../etc/passwd", { headers: { host: "127.0.0.1:8091" } })
  ).text();

  assert.doesNotMatch(body, /at .*\.js:\d+/, "no stack frames");
  assert.doesNotMatch(body, /ENOENT|TypeError|ReferenceError/, "no internal error text");
  assert.doesNotMatch(body, /etc\/passwd/, "the requested path is not echoed");
});

test("an uncaught throw is generic JSON with a request id and no detail", async () => {
  const app = appWith({
    "/boom": () => {
      throw new Error("connection to db-7.internal refused while reading device_events");
    },
  });
  const res = await app.request("http://127.0.0.1:8091/boom", { headers: { host: "127.0.0.1:8091" } });

  assert.equal(res.status, 500);
  const body = await res.json();
  assert.equal(body.error, "internal");
  assert.equal(body.message, "internal server error");
  assert.match(body.request_id, /^[0-9a-f-]{36}$/);
  assert.equal(res.headers.get("x-request-id"), body.request_id);
  assert.equal(JSON.stringify(body).includes("db-7.internal"), false);
  assert.equal(JSON.stringify(body).includes("device_events"), false);
});

test("a form post does not offer a reload that would re-post it", async () => {
  const app = new Hono();
  app.post("/f/f1/delete", () => {
    throw new Error("boom");
  });
  app.notFound(notFoundHandler);
  app.onError(errorHandler);
  const res = await app.request("http://127.0.0.1:8091/f/f1/delete", {
    method: "POST",
    headers: { host: "127.0.0.1:8091", "content-type": "application/x-www-form-urlencoded" },
    body: "csrf=x",
  });

  assert.equal(res.status, 500);
  const body = await res.text();
  assert.doesNotMatch(body, /Reload this page/, "a reload would repeat the delete");
});

test("a GET error remains generic JSON", async () => {
  const app = appWith({
    "/f/f1/reports": () => {
      throw new Error("boom");
    },
  });
  const body = await (
    await app.request("http://127.0.0.1:8091/f/f1/reports?days=7", { headers: { host: "127.0.0.1:8091" } })
  ).json();

  assert.equal(body.error, "internal");
  assert.equal(body.message, "internal server error");
  assert.match(body.request_id, /^[0-9a-f-]{36}$/);
});

test("a token verification failure is a generic 500 with a request id", async () => {
  // Two portals on one host share a cookie jar, because cookies ignore ports: the local
  // instance's session then arrives at the deployment, whose key cannot read it. Every
  // query fails PGRST301 and the page used to be an unexplained 500 forever.
  const app = appWith({
    "/f/f1": () => {
      throw new Error('PGRST301: JWSError JWSInvalidSignature ... "no suitable key"');
    },
  });
  const res = await app.request("http://127.0.0.1:8091/f/f1", {
    headers: { host: "127.0.0.1:8091", cookie: "pd_session_abc123=c29tZS1jb29raWU" },
  });

  assert.equal(res.status, 500);
  const body = await res.json();
  assert.equal(body.error, "internal");
  assert.equal(body.message, "internal server error");
  assert.match(body.request_id, /^[0-9a-f-]{36}$/);
});

test("a body over the cap is a 413 that names the limit, not a 500", async () => {
  const app = appWith({
    "/upload": () => {
      throw new BodyTooLargeError(256 * 1024);
    },
  });
  const res = await app.request("http://127.0.0.1:8091/upload", { headers: { host: "127.0.0.1:8091" } });

  assert.equal(res.status, 413);
  const body = await res.json();
  assert.equal(body.error, "too_large");
  assert.equal(body.limit_bytes, 256 * 1024);
  assert.match(body.request_id, /^[0-9a-f-]{36}$/);
});
