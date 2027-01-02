// @ts-check
// Central HTTP failure responses: styled HTML recovery pages for browsers preferring
// text/html, and deliberately boring JSON payloads for API and non-HTML clients.

import { t } from "../i18n/index.js";
import { BodyTooLargeError } from "../lib/body.js";
import { NotBundleError, WrongPassphraseError } from "../lib/sneakernet.js";
import { readSessionCookie } from "../session.js";
import { layout, notFoundPage, serverErrorPage } from "../views.js";
import { html } from "./page-frame.js";
import { randomUUID } from "node:crypto";

/**
 * Decide whether the caller prefers an HTML error page over JSON.
 *
 * Missing `Accept` headers, wildcard media ranges, and `application/json` stay JSON so API
 * clients and curl scripts never receive markup unexpectedly.
 *
 * @param {any} c
 * @returns {boolean}
 */
function prefersHtml(c) {
  const accept = String(c.req.header("accept") ?? "");
  if (!accept) return false;

  let htmlQ = -1;
  let htmlOrder = Infinity;
  let jsonQ = -1;
  let jsonOrder = Infinity;

  const parts = accept.split(",");
  for (let i = 0; i < parts.length; i++) {
    const segments = parts[i].split(";").map((s) => s.trim()).filter(Boolean);
    if (segments.length === 0) continue;
    const type = segments[0].toLowerCase();
    let q = 1;
    for (let j = 1; j < segments.length; j++) {
      if (segments[j].toLowerCase().startsWith("q=")) {
        const parsed = Number.parseFloat(segments[j].slice(2));
        q = Number.isFinite(parsed) ? parsed : 0;
        break;
      }
    }
    if (q <= 0) continue;
    if (type === "text/html" && q > htmlQ) {
      htmlQ = q;
      htmlOrder = i;
    } else if ((type === "application/json" || type.endsWith("+json")) && q > jsonQ) {
      jsonQ = q;
      jsonOrder = i;
    }
  }

  if (htmlQ <= 0) return false;
  if (jsonQ <= 0) return true;
  if (htmlQ !== jsonQ) return htmlQ > jsonQ;
  return htmlOrder < jsonOrder;
}

/** Return the public shape for an unmatched route without reflecting its URL. */
export function notFoundHandler(c) {
  if (prefersHtml(c)) {
    const session = readSessionCookie(c.req.raw);
    return html(
      c,
      layout({
        title: t("pageError.notFoundTitle"),
        email: session?.email ?? "",
        body: notFoundPage({ signedIn: Boolean(session) }),
      }),
      404,
    );
  }
  return c.json({ error: "not_found", message: "resource not found" }, 404);
}

/**
 * One error boundary for every route. Full error objects go to the server log only;
 * clients receive a stable code/message and a correlation id.
 */
export function errorHandler(err, c) {
  const requestId = c.get("requestId") || randomUUID();
  c.header("X-Request-Id", requestId);
  console.error(`portal error [${requestId}]`, err);

  let known = null;
  if (err instanceof BodyTooLargeError) known = { status: 413, code: "too_large", message: "request is too large" };
  else if (err instanceof NotBundleError || err instanceof WrongPassphraseError) {
    known = { status: 400, code: "invalid_bundle", message: "invalid request" };
  }
  if (known) {
    /** @type {Record<string, unknown>} */
    const body = { error: known.code, message: known.message, request_id: requestId };
    if (err instanceof BodyTooLargeError) body.limit_bytes = err.limitBytes;
    return c.json(body, known.status);
  }

  if (prefersHtml(c)) {
    try {
      const requestUrl = new URL(c.req.url);
      const session = readSessionCookie(c.req.raw);
      return html(
        c,
        layout({
          title: t("pageError.serverHeading"),
          email: session?.email ?? "",
          body: serverErrorPage({
            requestId,
            retryHref: c.req.method === "GET" ? `${requestUrl.pathname}${requestUrl.search}` : "",
            signedIn: Boolean(session),
          }),
        }),
        500,
      );
    } catch (renderFailure) {
      console.error(`portal error [${requestId}]: failed to render HTML error page`, renderFailure);
    }
  }

  return c.json({ error: "internal", message: "internal server error", request_id: requestId }, 500);
}
