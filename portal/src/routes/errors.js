// @ts-check
// The 404 and 500 handlers.

import { config } from "../env.js";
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
  // A token this instance cannot verify means the cookie came from another
  // installation — two portals on one host share cookies because cookies ignore ports.
  // Sign the browser out and say so, rather than showing an unexplained 500 for a
  // session that will never work here.
  const message = String(err?.message ?? "");
  if (message.includes("PGRST301") || message.includes("No suitable key")) {
    deleteCookie(c, config.cookieName, { path: "/" });
    return c.redirect("/sign-in?notice=session-elsewhere", 303);
  }

  // A reference id makes a user-visible failure traceable to one log line,
  // which is the difference between a report someone can act on and "it broke".
  const requestId = crypto.randomUUID().slice(0, 8);
  console.error(`portal error [${requestId}]:`, err);
  const requestUrl = new URL(c.req.url);
  const session = readSessionCookie(c.req.raw);
  return html(
    c,
    familyLayout(c, {
      title: "Error",
      email: session?.email ?? "",
      body: serverErrorPage({
        requestId,
        retryHref: c.req.method === "GET" ? `${requestUrl.pathname}${requestUrl.search}` : "",
        signedIn: Boolean(session),
      }),
    }),
    500,
  );
}
