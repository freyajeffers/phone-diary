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

import { config } from "../src/env.js";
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

test("an unmatched URL is a page with a way back, not a bare 404 line", async () => {
  const res = await appWith().request("http://127.0.0.1:8091/nothing-here", {
    headers: { host: "127.0.0.1:8091" },
  });

  assert.equal(res.status, 404);
  assert.match(res.headers.get("content-type") ?? "", /text\/html/);
  const body = await res.text();
  assert.match(body, /<h1>Page not found<\/h1>/);
  assert.match(body, /href="\/sign-in"/, "a signed-out visitor is offered sign-in");
  assert.match(body, /<html lang="en" dir="ltr">/, "it is the same frame every other page uses");
  assert.match(body, /role="alert"/, "and it says so to a screen reader");
});

test("the 404 never prints a message, a path or a stack", async () => {
  const body = await (
    await appWith().request("http://127.0.0.1:8091/../../etc/passwd", { headers: { host: "127.0.0.1:8091" } })
  ).text();

  assert.doesNotMatch(body, /at .*\.js:\d+/, "no stack frames");
  assert.doesNotMatch(body, /ENOENT|TypeError|ReferenceError/, "no internal error text");
  assert.doesNotMatch(body, /etc\/passwd/, "the requested path is not echoed");
});

test("an uncaught throw is a 500 page with a reference, and no detail", async () => {
  const app = appWith({
    "/boom": () => {
      throw new Error("connection to db-7.internal refused while reading device_events");
    },
  });
  const res = await app.request("http://127.0.0.1:8091/boom", { headers: { host: "127.0.0.1:8091" } });

  assert.equal(res.status, 500);
  const body = await res.text();
  assert.match(body, /<h1>Something went wrong<\/h1>/);
  assert.match(body, /Reference [0-9a-f]{8}\./, "the parent gets something to quote");
  // The message is written for whoever debugs this, and it names a host and a table.
  assert.doesNotMatch(body, /db-7\.internal/);
  assert.doesNotMatch(body, /device_events/);
  assert.doesNotMatch(body, /at .*\.js:\d+/);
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

test("a get keeps its own address as the retry", async () => {
  const app = appWith({
    "/f/f1/reports": () => {
      throw new Error("boom");
    },
  });
  const body = await (
    await app.request("http://127.0.0.1:8091/f/f1/reports?days=7", { headers: { host: "127.0.0.1:8091" } })
  ).text();

  assert.match(body, /href="\/f\/f1\/reports\?days=7"[^>]*>Reload this page/);
});

test("a token from another installation signs out cleanly instead of 500ing", async () => {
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

  assert.equal(res.status, 303);
  assert.equal(res.headers.get("location"), "/sign-in?notice=session-elsewhere");
  const cleared = res.headers.get("set-cookie") ?? "";
  // The session cookie is named per backend, so the assertion reads the name the handler
  // uses rather than a literal: two portals on one host must not share a cookie jar.
  assert.match(cleared, new RegExp(`${config.cookieName}=;`), "the unusable cookie is dropped, not kept");
  assert.match(cleared, /Max-Age=0/i);
  assert.doesNotMatch(cleared, /pd_session_abc123/, "and a cookie this portal never wrote is not touched");
});

test("a body over the cap is a 413 that names the limit, not a 500", async () => {
  const app = appWith({
    "/upload": () => {
      throw new BodyTooLargeError(256 * 1024);
    },
  });
  const res = await app.request("http://127.0.0.1:8091/upload", { headers: { host: "127.0.0.1:8091" } });

  assert.equal(res.status, 413);
  assert.deepEqual(await res.json(), { error: "too_large", limit_bytes: 256 * 1024 });
});
