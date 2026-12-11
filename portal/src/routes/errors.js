// @ts-check
// The 404 and 500 handlers.
//
// They are the only two places a request can end without a route having decided, so they
// are also the only two responses nobody is checking: an unmatched URL used to answer
// `404 Not Found` as plain text, and an uncaught throw fell through to the framework's
// default, which is a bare 500. Both now render a page — the same frame, the same
// security headers, a way back — and neither ever prints a stack trace or an internal
// message: the request id is what ties a parent's report to a log line.

import { config } from "../env.js";
import { BodyTooLargeError } from "../lib/body.js";
import { readSessionCookie } from "../session.js";
import { notFoundPage, serverErrorPage } from "../views.js";
import { familyLayout, html } from "./page-frame.js";
import { deleteCookie } from "hono/cookie";
import { randomUUID } from "node:crypto";

export function notFoundHandler(c) {
  // Decoding the cookie is local work and decides one thing: whether "sign in" or
  // "your families" is the sentence that is true for this browser. A 404 must not
  // become a database round-trip, so this deliberately does not load a session — a
  // stale cookie is handled by `/` itself, which refreshes or redirects.
  const session = readSessionCookie(c.req.raw);
  return html(
    c,
    familyLayout(c, {
      title: "Page not found",
      email: session?.email ?? "",
      body: notFoundPage({ signedIn: Boolean(session) }),
    }),
    404,
  );
}

export function errorHandler(err, c) {
  const message = String(err?.message ?? "");

  // A body over the cap is the caller's problem, and it has a status of its own: filing
  // it as a 500 would page an operator for a request the portal refused on purpose.
  if (err instanceof BodyTooLargeError) {
    return c.json({ error: "too_large", limit_bytes: err.limitBytes }, 413);
  }

  // A token this instance cannot verify means the cookie came from another
  // installation — two portals on one host share cookies because cookies ignore ports.
  // Sign the browser out and say so, rather than showing an unexplained 500 for a
  // session that will never work here.
  if (message.includes("PGRST301") || message.includes("No suitable key")) {
    deleteCookie(c, config.cookieName, { path: "/", secure: config.secureCookies });
    return c.redirect("/sign-in?notice=session-elsewhere", 303);
  }

  // A reference id makes a user-visible failure traceable to one log line,
  // which is the difference between a report someone can act on and "it broke".
  const requestId = randomUUID().slice(0, 8);
  console.error(`portal error [${requestId}]:`, err);
  const requestUrl = new URL(c.req.url);
  const session = readSessionCookie(c.req.raw);
  try {
    return html(
      c,
      familyLayout(c, {
        title: "Error",
        email: session?.email ?? "",
        body: serverErrorPage({
          requestId,
          // A form post has no page to retry: reloading would re-post it, which is the
          // double-submit this portal avoids everywhere else. A GET gets its own address back.
          retryHref: c.req.method === "GET" ? `${requestUrl.pathname}${requestUrl.search}` : "",
          signedIn: Boolean(session),
        }),
      }),
      500,
    );
  } catch (renderFailure) {
    // The error page itself failing must still answer, or the client hangs on a socket
    // whose handler threw twice. No HTML, no detail: only the reference id.
    console.error(`portal error [${requestId}]: the error page could not be rendered:`, renderFailure);
    return c.json({ error: "internal", request_id: requestId }, 500);
  }
}
