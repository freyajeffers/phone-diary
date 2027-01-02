// @ts-check
// The request pipeline: host pinning, bodies, the CSRF decision, theme, family guard.

import { publicBaseUrl } from "../auth.js";
import { config } from "../env.js";
import { isAllowedHost } from "../lib/public-url.js";
import { runWithLocale } from "../i18n/index.js";
import { LOCALE_COOKIE, negotiateLocale } from "../i18n/locale.js";
import { MAX_FORM_BYTES, MAX_MULTIPART_BYTES, fieldOf, readBodyLimited, readMultipart } from "../lib/body.js";
import { CSRF_EXEMPT, csrfVerdict, formErrorTarget, formRefusalPath } from "../lib/csrf.js";
import { securityHeaders } from "../lib/http-security.js";
import { logger, statusClass, uuidv7 } from "../lib/logging.js";
import { metrics, routeClassForRequest } from "../lib/metrics.js";
import { familyRole, getFamily, pendingAsksCount } from "../lib/queries.js";
import { clientKey, createRateLimiter } from "../lib/rate-limit.js";
import { runWithRequestId } from "../lib/request-context.js";
import { SPAN_KIND, SPAN_STATUS, routeTemplateForRequest, tracer } from "../lib/tracing.js";
import { clientFor } from "../session.js";
import { familyUnavailablePage, layout } from "../views.js";
import { THEMES, html } from "./page-frame.js";
import { loadSession, signInRedirect } from "./session-cookie.js";
import { deleteCookie, getCookie } from "hono/cookie";

/** The methods that change something, and therefore need a CSRF decision. */
const MUTATING = new Set(["POST", "PUT", "PATCH", "DELETE"]);

// ---------------------------------------------------------------------------
// One NDJSON line per request (§13.17)
// ---------------------------------------------------------------------------
// The line carries a route *class* and a status *class*, never the raw path: a path
// holds a family or device id, which is exactly the identifier a log must not keep.
// The request id is generated here, returned to the client in `X-Request-Id`, and made
// available to every backend call so `append_audit()` can join a sensitive read to the
// portal line that caused it.
//
// A failed request is logged and re-thrown, not swallowed: Hono's error handler still
// produces the response the caller sees.
/**
 * Builds the request logging and OTLP route-tracing middleware for a given tracer.
 * Exported so tests can verify OTLP spans with an isolated tracer instance.
 *
 * @param {typeof tracer} [activeTracer]
 */
export function createRequestLogging(activeTracer = tracer) {
  /**
   * @param {import("hono").Context} c
   * @param {() => Promise<void>} next
   */
  return async function requestLoggingMiddleware(c, next) {
    const requestId = uuidv7();
    const started = process.hrtime.bigint();
    const elapsedMs = () => Number((process.hrtime.bigint() - started) / 1_000_000n);
    c.set("requestId", requestId);
    c.header("X-Request-Id", requestId);

    const method = c.req.method;
    await activeTracer.withSpan(
      {
        name: method,
        kind: SPAN_KIND.SERVER,
        attributes: {
          "http.request.method": method,
        },
      },
      async (span) => {
        try {
          await runWithRequestId(requestId, next);
        } catch (error) {
          const route = routeClassForRequest(c.req.routePath, c.req.path);
          const routeTemplate = routeTemplateForRequest(c.req.routePath, c.req.path);
          const errorClass = error instanceof Error ? error.name : "Error";
          span.setName(`${method} ${routeTemplate}`);
          span.setAttributes({
            "http.route": routeTemplate,
            "portal.route_class": route,
            "http.response.status_code": 500,
            "http.response.status_class": "5xx",
            "error.type": errorClass,
          });
          span.setStatus(SPAN_STATUS.ERROR);

          metrics.recordRequest({ route, status: 500, durationMs: elapsedMs() });
          logger.log({
            event: "request_error",
            request_id: requestId,
            method,
            route,
            // The message can hold a value a caller supplied; only the class is logged.
            error_class: errorClass,
            duration_ms: elapsedMs(),
          });
          throw error;
        }

        const durationMs = elapsedMs();
        const route = routeClassForRequest(c.req.routePath, c.req.path);
        const routeTemplate = routeTemplateForRequest(c.req.routePath, c.req.path);
        const status = c.res.status;
        const statusCls = statusClass(status);
        metrics.recordRequest({ route, status, durationMs });
        // `session` means the request carried a session — a resolved one on a family route, or
        // the cookie everywhere else. It is deliberately not a claim that the request was
        // authorized: that is the route's decision, and a log line that called a revoked cookie
        // "authenticated" would be wrong in the one case an operator is reading it for.
        const hasSession = Boolean(c.get("session") || getCookie(c, config.cookieName));
        const principal = hasSession ? "session" : "anonymous";

        span.setName(`${method} ${routeTemplate}`);
        span.setAttributes({
          "http.route": routeTemplate,
          "portal.route_class": route,
          "http.response.status_code": status,
          "http.response.status_class": statusCls,
          "portal.principal": principal,
        });
        if (status >= 500) {
          span.setStatus(SPAN_STATUS.ERROR);
        }

        logger.log({
          event: "request",
          request_id: requestId,
          method,
          route,
          status,
          status_class: statusCls,
          duration_ms: durationMs,
          principal,
        });
      },
    );
  };
}

/**
 * @param {import("hono").Context} c
 * @param {() => Promise<void>} next
 */
export const requestLogging = createRequestLogging(tracer);

// ---------------------------------------------------------------------------
// Security headers (§13.10): no third-party scripts, no framing, no caching of
// documents. Assets keep their own long cache header.
// ---------------------------------------------------------------------------
export async function securityHeadersMiddleware(c, next) {
  await next();
  for (const [name, value] of Object.entries(securityHeaders({
    secureCookies: config.secureCookies,
    supabaseUrl: config.supabaseUrl,
  }))) c.header(name, value);
  if (!c.req.path.startsWith("/assets/")) c.header("Cache-Control", "no-store");
}

// ---------------------------------------------------------------------------
// Host pinning
// ---------------------------------------------------------------------------
// Every URL this portal emails or redirects to — a magic link, an OAuth callback, an invite
// — used to be derivable from request headers when the deployment had no public URL, and a
// cacheable redirect or a poisoned `Host` is enough to send a parent to somebody else's
// copy of the sign-in page. A deployment now *must* state its public URL (env
// `assertConfigured`), so links no longer come from headers at all; this guard is the other
// half, refusing a request that is addressed to a hostname this portal does not serve.
//
// `421 Misdirected Request` is the status that means exactly this: the request reached a
// server that cannot answer for that hostname.
/**
 * @param {import("hono").Context} c
 * @param {() => Promise<void>} next
 */
export async function hostGuard(c, next) {
  const verdict = hostVerdict(c.req.raw);
  if (verdict.ok) return next();
  return refusalPage(c, verdict.status, verdict.sentence);
}

/**
 * @param {Request} req
 * @returns {{ok: true} | {ok: false, status: 400|421, sentence: string}}
 */
export function hostVerdict(req) {
  const host = req.headers.get("host") ?? "";
  if (!host || !hostAllowed(host)) {
    return {
      ok: false,
      status: host ? 421 : 400,
      sentence: host ? "This portal does not answer for that address." : "That request did not say which site it was for.",
    };
  }

  // Every name a proxy says the request came for must also be one this portal serves. A
  // chain can name several; a single entry an operator did not configure is a request that
  // arrived through something unexpected, and refusing is cheaper than reasoning about it.
  const forwarded = String(req.headers.get("x-forwarded-host") ?? "")
    .split(",")
    .map((value) => value.trim())
    .filter(Boolean);
  for (const value of forwarded) {
    if (!hostAllowed(value)) {
      return { ok: false, status: 421, sentence: "This portal does not answer for that address." };
    }
  }

  const proto = String(req.headers.get("x-forwarded-proto") ?? "")
    .split(",")
    .map((value) => value.trim().toLowerCase())
    .filter(Boolean);
  if (proto.some((value) => value !== "http" && value !== "https")) {
    return { ok: false, status: 400, sentence: "That request named a scheme this portal cannot be reached by." };
  }
  return { ok: true };
}

/**
 * Whether a host is one this portal serves. The canonical parser and exact allowlist live in
 * `lib/public-url.js`; this middleware deliberately has no second host policy.
 * @param {string} host
 */
export function hostAllowed(host) {
  return isAllowedHost(host, config.allowedHosts);
}

// ---------------------------------------------------------------------------
// Form bodies, with a hard ceiling
// ---------------------------------------------------------------------------
// Parsing used to be `await c.req.text()` (urlencoded) and `await c.req.parseBody()`
// (multipart), both of which buffer whatever they are given, so one POST could hold the
// process's heap until it died. Both are now read through `lib/body.js`, which counts bytes
// as they arrive — `Content-Length` is a claim, chunked framing declares nothing — and
// cancels the stream the moment the cap is passed.
//
// The parsed body is what the CSRF guard reads the token from and what every route reads
// its fields from, so this runs before both.
/**
 * @param {import("hono").Context} c
 * @param {() => Promise<void>} next
 */
export async function parseFormBody(c, next) {
  if (!MUTATING.has(c.req.method)) return next();
  const type = c.req.header("content-type") ?? "";
  try {
    if (type.includes("application/x-www-form-urlencoded")) {
      const text = (await readBodyLimited(c.req.raw, MAX_FORM_BYTES)).toString("utf8");
      c.set("formBody", new URLSearchParams(text));
    } else if (type.includes("multipart/form-data")) {
      // A bundle upload. The container is capped at 4 MiB; the envelope adds the fields.
      c.set("multipartBody", await readMultipart(c.req.raw, MAX_MULTIPART_BYTES));
    }
  } catch (error) {
    if (error instanceof Error && error.name === "BodyTooLargeError") {
      return refusalPage(c, 413, "That form was too large to send.");
    }
    throw error;
  }
  return next();
}

/**
 * One field of the request's form, whichever encoding it arrived in.
 * @param {import("hono").Context} c
 * @param {string} name
 */
export function bodyField(c, name) {
  return fieldOf(c.get("formBody") ?? c.get("multipartBody") ?? null, name);
}

// ---------------------------------------------------------------------------
// The one CSRF decision (§13.11)
// ---------------------------------------------------------------------------
// Every route module used to compare the posted token to the cookie itself. That is
// twenty-five copies of one idiom, and each copy had the same holes: no token at all
// compared `undefined === undefined` and passed, nothing looked at `Origin` or
// `Sec-Fetch-Site`, and nothing was constant-time. There is one check now, it runs before
// any handler touches the database, and a route cannot forget it.
//
// A refusal answers in the shape the caller can act on: a JSON endpoint gets a 403, and a
// form gets a 303 back to the page it was drawn on with `?error=session` — the sentence
// that says nothing was changed and the token has been reissued. A cross-site `Origin` is
// not an expired form, though, so that one gets a 403 page instead of a redirect that would
// tell the parent a lie.
/**
 * @param {import("hono").Context} c
 * @param {() => Promise<void>} next
 */
export async function csrfGuard(c, next) {
  if (!MUTATING.has(c.req.method)) return next();
  const path = c.req.path;
  if (CSRF_EXEMPT.some((shape) => shape.test(path))) return next();

  const verdict = csrfVerdict({
    method: c.req.method,
    path,
    headers: c.req.raw.headers,
    canonicalOrigin: canonicalOrigin(c),
    allowedHosts: config.allowedHosts,
    allowedSchemes: config.publiclyServed ? ["https"] : ["http", "https"],
    suppliedToken: String(c.req.header("x-csrf") ?? bodyField(c, "csrf")),
    cookieToken: getCookie(c, config.csrfCookie) ?? "",
  });
  if (verdict.ok) return next();

  if (verdict.reason === "origin") {
    logger.log({
      event: "csrf_refused",
      request_id: String(c.get("requestId") ?? ""),
      method: c.req.method,
      route: c.req.routePath,
      reason: verdict.reason,
    });
    return refusalPage(c, 403, "That form was sent from another site, so nothing was changed.");
  }

  // A cookie this instance cannot verify is dead on arrival: clear it so the page the
  // parent lands on issues a fresh one instead of echoing the same unusable value forever.
  // A *mismatch* is left alone — the cookie is still good, it is the submitted copy that
  // was stale, and deleting it would break every other form the parent has open.
  if (verdict.reason === "expired") {
    deleteCookie(c, config.csrfCookie, { path: "/", secure: config.secureCookies });
  }

  if (wantsJson(c)) {
    logger.log({
      event: "csrf_refused",
      request_id: String(c.get("requestId") ?? ""),
      method: c.req.method,
      route: c.req.routePath,
      reason: verdict.reason,
    });
    return c.json({ error: "csrf", reason: verdict.reason }, 403);
  }

  const target = formErrorTarget({
    path,
    field: (name) => bodyField(c, name),
    referer: c.req.header("referer") ?? "",
    baseUrl: publicBaseUrl(c.req.raw),
  });
  if (!target) {
    // No page to return to. Refusing outright is right: inventing a redirect would guess
    // at a page the caller never opened.
    logger.log({
      event: "csrf_refused",
      request_id: String(c.get("requestId") ?? ""),
      method: c.req.method,
      route: c.req.routePath,
      reason: verdict.reason,
    });
    return refusalPage(c, 403, "That form could not be checked, so nothing was changed.");
  }
  return c.redirect(formRefusalPath(target.path, target.code), 303);
}

/**
 * The origin a request from this portal's own pages carries.
 *
 * `publicBaseUrl` is the one place that decides it, so a deployment (fixed public URL) and
 * a development instance behind a tunnel (forwarded headers) agree with the links the
 * portal emails.
 * @param {import("hono").Context} c
 */
function canonicalOrigin(c) {
  try {
    return new URL(publicBaseUrl(c.req.raw)).origin;
  } catch {
    return "";
  }
}

/**
 * Whether the caller expects JSON back. The portal's own client script sets `x-csrf` and
 * reads a body; a form post expects to land somewhere.
 * @param {import("hono").Context} c
 */
function wantsJson(c) {
  if (c.req.header("x-csrf") !== undefined) return true;
  return (c.req.header("accept") ?? "").includes("application/json");
}

/**
 * A minimal refusal page.
 *
 * Deliberately not `layout()`: these answers happen before a theme, a session or a family
 * is known, and a refusal whose renderer throws is not a refusal. The security headers
 * middleware still applies the CSP and friends to it.
 *
 * @param {import("hono").Context} c
 * @param {400|403|413|421} status
 * @param {string} sentence
 */
function refusalPage(c, status, sentence) {
  return c.html(
    `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><title>Request refused</title></head>` +
      `<body><main><h1>Request refused</h1><p>${sentence}</p><p><a href="/">Go to the start</a></p></main></body></html>`,
    status,
  );
}

// ---------------------------------------------------------------------------
// Authentication
// ---------------------------------------------------------------------------

// ---------------------------------------------------------------------------
// Rate limits for the endpoints an anonymous caller can reach (R12-PT-05)
// ---------------------------------------------------------------------------
// Attestation already had a ceiling; the ways *in* did not. Each of these spends something
// real per request — a mail, a token verification, a database write, or a guess at a bearer
// code in a URL — so each has a window an operator can explain. The limits are deliberately
// loose enough that a person mistyping an address twice never sees one, and tight enough that
// a script trying a thousand does.
const AUTH_LIMITS = [
  // Sending mail. The hosted mailer refuses after a couple an hour anyway, but that refusal
  // should be the mailer's, not the only thing standing between an address and a flood.
  { method: "POST", test: /^\/auth\/magic-link$/, limiter: createRateLimiter({ limit: 5, windowMs: 15 * 60_000 }) },
  // Spending a token. A magic-link token is single-use, so this is a ceiling on guessing.
  { method: "POST", test: /^\/auth\/callback$/, limiter: createRateLimiter({ limit: 20, windowMs: 5 * 60_000 }) },
  // Turning a passkey assertion into a session.
  { method: "POST", test: /^\/auth\/session$/, limiter: createRateLimiter({ limit: 20, windowMs: 5 * 60_000 }) },
  // The development password route exists only when asked for; it still gets a limit, because
  // a password endpoint without one is a password endpoint being guessed at.
  { method: "POST", test: /^\/sign-in$/, limiter: createRateLimiter({ limit: 10, windowMs: 5 * 60_000 }) },
  // A deletion receipt is a bearer code in a path: guessing one is the whole attack.
  { method: "GET", test: /^\/deletion-receipt\/[^/]+$/, limiter: createRateLimiter({ limit: 30, windowMs: 5 * 60_000 }) },
  // An invite token is the same shape of credential.
  { method: "GET", test: /^\/join\/[^/]+$/, limiter: createRateLimiter({ limit: 30, windowMs: 5 * 60_000 }) },
  // A diary export (R4-03). One export is up to fifty thousand rows read out of Postgres,
  // serialised and audited; a session that asks for twenty in a row is not a parent taking a
  // copy, it is someone using the export as a query engine. Six in ten minutes is more than a
  // household needs and less than makes the endpoint a lever.
  {
    method: "GET",
    test: /^\/f\/[^/]+\/devices\/[^/]+\/export$/,
    limiter: createRateLimiter({ limit: 6, windowMs: 10 * 60_000 }),
  },
];

/**
 * One rate-limit decision for the auth and bearer-code routes.
 *
 * A refused caller gets `429` and a `Retry-After`, plus a page they can act on: a parent who
 * has asked for three magic links in a minute is told to wait, not shown a stack of nothing.
 *
 * @param {import("hono").Context} c
 * @param {() => Promise<void>} next
 */
export async function authRateGuard(c, next) {
  const method = c.req.method;
  const path = c.req.path;
  const match = AUTH_LIMITS.find((entry) => entry.method === method && entry.test.test(path));
  if (!match) return next();

  const key = clientKey(
    c.req,
    c.env?.incoming?.socket?.remoteAddress ?? null,
    config.trustCfProxy,
  );
  const verdict = match.limiter.check(key);
  if (verdict.allowed) return next();

  logger.log({
    event: "rate_limited",
    request_id: String(c.get("requestId") ?? ""),
    method,
    route: c.req.routePath,
  });
  c.header("Retry-After", String(verdict.retryAfterSeconds));
  const sentence = `Too many attempts in a short time. Try again in ${Math.ceil(verdict.retryAfterSeconds / 60)} minute(s).`;
  if ((c.req.header("accept") ?? "").includes("application/json") || c.req.header("x-csrf") !== undefined) {
    return c.json({ error: "rate_limited", retry_after_seconds: verdict.retryAfterSeconds }, 429);
  }
  return c.html(
    `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><title>Please wait</title></head>` +
      `<body><main><h1>Please wait a moment</h1><p>${sentence}</p><p><a href="/sign-in">Back to sign in</a></p></main></body></html>`,
    429,
  );
}

export async function resolveTheme(c, next) {
  const chosen = getCookie(c, "pd_theme");
  c.set("theme", THEMES.has(chosen) ? chosen : "system");
  await next();
}

// ---------------------------------------------------------------------------
// Locale
// ---------------------------------------------------------------------------
// Chosen once per request and carried in an AsyncLocalStorage for every `t()` below
// (`i18n/index.js`). The response says which language it is in, and `Vary` says the choice
// depended on the cookie and the browser's header — a cache that ignored either would
// serve one parent's language to the next.
//
// The query parameter is the explicit override the switcher and the verification probes
// use. It deliberately does not write the cookie: following a hand-built link should not
// silently change a stored preference.
/**
 * @param {import("hono").Context} c
 * @param {() => Promise<void>} next
 */
export async function resolveLocale(c, next) {
  const locale = negotiateLocale({
    query: c.req.query("lang") ?? "",
    cookie: getCookie(c, LOCALE_COOKIE) ?? "",
    header: c.req.header("accept-language") ?? "",
  });
  c.set("locale", locale);
  c.header("Content-Language", locale);
  c.header("Vary", "Accept-Language, Cookie");
  return runWithLocale(locale, next);
}

// ---------------------------------------------------------------------------
// Shared guard for /f/... routes
// ---------------------------------------------------------------------------
export async function familyGuard(c, next) {
  const session = await loadSession(c);
  if (!session) {
    // A caller that asked for JSON gets a 401 it can read, not a 303 to an HTML
    // sign-in page it cannot follow: the files inventory is the portal's first
    // JSON endpoint under /f/, and a redirect body would be `null` to it.
    if (wantsJson(c)) return c.json({ error: "unauthenticated" }, 401);
    return signInRedirect(c);
  }

  const client = clientFor(session);

  // RLS makes an unauthorized family indistinguishable from a missing one, so
  // the portal can render a plain not-found without confirming existence.
  const familyId = c.req.path.split("/")[2];
  const family = familyId ? await getFamily(client, familyId) : null;
  if (!family) {
    // Deleted, or no longer this account's — the two are indistinguishable through RLS and
    // that is deliberate. Give both readings and a way forward, not a dead end.
    return html(
      c,
      layout({
        title: "Family not available",
        email: session.email,
        body: familyUnavailablePage({ email: session.email ?? "", state: "missing" }),
      }),
      404,
    );
  }

  // A family being deleted used to look entirely normal: every page rendered, every button
  // worked, nothing said the records were about to go. Say it once, on the family's own
  // page, and send other routes there rather than letting a parent act on a dying family.
  //
  // Two POSTs are the exception, because they are the ones that act on the notice itself:
  // the owner cancelling it and the other parent agreeing to it. Sending those to the
  // overview would make the two controls on that page the only ones that do nothing.
  if (family.deletion_state && family.deletion_state !== "active") {
    const closingControl = new RegExp(`^/f/${family.id}/(delete/cancel|delete/approve|custody/cosign)$`);
    if (c.req.path !== `/f/${family.id}` && !closingControl.test(c.req.path)) {
      return c.redirect(`/f/${family.id}`, 303);
    }
  }

  c.set("session", session);
  c.set("client", client);
  // The membership role is part of the family the routes receive: pages decide what to
  // offer from `family.role` (custody keys, update approval), and the row itself does not
  // carry it. Creating the object once here means a route can never forget to ask.
  c.set("family", { ...family, role: await familyRole(client, family.id, session.user_id) });

  // One count for the whole family, for the badge every family page shows in its header.
  // Asked here rather than by each route because the badge is part of the frame, and a
  // page that forgot would be a page where a child who is waiting is invisible — the
  // defect this number exists to remove. A failure renders the page without the badge:
  // a count is decoration, and decoration must not turn a working page into an error.
  try {
    c.set("pendingAsksCount", await pendingAsksCount(client, family.id));
  } catch {
    c.set("pendingAsksCount", 0);
  }

  await next();
}
