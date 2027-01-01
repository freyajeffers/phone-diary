// @ts-check
// Central HTTP failure responses: content-negotiated HTML recovery pages for browsers,
// and deliberately boring JSON payloads for API callers and JSON-only endpoints.

import { config } from "../env.js";
import { runWithLocale, t } from "../i18n/index.js";
import { LOCALE_COOKIE, negotiateLocale } from "../i18n/locale.js";
import { BodyTooLargeError } from "../lib/body.js";
import { escapeHtml } from "../lib/format.js";
import { NotBundleError, WrongPassphraseError } from "../lib/sneakernet.js";
import { safeReturnPath } from "../session.js";
import { errorPage, layout, notFoundPage, serverErrorPage } from "../views.js";
import { html } from "./page-frame.js";
import { getCookie } from "hono/cookie";
import { randomUUID } from "node:crypto";

/** Routes that always answer JSON even if a caller sends `Accept: text/html`. */
const JSON_ONLY_ROUTES = [
  /^\/health(?:\/|$)/,
  /^\/metrics(?:\/|$)/,
  /^\/attest(?:\/|$)/,
  /^\/auth\/session(?:\/|$)/,
  /^\/account\/passkeys\/(?:registration|step-up)(?:\/|$)/,
  /^\/f\/[^/]+\/devices\/[^/]+\/files(?:\/|$)/,
];

/**
 * Whether this request expects an HTML error page instead of JSON.
 *
 * Defaults to JSON unless the caller explicitly accepts `text/html`, does not request
 * `application/json` (or send `x-csrf`), and is not targeting a JSON-only endpoint.
 *
 * @param {any} c
 * @returns {boolean}
 */
export function wantsHtml(c) {
  if (c.req.header("x-csrf") !== undefined) return false;
  const path = c.req.path ?? "";
  if (JSON_ONLY_ROUTES.some((pattern) => pattern.test(path))) return false;
  const accept = String(c.req.header("accept") ?? "").toLowerCase();
  if (!accept) return false;
  let acceptsHtml = false;
  for (const entry of accept.split(",")) {
    const [rawType, ...params] = entry.split(";");
    const type = rawType.trim();
    if (!type) continue;
    let q = 1;
    for (const param of params) {
      const match = /^\s*q\s*=\s*([0-9.]+)\s*$/i.exec(param);
      if (!match) continue;
      const value = Number(match[1]);
      if (Number.isFinite(value)) q = value;
    }
    if (type === "application/json" && q > 0) return false;
    if (type === "text/html" && q > 0) acceptsHtml = true;
  }
  return acceptsHtml;
}

/**
 * Lightweight session-presence check for recovery navigation links.
 * Deliberately never queries the database or calls `loadSession`.
 *
 * @param {any} c
 * @returns {boolean}
 */
function hasSessionCookie(c) {
  try {
    return Boolean(c.get("session") || getCookie(c, config.cookieName));
  } catch {
    return false;
  }
}

/**
 * Resolve the locale for an error page, falling back to request negotiation when
 * middleware did not run or unwound before the error boundary.
 *
 * @param {any} c
 * @returns {string}
 */
function requestLocale(c) {
  try {
    return (
      c.get("locale") ||
      negotiateLocale({
        query: c.req.query("lang") ?? "",
        cookie: getCookie(c, LOCALE_COOKIE) ?? "",
        header: c.req.header("accept-language") ?? "",
      })
    );
  } catch {
    return "en";
  }
}

/**
 * A validated same-origin reload target for safe GET requests, or "" for mutations
 * and non-destination paths.
 *
 * @param {any} c
 * @returns {string}
 */
function safeRetryHref(c) {
  if (c.req.method !== "GET") return "";
  try {
    const target = new URL(c.req.url);
    return safeReturnPath(`${target.pathname}${target.search}`);
  } catch {
    return "";
  }
}

/**
 * Render an HTML error page inside the request's locale and layout frame, falling back
 * to a minimal static HTML page if rendering throws so an error boundary never recurses.
 *
 * @param {any} c
 * @param {400|404|413|500} status
 * @param {() => { title: string, body: string }} buildPage
 * @param {{ title: string, message: string }} fallback
 */
function renderHtmlError(c, status, buildPage, fallback) {
  try {
    return runWithLocale(requestLocale(c), () => {
      const { title, body } = buildPage();
      return html(c, layout({ title, body, noindex: true }), status);
    });
  } catch (renderErr) {
    console.error("portal error page render failed", renderErr);
    return c.html(
      `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><meta name="robots" content="noindex"><title>${escapeHtml(fallback.title)} · Phone Diary</title></head>` +
        `<body><main><h1>${escapeHtml(fallback.title)}</h1><p>${escapeHtml(fallback.message)}</p><p><a href="/">Portal home</a></p></main></body></html>`,
      status,
    );
  }
}

/** Return the public shape for an unmatched route without reflecting its path. */
export function notFoundHandler(c) {
  if (!wantsHtml(c)) {
    return c.json({ error: "not_found", message: "resource not found" }, 404);
  }
  const signedIn = hasSessionCookie(c);
  return renderHtmlError(
    c,
    404,
    () => ({
      title: t("pageError.notFoundTitle"),
      body: notFoundPage({ signedIn }),
    }),
    {
      title: "Page not found",
      message: "That page is not here.",
    },
  );
}

/**
 * One error boundary for every route. Full error objects go to the server log only;
 * clients receive a stable code/message (or a localized recovery page for browsers)
 * and a correlation id.
 */
export function errorHandler(err, c) {
  const requestId = c.get("requestId") || randomUUID();
  c.header("X-Request-Id", requestId);
  console.error(`portal error [${requestId}]`, err);

  let known = null;
  if (err instanceof BodyTooLargeError) {
    known = { status: /** @type {const} */ (413), code: "too_large", message: "request is too large" };
  } else if (err instanceof NotBundleError || err instanceof WrongPassphraseError) {
    known = { status: /** @type {const} */ (400), code: "invalid_bundle", message: "invalid request" };
  }

  if (!wantsHtml(c)) {
    if (known) {
      /** @type {Record<string, unknown>} */
      const body = { error: known.code, message: known.message, request_id: requestId };
      if (err instanceof BodyTooLargeError) body.limit_bytes = err.limitBytes;
      return c.json(body, known.status);
    }
    return c.json({ error: "internal", message: "internal server error", request_id: requestId }, 500);
  }

  const signedIn = hasSessionCookie(c);

  if (known) {
    const isTooLarge = known.status === 413;
    return renderHtmlError(
      c,
      known.status,
      () => {
        const heading = isTooLarge ? t("pageError.tooLargeHeading") : t("pageError.invalidBundleHeading");
        const message = isTooLarge
          ? t("pageError.tooLargeMessageRef", { requestId })
          : t("pageError.invalidBundleMessageRef", { requestId });
        return {
          title: heading,
          body: errorPage({
            heading,
            message,
            actionHref: "/",
            actionLabel: signedIn ? t("pageError.goToFamilies") : t("pageError.portalHome"),
            links: signedIn
              ? [{ href: "/account", label: t("pageError.account") }]
              : [{ href: "/sign-in", label: t("pageError.signIn") }],
          }),
        };
      },
      {
        title: isTooLarge ? "Request too large" : "Could not open bundle",
        message: isTooLarge
          ? `That request was too large to send. Reference ${requestId}.`
          : `That file could not be opened as a Phone Diary bundle. Reference ${requestId}.`,
      },
    );
  }

  const retryHref = safeRetryHref(c);
  return renderHtmlError(
    c,
    500,
    () => ({
      title: t("pageError.serverHeading"),
      body: serverErrorPage({ requestId, retryHref, signedIn }),
    }),
    {
      title: "Something went wrong",
      message: `The portal hit an unexpected error. Reference ${requestId}.`,
    },
  );
}
