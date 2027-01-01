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
import { NotBundleError, WrongPassphraseError } from "../src/lib/sneakernet.js";
import { errorHandler, notFoundHandler } from "../src/routes/errors.js";
import { csrfGuard, hostGuard, resolveLocale, resolveTheme } from "../src/routes/middleware.js";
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
  const body = await res.json();
  assert.equal(body.error, "not_found");
  assert.equal(body.message, "resource not found");
  assert.match(body.request_id, /^[0-9a-f-]{36}$/);
  assert.equal(res.headers.get("x-request-id"), body.request_id);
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

test("a browser hitting an unmatched URL gets a localized 404 HTML page without reflecting the path", async () => {
  const app = new Hono();
  app.use("*", resolveLocale);
  app.use("*", resolveTheme);
  app.notFound(notFoundHandler);
  app.onError(errorHandler);

  const res = await app.request("http://127.0.0.1:8091/missing/../../etc/passwd", {
    headers: {
      host: "127.0.0.1:8091",
      accept: "text/html,application/xhtml+xml",
      cookie: "pd_theme=dark",
    },
  });

  assert.equal(res.status, 404);
  assert.match(res.headers.get("content-type") ?? "", /text\/html/);
  const requestId = res.headers.get("x-request-id") ?? "";
  assert.match(requestId, /^[0-9a-f-]{36}$/);
  const html = await res.text();
  assert.match(html, /class="theme-dark"/);
  assert.match(html, /Error 404 · Page not found/);
  assert.match(html, /<h1>Page not found<\/h1>/);
  assert.ok(html.includes(requestId), "renders correlation id");
  assert.doesNotMatch(html, /etc\/passwd/, "never reflects untrusted path");
  assert.match(html, /href="\/sign-in">Sign in<\/a>/);
});

test("browser 400 bundle errors render the dedicated localized 400 template with family context", async () => {
  for (const err of [new NotBundleError("bad magic"), new WrongPassphraseError()]) {
    const app = new Hono();
    app.use("*", resolveLocale);
    app.use("*", resolveTheme);
    app.post("/f/fam-42/devices/dev-7/sneakernet/events", (c) => {
      c.set("family", { id: "fam-42", name: "Winslow" });
      c.set("session", { email: "parent@example.test", user_id: "u1" });
      throw err;
    });
    app.onError(errorHandler);

    const res = await app.request("http://127.0.0.1:8091/f/fam-42/devices/dev-7/sneakernet/events", {
      method: "POST",
      headers: {
        host: "127.0.0.1:8091",
        accept: "text/html",
      },
    });

    assert.equal(res.status, 400);
    assert.match(res.headers.get("content-type") ?? "", /text\/html/);
    const html = await res.text();
    assert.match(html, /Error 400 · Invalid request/);
    assert.match(html, /<h1>This request could not be read<\/h1>/);
    assert.match(html, /Phone Diary offline bundle/);
    assert.match(html, /href="\/f\/fam-42\/devices\/dev-7">Back to this phone<\/a>/);
    assert.match(html, /href="\/f\/fam-42">Go to family overview<\/a>/);
    assert.match(html, /href="\/account">Your account<\/a>/);
    assert.doesNotMatch(html, /Reload this page/, "never offers reload on POST");
    assert.doesNotMatch(html, /bad magic/, "never leaks internal error message");
  }
});

test("browser 413 error renders formatted upload limit, request id, and household recovery links", async () => {
  const app = new Hono();
  app.use("*", resolveLocale);
  app.use("*", resolveTheme);
  app.post("/f/fam-42/devices/dev-7/sneakernet/events", (c) => {
    c.set("family", { id: "fam-42", name: "Winslow" });
    c.set("session", { email: "parent@example.test", user_id: "u1" });
    throw new BodyTooLargeError(5 * 1024 * 1024);
  });
  app.onError(errorHandler);

  const res = await app.request("http://127.0.0.1:8091/f/fam-42/devices/dev-7/sneakernet/events", {
    method: "POST",
    headers: {
      host: "127.0.0.1:8091",
      accept: "text/html",
    },
  });

  assert.equal(res.status, 413);
  assert.match(res.headers.get("content-type") ?? "", /text\/html/);
  const requestId = res.headers.get("x-request-id") ?? "";
  assert.match(requestId, /^[0-9a-f-]{36}$/);
  const html = await res.text();
  assert.match(html, /Error 413 · Request too large/);
  assert.match(html, /<h1>This file is too large to upload<\/h1>/);
  assert.match(html, /5 MiB/);
  assert.ok(html.includes(requestId));
  assert.match(html, /href="\/f\/fam-42\/devices\/dev-7">Back to this phone<\/a>/);
  assert.match(html, /href="\/f\/fam-42">Go to family overview<\/a>/);
  assert.match(html, /href="\/account">Your account<\/a>/);
  assert.doesNotMatch(html, /Reload this page/);
});

test("browser 500 on GET under a loaded family offers reload, family overview, account, and sign-in", async () => {
  const app = new Hono();
  app.use("*", resolveLocale);
  app.use("*", resolveTheme);
  app.get("/f/fam-42/reports", (c) => {
    c.set("family", { id: "fam-42", name: "Winslow" });
    c.set("session", { email: "parent@example.test", user_id: "u1" });
    throw new Error("db-7.internal connection refused");
  });
  app.onError(errorHandler);

  const res = await app.request("http://127.0.0.1:8091/f/fam-42/reports?days=7", {
    headers: {
      host: "127.0.0.1:8091",
      accept: "text/html",
    },
  });

  assert.equal(res.status, 500);
  assert.match(res.headers.get("content-type") ?? "", /text\/html/);
  const html = await res.text();
  assert.match(html, /Error 500 · Server error/);
  assert.match(html, /<h1>Something went wrong<\/h1>/);
  assert.match(html, /href="\/f\/fam-42\/reports\?days=7">Reload this page<\/a>/);
  assert.match(html, /href="\/f\/fam-42">Go to family overview<\/a>/);
  assert.match(html, /href="\/account">Your account<\/a>/);
  assert.match(html, /href="\/sign-in">Sign in again<\/a>/);
  assert.doesNotMatch(html, /db-7\.internal/);
});

test("browser 500 on POST never offers reload and token failures prioritize sign-in recovery", async () => {
  const app = new Hono();
  app.use("*", resolveLocale);
  app.use("*", resolveTheme);
  app.post("/f/fam-42/delete", (c) => {
    c.set("family", { id: "fam-42", name: "Winslow" });
    c.set("session", { email: "parent@example.test", user_id: "u1" });
    throw new Error("unexpected write error");
  });
  app.get("/f/fam-42/token-fail", (c) => {
    c.set("family", { id: "fam-42", name: "Winslow" });
    c.set("session", { email: "parent@example.test", user_id: "u1" });
    throw new Error('PGRST301: JWSError JWSInvalidSignature "no suitable key"');
  });
  app.onError(errorHandler);

  const postRes = await app.request("http://127.0.0.1:8091/f/fam-42/delete", {
    method: "POST",
    headers: { host: "127.0.0.1:8091", accept: "text/html" },
  });
  assert.equal(postRes.status, 500);
  const postHtml = await postRes.text();
  assert.doesNotMatch(postHtml, /Reload this page/);

  const tokenRes = await app.request("http://127.0.0.1:8091/f/fam-42/token-fail", {
    headers: { host: "127.0.0.1:8091", accept: "text/html" },
  });
  assert.equal(tokenRes.status, 500);
  const tokenHtml = await tokenRes.text();
  assert.match(tokenHtml, /class="button" href="\/sign-in">Sign in again<\/a>/);
  assert.doesNotMatch(tokenHtml, /Reload this page/);
  assert.doesNotMatch(tokenHtml, /PGRST301|JWSInvalidSignature/);
});

test("Spanish locale is respected on HTML error pages", async () => {
  const app = new Hono();
  app.use("*", resolveLocale);
  app.use("*", resolveTheme);
  app.post("/upload", () => {
    throw new BodyTooLargeError(5 * 1024 * 1024);
  });
  app.onError(errorHandler);

  const res = await app.request("http://127.0.0.1:8091/upload", {
    method: "POST",
    headers: {
      host: "127.0.0.1:8091",
      accept: "text/html",
      "accept-language": "es-MX,es;q=0.9",
    },
  });

  assert.equal(res.status, 413);
  assert.equal(res.headers.get("content-language"), "es");
  const html = await res.text();
  assert.match(html, /<html lang="es"/);
  assert.match(html, /Error 413 · Solicitud demasiado grande/);
  assert.match(html, /Este archivo es demasiado grande para subirlo/);
  assert.match(html, /Qué puedes hacer ahora/);
});

test("JSON-only routes and x-csrf callers stay JSON even when Accept includes text/html", async () => {
  const app = new Hono();
  app.post("/account/passkeys/registration", () => {
    throw new Error("ceremony fault");
  });
  app.post("/any-route", () => {
    throw new BodyTooLargeError(64 * 1024);
  });
  app.onError(errorHandler);

  const apiRes = await app.request("http://127.0.0.1:8091/account/passkeys/registration", {
    method: "POST",
    headers: { host: "127.0.0.1:8091", accept: "text/html" },
  });
  assert.equal(apiRes.status, 500);
  assert.match(apiRes.headers.get("content-type") ?? "", /application\/json/);
  const apiBody = await apiRes.json();
  assert.equal(apiBody.error, "internal");
  assert.match(apiBody.request_id, /^[0-9a-f-]{36}$/);

  const csrfRes = await app.request("http://127.0.0.1:8091/any-route", {
    method: "POST",
    headers: { host: "127.0.0.1:8091", accept: "text/html", "x-csrf": "tok" },
  });
  assert.equal(csrfRes.status, 413);
  assert.match(csrfRes.headers.get("content-type") ?? "", /application\/json/);
  const csrfBody = await csrfRes.json();
  assert.equal(csrfBody.error, "too_large");
  assert.equal(csrfBody.limit_bytes, 64 * 1024);
});

test("csrfGuard HTML refusal uses the unified boundary while hostGuard 421 keeps its static fallback", async () => {
  const loopback = `127.0.0.1:${config.port}`;
  const app = new Hono();
  app.use("*", hostGuard);
  app.use("*", resolveLocale);
  app.use("*", csrfGuard);
  app.post("/sign-in", (c) => c.text("ok"));

  const badHost = await app.request("http://evil.example/sign-in", {
    method: "POST",
    headers: { host: "evil.example", accept: "text/html" },
  });
  assert.equal(badHost.status, 421);
  const badHostHtml = await badHost.text();
  assert.match(badHostHtml, /<h1>Request refused<\/h1>/);
  assert.doesNotMatch(badHostHtml, /\/assets\/portal\.css/, "hostGuard stays static pre-locale HTML");

  const crossOrigin = await app.request(`http://${loopback}/sign-in`, {
    method: "POST",
    headers: {
      host: loopback,
      accept: "text/html",
      "accept-language": "es",
      origin: "https://evil.example",
      "sec-fetch-site": "cross-site",
    },
  });
  assert.equal(crossOrigin.status, 403);
  const crossOriginHtml = await crossOrigin.text();
  assert.match(crossOriginHtml, /\/assets\/portal\.css/);
  assert.match(crossOriginHtml, /Error 403 · Solicitud rechazada/);
  assert.match(crossOriginHtml, /Ese formulario se envió desde otro sitio/);
});
