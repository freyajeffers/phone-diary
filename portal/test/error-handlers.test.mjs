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
import { errorHandler, notFoundHandler, wantsHtml } from "../src/routes/errors.js";
import {
  requestLogging,
  resolveLocale,
  resolveTheme,
  securityHeadersMiddleware,
} from "../src/routes/middleware.js";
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

// ---------------------------------------------------------------------------
// Content-negotiated HTML error pages
// ---------------------------------------------------------------------------

/**
 * A Hono app wired with the portal's logging, security headers, locale, and theme
 * middlewares plus the global error boundaries.
 *
 * @param {(app: Hono) => void} [configure]
 */
function portalAppWith(configure = () => {}) {
  const app = new Hono();
  app.use("*", requestLogging);
  app.use("*", securityHeadersMiddleware);
  app.use("*", resolveLocale);
  app.use("*", resolveTheme);
  configure(app);
  app.notFound(notFoundHandler);
  app.onError(errorHandler);
  return app;
}

const BROWSER_ACCEPT = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8";

test("GET /does-not-exist with Accept: text/html returns localized 404 HTML with theme and noindex", async () => {
  const app = portalAppWith();
  const res = await app.request("http://127.0.0.1:8091/does-not-exist", {
    headers: {
      host: "127.0.0.1:8091",
      accept: BROWSER_ACCEPT,
      cookie: "pd_theme=dark",
    },
  });

  assert.equal(res.status, 404);
  assert.match(res.headers.get("content-type") ?? "", /text\/html/);
  assert.equal(res.headers.get("cache-control"), "no-store");
  assert.ok(res.headers.get("x-request-id"), "X-Request-Id preserved");
  assert.equal(res.headers.get("x-frame-options"), "DENY");
  assert.match(res.headers.get("content-security-policy") ?? "", /default-src 'self'/);

  const body = await res.text();
  assert.match(body, /<html[^>]*class="theme-dark"/);
  assert.match(body, /<meta name="robots" content="noindex">/);
  assert.match(body, /<h1>Page not found<\/h1>/);
  assert.match(body, /role="alert"/);
  assert.match(body, /href="\/sign-in">Sign in<\/a>/);
  assert.match(body, /href="\/">Portal home<\/a>/);
  assert.doesNotMatch(body, /does-not-exist/, "requested path is never reflected");
});

test("signed-in 404 HTML offers family and account links from session cookie presence without DB queries", async () => {
  const app = portalAppWith();
  const res = await app.request("http://127.0.0.1:8091/stale-bookmark", {
    headers: {
      host: "127.0.0.1:8091",
      accept: "text/html",
      cookie: `${config.cookieName}=sealed-cookie-value`,
    },
  });

  assert.equal(res.status, 404);
  assert.match(res.headers.get("content-type") ?? "", /text\/html/);
  const body = await res.text();
  assert.match(body, /href="\/">Go to your families<\/a>/);
  assert.match(body, /href="\/account">Your account<\/a>/);
  assert.doesNotMatch(body, /stale-bookmark/);
});

test("Accept: application/json, x-csrf, and JSON-only routes keep JSON responses even with text/html", async () => {
  const app = portalAppWith((a) => {
    a.get("/health", () => {
      throw new Error("probe fail");
    });
    a.get("/metrics", () => {
      throw new Error("metrics fail");
    });
    a.post("/attest", () => {
      throw new Error("attest fail");
    });
    a.post("/auth/session", () => {
      throw new Error("session fail");
    });
    a.post("/account/passkeys/registration", () => {
      throw new Error("passkey fail");
    });
    a.get("/f/f1/devices/d1/files", () => {
      throw new Error("files fail");
    });
  });

  const jsonCases = [
    { url: "http://127.0.0.1:8091/does-not-exist", headers: { accept: "application/json" }, status: 404 },
    {
      url: "http://127.0.0.1:8091/does-not-exist",
      headers: { accept: "application/json, text/html" },
      status: 404,
    },
    { url: "http://127.0.0.1:8091/does-not-exist", headers: { accept: "text/html;q=0" }, status: 404 },
    {
      url: "http://127.0.0.1:8091/does-not-exist",
      headers: { accept: "text/html", "x-csrf": "tok" },
      status: 404,
    },
    { url: "http://127.0.0.1:8091/health", headers: { accept: "text/html" }, status: 500 },
    { url: "http://127.0.0.1:8091/metrics", headers: { accept: "text/html" }, status: 500 },
    { url: "http://127.0.0.1:8091/attest", method: "POST", headers: { accept: "text/html" }, status: 500 },
    { url: "http://127.0.0.1:8091/auth/session", method: "POST", headers: { accept: "text/html" }, status: 500 },
    {
      url: "http://127.0.0.1:8091/account/passkeys/registration",
      method: "POST",
      headers: { accept: "text/html" },
      status: 500,
    },
    { url: "http://127.0.0.1:8091/f/f1/devices/d1/files", headers: { accept: "text/html" }, status: 500 },
  ];

  for (const tc of jsonCases) {
    const res = await app.request(tc.url, {
      method: tc.method ?? "GET",
      headers: { host: "127.0.0.1:8091", ...tc.headers },
    });
    assert.equal(res.status, tc.status, `${tc.method ?? "GET"} ${tc.url}`);
    assert.match(res.headers.get("content-type") ?? "", /application\/json/, `${tc.url} must return JSON`);
    const data = await res.json();
    assert.equal(typeof data.error, "string");
  }
});

test("an uncaught GET error with Accept: text/html renders serverErrorPage with request ID and safe reload link", async () => {
  const app = portalAppWith((a) => {
    a.get("/f/f1/reports", async () => {
      await Promise.resolve();
      throw new Error("connection to db-7.internal refused while reading device_events");
    });
  });

  const res = await app.request("http://127.0.0.1:8091/f/f1/reports?days=7", {
    headers: {
      host: "127.0.0.1:8091",
      accept: BROWSER_ACCEPT,
      cookie: `${config.cookieName}=sealed-cookie-value; pd_theme=light`,
    },
  });

  assert.equal(res.status, 500);
  assert.match(res.headers.get("content-type") ?? "", /text\/html/);
  assert.equal(res.headers.get("cache-control"), "no-store");
  assert.equal(res.headers.get("x-frame-options"), "DENY");
  const requestId = res.headers.get("x-request-id") ?? "";
  assert.match(requestId, /^[0-9a-f-]{36}$/);

  const body = await res.text();
  assert.match(body, /<html[^>]*class="theme-light"/);
  assert.match(body, /<meta name="robots" content="noindex">/);
  assert.match(body, /<h1>Something went wrong<\/h1>/);
  assert.ok(body.includes(`Reference ${requestId}.`), "page displays matching X-Request-Id");
  assert.match(body, /href="\/f\/f1\/reports\?days=7">Reload this page<\/a>/);
  assert.match(body, /href="\/">Go to your families<\/a>/);
  assert.match(body, /href="\/account">Your account<\/a>/);
  assert.match(body, /href="\/sign-in">Sign in again<\/a>/);
  assert.equal(body.includes("db-7.internal"), false, "no internal host leaked");
  assert.equal(body.includes("device_events"), false, "no internal table leaked");
});

test("an uncaught POST, PUT, PATCH, or DELETE error with Accept: text/html omits Reload this page", async () => {
  const app = portalAppWith((a) => {
    for (const method of ["post", "put", "patch", "delete"]) {
      a[method]("/f/f1/delete", () => {
        throw new Error("boom");
      });
    }
  });

  for (const method of ["POST", "PUT", "PATCH", "DELETE"]) {
    const res = await app.request("http://127.0.0.1:8091/f/f1/delete", {
      method,
      headers: { host: "127.0.0.1:8091", accept: BROWSER_ACCEPT },
    });
    assert.equal(res.status, 500, method);
    assert.match(res.headers.get("content-type") ?? "", /text\/html/, method);
    const body = await res.text();
    assert.match(body, /<h1>Something went wrong<\/h1>/, method);
    assert.doesNotMatch(body, /Reload this page/, `${method} must never offer reload`);
  }
});

test("BodyTooLargeError, NotBundleError, and WrongPassphraseError render styled HTML pages for browsers", async () => {
  const app = portalAppWith((a) => {
    a.post("/upload", () => {
      throw new BodyTooLargeError(256 * 1024);
    });
    a.post("/bundle/bad", () => {
      throw new NotBundleError("bad magic");
    });
    a.post("/bundle/passphrase", () => {
      throw new WrongPassphraseError("auth tag mismatch");
    });
  });

  const res413 = await app.request("http://127.0.0.1:8091/upload", {
    method: "POST",
    headers: { host: "127.0.0.1:8091", accept: BROWSER_ACCEPT },
  });
  assert.equal(res413.status, 413);
  assert.match(res413.headers.get("content-type") ?? "", /text\/html/);
  const reqId413 = res413.headers.get("x-request-id") ?? "";
  const body413 = await res413.text();
  assert.match(body413, /<h1>Request too large<\/h1>/);
  assert.ok(body413.includes(`Reference ${reqId413}.`));
  assert.match(body413, /href="\/"/);
  assert.doesNotMatch(body413, /Reload this page/);

  for (const path of ["/bundle/bad", "/bundle/passphrase"]) {
    const res400 = await app.request(`http://127.0.0.1:8091${path}`, {
      method: "POST",
      headers: { host: "127.0.0.1:8091", accept: BROWSER_ACCEPT },
    });
    assert.equal(res400.status, 400, path);
    assert.match(res400.headers.get("content-type") ?? "", /text\/html/, path);
    const reqId400 = res400.headers.get("x-request-id") ?? "";
    const body400 = await res400.text();
    assert.match(body400, /<h1>Could not open bundle<\/h1>/, path);
    assert.ok(body400.includes(`Reference ${reqId400}.`), path);
    assert.match(body400, /href="\/"/, path);
    assert.doesNotMatch(body400, /bad magic|auth tag mismatch/, "raw exception message never leaked");
  }
});

test("Spanish locale is preserved in both notFoundHandler and errorHandler after async throw", async () => {
  const app = portalAppWith((a) => {
    a.get("/es-boom", async () => {
      await new Promise((resolve) => setTimeout(resolve, 1));
      throw new Error("boom");
    });
  });

  const res404 = await app.request("http://127.0.0.1:8091/no-existe", {
    headers: {
      host: "127.0.0.1:8091",
      accept: BROWSER_ACCEPT,
      "accept-language": "es-MX,es;q=0.9",
    },
  });
  assert.equal(res404.status, 404);
  const body404 = await res404.text();
  assert.match(body404, /<html lang="es"/);
  assert.match(body404, /<h1>Página no encontrada<\/h1>/);

  const res500 = await app.request("http://127.0.0.1:8091/es-boom", {
    headers: {
      host: "127.0.0.1:8091",
      accept: BROWSER_ACCEPT,
      cookie: "pd_locale=es",
    },
  });
  assert.equal(res500.status, 500);
  const body500 = await res500.text();
  assert.match(body500, /<html lang="es"/);
  assert.match(body500, /<h1>Algo salió mal<\/h1>/);
  assert.match(body500, /Recargar esta página/);
});

test("HTML error rendering falls back to minimal static HTML if layout/html throws", async () => {
  /** @type {Record<string, string>} */
  const headers = {};
  const fakeContext = {
    req: {
      method: "GET",
      path: "/broken-frame",
      url: "http://127.0.0.1:8091/broken-frame",
      header: (/** @type {string} */ name) => (name.toLowerCase() === "accept" ? "text/html" : undefined),
      query: () => "",
    },
    get: (/** @type {string} */ key) => {
      if (key === "theme") throw new Error("theme lookup exploded");
      if (key === "requestId") return "0195c8a2-7b4d-7000-8000-123456789abc";
      return undefined;
    },
    header: (/** @type {string} */ name, /** @type {string} */ value) => {
      headers[name.toLowerCase()] = value;
    },
    html: (/** @type {string} */ markup, /** @type {number} */ status) =>
      new Response(markup, { status, headers: { "content-type": "text/html; charset=UTF-8", ...headers } }),
  };

  assert.equal(wantsHtml(fakeContext), true);
  const res = errorHandler(new Error("boom"), fakeContext);
  assert.equal(res.status, 500);
  assert.equal(res.headers.get("x-request-id"), "0195c8a2-7b4d-7000-8000-123456789abc");
  const body = await res.text();
  assert.match(body, /<h1>Something went wrong<\/h1>/);
  assert.match(body, /Reference 0195c8a2-7b4d-7000-8000-123456789abc\./);
  assert.match(body, /<meta name="robots" content="noindex">/);
  assert.match(body, /href="\/"/);
  assert.doesNotMatch(body, /theme lookup exploded/);
});
