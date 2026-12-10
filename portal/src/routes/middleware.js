// @ts-check
// The request pipeline: headers, form bodies, theme, family guard.

import { config } from "../env.js";
import { securityHeaders } from "../lib/http-security.js";
import { logger, statusClass, uuidv7 } from "../lib/logging.js";
import { metrics } from "../lib/metrics.js";
import { getFamily, pendingAsksCount } from "../lib/queries.js";
import { runWithRequestId } from "../lib/request-context.js";
import { clientFor } from "../session.js";
import { familyUnavailablePage, layout } from "../views.js";
import { THEMES, html } from "./page-frame.js";
import { loadSession, signInRedirect } from "./session-cookie.js";
import { getCookie } from "hono/cookie";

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
 * @param {import("hono").Context} c
 * @param {() => Promise<void>} next
 */
export async function requestLogging(c, next) {
  const requestId = uuidv7();
  const started = process.hrtime.bigint();
  const elapsedMs = () => Number((process.hrtime.bigint() - started) / 1_000_000n);
  c.set("requestId", requestId);
  c.header("X-Request-Id", requestId);

  try {
    await runWithRequestId(requestId, next);
  } catch (error) {
    metrics.recordRequest({ route: c.req.routePath, status: 500, durationMs: elapsedMs() });
    logger.log({
      event: "request_error",
      request_id: requestId,
      method: c.req.method,
      route: c.req.routePath,
      // The message can hold a value a caller supplied; only the class is logged.
      error_class: error instanceof Error ? error.name : "Error",
      duration_ms: elapsedMs(),
    });
    throw error;
  }

  const durationMs = elapsedMs();
  metrics.recordRequest({ route: c.req.routePath, status: c.res.status, durationMs });
  // `session` means the request carried a session — a resolved one on a family route, or
  // the cookie everywhere else. It is deliberately not a claim that the request was
  // authorized: that is the route's decision, and a log line that called a revoked cookie
  // "authenticated" would be wrong in the one case an operator is reading it for.
  const hasSession = Boolean(c.get("session") || getCookie(c, config.cookieName));
  const principal = hasSession ? "session" : "anonymous";
  logger.log({
    event: "request",
    request_id: requestId,
    method: c.req.method,
    route: c.req.routePath,
    status: c.res.status,
    status_class: statusClass(c.res.status),
    duration_ms: durationMs,
    principal,
  });
}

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

// Parse urlencoded bodies for POSTs, without pulling in a body parser dependency.
export async function parseFormBody(c, next) {
  if (c.req.method === "POST") {
    const type = c.req.header("content-type") ?? "";
    if (type.includes("application/x-www-form-urlencoded")) {
      const text = await c.req.text();
      c.set("formBody", new URLSearchParams(text));
    }
  }
  await next();
}

// ---------------------------------------------------------------------------
// Authentication
// ---------------------------------------------------------------------------
export async function resolveTheme(c, next) {
  const chosen = getCookie(c, "pd_theme");
  c.set("theme", THEMES.has(chosen) ? chosen : "system");
  await next();
}

// ---------------------------------------------------------------------------
// Shared guard for /f/... routes
// ---------------------------------------------------------------------------
export async function familyGuard(c, next) {
  const session = await loadSession(c);
  if (!session) return signInRedirect(c);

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
    const closingControl = new RegExp(`^/f/${family.id}/(delete/cancel|delete/approve)$`);
    if (c.req.path !== `/f/${family.id}` && !closingControl.test(c.req.path)) {
      return c.redirect(`/f/${family.id}`, 303);
    }
  }

  c.set("session", session);
  c.set("client", client);
  c.set("family", family);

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
