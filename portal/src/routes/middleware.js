// @ts-check
// The request pipeline: headers, form bodies, theme, family guard.

import { config } from "../env.js";
import { securityHeaders } from "../lib/http-security.js";
import { getFamily, pendingAsksCount } from "../lib/queries.js";
import { clientFor } from "../session.js";
import { familyUnavailablePage, layout } from "../views.js";
import { THEMES, html } from "./page-frame.js";
import { loadSession, signInRedirect } from "./session-cookie.js";
import { getCookie } from "hono/cookie";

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
