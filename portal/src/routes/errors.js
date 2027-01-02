// @ts-check
// Central error-presentation boundary for every route and middleware guard.
//
// Full error objects go to the server log only; clients receive a stable code/message
// and correlation id — rendered as a themed, localized recovery page for browsers and
// structured JSON for API callers.

import { randomUUID } from "node:crypto";
import { getCookie } from "hono/cookie";

import { config } from "../env.js";
import { runWithLocale, t } from "../i18n/index.js";
import { LOCALE_COOKIE, negotiateLocale } from "../i18n/locale.js";
import { BodyTooLargeError } from "../lib/body.js";
import { escapeHtml } from "../lib/format.js";
import { NotBundleError, WrongPassphraseError } from "../lib/sneakernet.js";
import { safeReturnPath } from "../session.js";
import {
  badRequestPage,
  forbiddenPage,
  layout,
  notFoundPage,
  payloadTooLargePage,
  rateLimitedPage,
  serverErrorPage,
} from "../views.js";
import { THEMES, html } from "./page-frame.js";

/**
 * Routes whose contract is machine-readable JSON (or operator probes) rather than HTML.
 * Even if a caller sends an ambiguous Accept header, these routes never render HTML.
 */
const JSON_ONLY_ROUTES = [
  /^\/attest(?:\/challenge)?$/,
  /^\/health(?:\/detail)?$/,
  /^\/metrics$/,
  /^\/auth\/session$/,
  /^\/account\/passkeys\/(?:registration(?:\/verify)?|step-up)$/,
  /^\/f\/[^/]+\/custody\/keys\/challenge$/,
  /^\/f\/[^/]+\/audit\/verify-bundle$/,
];

/**
 * Structured error catalog mapping HTTP status categories to stable codes,
 * JSON messages, localized page titles, and HTML template names.
 */
export const ERROR_CATALOG = Object.freeze({
  badRequest: Object.freeze({
    status: /** @type {const} */ (400),
    code: "bad_request",
    message: "invalid request",
    titleKey: "pageError.badRequestTitle",
    template: /** @type {const} */ ("badRequest"),
  }),
  invalidBundle: Object.freeze({
    status: /** @type {const} */ (400),
    code: "invalid_bundle",
    message: "invalid request",
    titleKey: "pageError.badRequestTitle",
    template: /** @type {const} */ ("badRequest"),
    reason: /** @type {const} */ ("invalid_bundle"),
  }),
  forbidden: Object.freeze({
    status: /** @type {const} */ (403),
    code: "csrf",
    message: "request refused",
    titleKey: "pageError.forbiddenTitle",
    template: /** @type {const} */ ("forbidden"),
  }),
  notFound: Object.freeze({
    status: /** @type {const} */ (404),
    code: "not_found",
    message: "resource not found",
    titleKey: "pageError.notFoundTitle",
    template: /** @type {const} */ ("notFound"),
  }),
  payloadTooLarge: Object.freeze({
    status: /** @type {const} */ (413),
    code: "too_large",
    message: "request is too large",
    titleKey: "pageError.tooLargeTitle",
    template: /** @type {const} */ ("payloadTooLarge"),
  }),
  rateLimited: Object.freeze({
    status: /** @type {const} */ (429),
    code: "rate_limited",
    message: "too many requests",
    titleKey: "pageError.rateLimitedTitle",
    template: /** @type {const} */ ("rateLimited"),
  }),
  internal: Object.freeze({
    status: /** @type {const} */ (500),
    code: "internal",
    message: "internal server error",
    titleKey: "pageError.serverHeading",
    template: /** @type {const} */ ("serverError"),
  }),
});

/**
 * True when the path belongs to a JSON-only API or operator endpoint.
 * @param {string} path
 */
export function isJsonOnlyRoute(path) {
  return JSON_ONLY_ROUTES.some((pattern) => pattern.test(path));
}

/**
 * Whether the caller expects JSON back.
 *
 * The portal's own scripts set `x-csrf`; API endpoints are JSON-only by contract;
 * and explicit `Accept: application/json` takes precedence over HTML when HTML is
 * absent or listed later.
 *
 * @param {import("hono").Context} c
 */
export function wantsJson(c) {
  if (c.req.header("x-csrf") !== undefined) return true;
  if (isJsonOnlyRoute(c.req.path)) return true;
  const accept = (c.req.header("accept") ?? "").toLowerCase();
  if (!accept.includes("application/json")) return false;
  if (!accept.includes("text/html")) return true;
  return accept.indexOf("application/json") < accept.indexOf("text/html");
}

/**
 * Whether a global handler should render an HTML recovery page instead of JSON.
 * Callers without `Accept: text/html` (scripts, curl, JSON APIs) keep receiving JSON.
 *
 * @param {import("hono").Context} c
 */
export function wantsHtml(c) {
  if (wantsJson(c)) return false;
  const accept = (c.req.header("accept") ?? "").toLowerCase();
  return accept.includes("text/html");
}

/**
 * Detects PostgREST / JWT verification failures so HTML recovery prioritizes
 * signing in again rather than suggesting a broken session is still valid.
 *
 * @param {unknown} err
 */
export function isTokenVerificationError(err) {
  const text = err instanceof Error ? `${err.name} ${err.message}` : String(err ?? "");
  return /PGRST301|JWSError|JWSInvalidSignature|JWT expired|invalid jwt|no suitable key/i.test(text);
}

/**
 * Maps an uncaught error to a structured descriptor from `ERROR_CATALOG`.
 *
 * @param {unknown} err
 */
export function classifyError(err) {
  if (err instanceof BodyTooLargeError || (err instanceof Error && err.name === "BodyTooLargeError")) {
    const limitBytes = Number(/** @type {{ limitBytes?: number }} */ (err).limitBytes ?? 0);
    return { ...ERROR_CATALOG.payloadTooLarge, limitBytes };
  }
  if (err instanceof NotBundleError || err instanceof WrongPassphraseError) {
    return { ...ERROR_CATALOG.invalidBundle };
  }
  return {
    ...ERROR_CATALOG.internal,
    tokenFailure: isTokenVerificationError(err),
  };
}

/**
 * Resolves safe recovery targets from already-loaded request context without
 * touching the database.
 *
 * @param {import("hono").Context} c
 * @param {{ allowRetry?: boolean, tokenFailure?: boolean }} [opts]
 */
export function buildRecoveryContext(c, { allowRetry = false, tokenFailure = false } = {}) {
  let familyId = "";
  let familyHref = "";
  let deviceHref = "";
  let email = "";
  let signedIn = false;
  let pendingAsksCount = 0;
  let retryHref = "";

  try {
    const family = c.get("family");
    if (family && typeof family.id === "string") {
      const candidate = safeReturnPath(`/f/${family.id}`);
      if (candidate) {
        familyId = family.id;
        familyHref = candidate;
      }
    }
    if (familyId && familyHref) {
      const match = /^\/f\/([^/]+)\/devices\/([^/]+)(?:\/|$)/.exec(c.req.path);
      if (match && match[1] === familyId) {
        const candidateDevice = safeReturnPath(`/f/${familyId}/devices/${match[2]}`);
        if (candidateDevice) deviceHref = candidateDevice;
      }
    }
    const session = c.get("session");
    if (session) {
      signedIn = true;
      email = typeof session.email === "string" ? session.email : "";
    } else {
      signedIn = Boolean(getCookie(c, config.cookieName));
    }
    pendingAsksCount = Number(c.get("pendingAsksCount") ?? 0) || 0;
  } catch {
    // Fail closed with anonymous defaults if context or cookie parsing fails.
  }

  if (allowRetry && c.req.method === "GET" && !tokenFailure) {
    try {
      const url = new URL(c.req.url);
      retryHref = safeReturnPath(`${url.pathname}${url.search}`);
    } catch {
      retryHref = "";
    }
  }

  return { familyId, familyHref, deviceHref, email, signedIn, pendingAsksCount, retryHref };
}

/**
 * Safely resolves the request locale even when a middleware refusal happens
 * before `resolveLocale` has run.
 *
 * @param {import("hono").Context} c
 */
function resolveSafeLocale(c) {
  try {
    const existing = c.get("locale");
    if (typeof existing === "string" && existing) return existing;
    return negotiateLocale({
      query: c.req.query("lang") ?? "",
      cookie: getCookie(c, LOCALE_COOKIE) ?? "",
      header: c.req.header("accept-language") ?? "",
    });
  } catch {
    return "en";
  }
}

/**
 * Safely resolves the request theme even when a middleware refusal happens
 * before `resolveTheme` has run.
 *
 * @param {import("hono").Context} c
 */
function resolveSafeTheme(c) {
  try {
    const existing = c.get("theme");
    if (typeof existing === "string" && THEMES.has(existing)) return existing;
    const chosen = getCookie(c, "pd_theme");
    return THEMES.has(chosen) ? chosen : "system";
  } catch {
    return "system";
  }
}

/**
 * Static fail-closed HTML fallback used when locale/theme/layout rendering fails
 * or for pre-locale security refusals.
 *
 * @param {import("hono").Context} c
 * @param {400|403|404|413|421|429|500} status
 * @param {string} heading
 * @param {string} sentence
 * @param {{ href?: string, label?: string }} [link]
 */
export function staticRefusalHtml(
  c,
  status,
  heading,
  sentence,
  link = { href: "/", label: "Go to the start" },
) {
  return c.html(
    `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><title>${escapeHtml(heading)}</title></head>` +
      `<body><main><h1>${escapeHtml(heading)}</h1><p>${escapeHtml(sentence)}</p><p><a href="${escapeHtml(link.href ?? "/")}">${escapeHtml(link.label ?? "Go to the start")}</a></p></main></body></html>`,
    status,
  );
}

/**
 * Renders the unified HTML or JSON error response for any descriptor.
 *
 * @param {import("hono").Context} c
 * @param {{
 *   status: 400|403|404|413|429|500,
 *   code: string,
 *   message: string,
 *   titleKey: string,
 *   template: "badRequest"|"forbidden"|"notFound"|"payloadTooLarge"|"rateLimited"|"serverError",
 *   reason?: "invalid_bundle"|"bad_request"|"origin"|"token",
 *   limitBytes?: number,
 *   retryAfterSeconds?: number,
 *   tokenFailure?: boolean,
 * }} descriptor
 * @param {{
 *   preferHtml?: boolean,
 *   jsonBody?: Record<string, unknown>,
 *   fallbackHeading?: string,
 *   fallbackSentence?: string,
 *   fallbackLink?: { href: string, label: string },
 * }} [options]
 */
export function renderErrorResponse(c, descriptor, options = {}) {
  const requestId = c.get("requestId") || randomUUID();
  c.header("X-Request-Id", requestId);

  const asHtml = options.preferHtml ? !wantsJson(c) : wantsHtml(c);
  if (!asHtml) {
    if (options.jsonBody) {
      return c.json(options.jsonBody, descriptor.status);
    }
    /** @type {Record<string, unknown>} */
    const body = { error: descriptor.code, message: descriptor.message, request_id: requestId };
    if (descriptor.status === 413 && descriptor.limitBytes && descriptor.limitBytes > 0) {
      body.limit_bytes = descriptor.limitBytes;
    }
    return c.json(body, descriptor.status);
  }

  try {
    const locale = resolveSafeLocale(c);
    const theme = resolveSafeTheme(c);
    c.set("theme", theme);
    c.header("Content-Language", locale);
    c.header("Vary", "Accept-Language, Cookie");

    const recovery = buildRecoveryContext(c, {
      allowRetry: descriptor.status === 500,
      tokenFailure: Boolean(descriptor.tokenFailure),
    });

    const document = runWithLocale(locale, () => {
      let body = "";
      switch (descriptor.template) {
        case "badRequest":
          body = badRequestPage({
            reason: descriptor.reason === "invalid_bundle" ? "invalid_bundle" : "bad_request",
            requestId,
            signedIn: recovery.signedIn,
            familyHref: recovery.familyHref,
            deviceHref: recovery.deviceHref,
          });
          break;
        case "payloadTooLarge":
          body = payloadTooLargePage({
            limitBytes: descriptor.limitBytes ?? 0,
            requestId,
            signedIn: recovery.signedIn,
            familyHref: recovery.familyHref,
            deviceHref: recovery.deviceHref,
          });
          break;
        case "forbidden":
          body = forbiddenPage({
            reason: descriptor.reason === "origin" ? "origin" : "token",
            requestId,
            signedIn: recovery.signedIn,
            familyHref: recovery.familyHref,
          });
          break;
        case "notFound":
          body = notFoundPage({
            signedIn: recovery.signedIn,
            familyHref: recovery.familyHref,
            requestId,
          });
          break;
        case "rateLimited":
          body = rateLimitedPage({
            retryAfterSeconds: descriptor.retryAfterSeconds ?? 60,
            requestId,
          });
          break;
        case "serverError":
        default:
          body = serverErrorPage({
            requestId,
            retryHref: recovery.retryHref,
            signedIn: recovery.signedIn,
            familyHref: recovery.familyHref,
            tokenFailure: Boolean(descriptor.tokenFailure),
          });
          break;
      }

      return layout({
        title: t(descriptor.titleKey),
        body,
        email: recovery.email,
        familyId: recovery.familyId,
        pendingAsksCount: recovery.pendingAsksCount,
      });
    });

    return html(c, document, descriptor.status);
  } catch {
    return staticRefusalHtml(
      c,
      descriptor.status,
      options.fallbackHeading ?? "Request refused",
      options.fallbackSentence ?? "Something went wrong.",
      options.fallbackLink,
    );
  }
}

/** Return the public shape for an unmatched route without reflecting its URL. */
export function notFoundHandler(c) {
  return renderErrorResponse(c, ERROR_CATALOG.notFound, {
    fallbackHeading: "Page not found",
    fallbackSentence: "That page is not here.",
  });
}

/**
 * One error boundary for every route. Full error objects go to the server log only;
 * clients receive a stable code/message and a correlation id.
 */
export function errorHandler(err, c) {
  const requestId = c.get("requestId") || randomUUID();
  c.set("requestId", requestId);
  c.header("X-Request-Id", requestId);
  console.error(`portal error [${requestId}]`, err);

  const descriptor = classifyError(err);
  return renderErrorResponse(c, descriptor, {
    fallbackHeading: "Something went wrong",
    fallbackSentence: "The portal hit an unexpected error.",
  });
}
