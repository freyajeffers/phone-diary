// @ts-check
// Account, passkeys, sessions, sign-out, and the two browser scripts.

import { config } from "../env.js";
import { loadPasskeys } from "../lib/passkeys.js";
import { startPasskeyRegistration, verifyPasskeyRegistration } from "../lib/passkey-ceremony.js";
import { MAX_JSON_BYTES, readBodyLimited } from "../lib/body.js";
import { formErrorPath, sessionId } from "../lib/portal-controls.js";
import { clientFor, endPortalSession, readSessionCookie } from "../session.js";
import { publicBaseUrl } from "../auth.js";
import { passkeyRelyingParty } from "../lib/passkey-ceremony.js";
import {
  accountPage,
  formErrorSentence,
  layout,
  passkeysPage,
  sessionsPage,
  signOutPage,
} from "../views.js";
import { html } from "./page-frame.js";
import { ensureCsrf, loadSession, signInRedirect } from "./session-cookie.js";
import { deleteCookie } from "hono/cookie";

export async function getAccountSessions(c) {
  const session = await loadSession(c);
  if (!session) return signInRedirect(c);
  const client = clientFor(session);
  let sessionRows = [];
  let sessionsUnavailable = false;
  try {
    const { data, error } = await client.rpc("rpc_portal_sessions_v1");
    sessionsUnavailable = Boolean(error);
    sessionRows = data?.sessions ?? [];
  } catch (error) {
    console.error("portal: session list failed:", String(error));
    sessionsUnavailable = true;
  }
  return html(
    c,
    layout({
      title: "Where you are signed in",
      email: session.email,
      current: "sessions",
      body: sessionsPage({
        csrf: ensureCsrf(c),
        sessions: sessionRows,
        unavailable: sessionsUnavailable,
        error: formErrorSentence(c.req.query("error")),
        // A key, never a sentence: the words live in one allowlist in views.js, and a
        // URL is something anyone can write.
        notice: c.req.query("notice") ?? "",
        email: session.email,
        currentSessionId: session.sid,
        currentUserAgent: c.req.header("user-agent") ?? "",
      }),
    }),
  );
}

export async function postSessionsEndAll(c) {
  const session = await loadSession(c);
  if (!session) return signInRedirect(c);
  await clientFor(session).rpc("rpc_portal_session_end_all_v1").catch(() => {});
  deleteCookie(c, config.cookieName, { path: "/", secure: config.secureCookies });
  return c.redirect("/sign-in?notice=signed-out-everywhere", 303);
}

/**
 * End every browser but this one.
 *
 * "Sign out everywhere" costs the browser the parent is reading the list in, so the action
 * they actually want when a laptop is left at work — end that, keep this — had no button:
 * keeping the session meant ending rows one at a time and guessing which browser was
 * which. The RPC takes this request's own session id as the one to keep, so the safe bulk
 * action cannot name a row that is not the caller's.
 */
export async function postSessionsEndOthers(c) {
  const session = await loadSession(c);
  if (!session) return signInRedirect(c);
  // Without a session id there is no "this one" to keep, and passing null would turn the
  // safe action into "sign out everywhere". A cookie that predates portal_sessions is
  // upgraded by loadSession, so this is a damaged-session branch, not the ordinary one.
  if (!session.sid) return c.redirect(formErrorPath("/account/sessions", "session-missing"), 303);

  const { data, error } = await clientFor(session).rpc("rpc_portal_session_end_others_v1", {
    p_session: session.sid,
  });
  if (error) {
    console.error("portal: end other sessions failed:", error.message, "sid=", session.sid);
    return c.redirect(formErrorPath("/account/sessions", "session-others-failed"), 303);
  }
  // The RPC reports how many rows it ended, so a stale page that has nothing left to end
  // says so instead of claiming to have signed out browsers that were already gone.
  const ended = Number(data?.ended ?? 0);
  return c.redirect(`/account/sessions?notice=${ended > 0 ? "sessions-ended" : "sessions-none"}`, 303);
}

/**
 * End one browser, from the list that names it.
 *
 * Before the row's own form existed, "sign out everywhere" was the only way to end a
 * session the parent could see and no longer control — a laptop left at work, a tablet a
 * child borrowed — so the safe action cost every browser including the one she was using.
 * The row's own form ends that one session and leaves the rest alone.
 *
 * The id is checked against the uuid shape before the RPC (a bad one would be a Postgres
 * cast error, not a refusal), and the browser this request is using has no form of its
 * own: a hand-made POST for it lands on the sign-out form, which revokes the row, the
 * tokens and the cookie in the order that matters rather than half of them.
 */
export async function postSessionEnd(c) {
  const session = await loadSession(c);
  if (!session) return signInRedirect(c);
  const id = sessionId(c.req.param("id"));
  if (!id) return c.redirect(formErrorPath("/account/sessions", "session-missing"), 303);
  if (id === session.sid) return c.redirect("/sign-out", 303);

  const { error } = await clientFor(session).rpc("rpc_portal_session_end_v1", { p_session: id });
  if (error) {
    console.error("portal: end session failed:", error.message, "sid=", id);
    return c.redirect(formErrorPath("/account/sessions", "session-failed"), 303);
  }
  return c.redirect("/account/sessions?notice=session-ended", 303);
}

// ---------------------------------------------------------------------------
// Account: which ways in this person has, and adding the missing one
// ---------------------------------------------------------------------------

export async function getAccount(c) {
  const session = await loadSession(c);
  if (!session) return signInRedirect(c);

  const client = clientFor(session);
  const { data } = await client.auth.getUser();
  const identities = data?.user?.identities ?? [];
  const providers = identities.map((i) => i.provider);

  let passkeys = 0;
  try {
    passkeys = (await client.auth.listPasskeys())?.data?.length ?? 0;
  } catch {
    passkeys = 0;
  }

  return html(
    c,
    layout({
      title: "Your account",
      email: session.email,
      current: "account",
      body: accountPage({
        email: session.email ?? "",
        providers,
        // An email identity is what makes a magic link work for this account; a Google
        // account has an address but not necessarily this credential.
        hasEmailIdentity: providers.includes("email"),
        passkeys,
        // Not "check your inbox": GoTrue accepts this call and, when the address is already
        // on the account, sends nothing — and the hosted mailer cannot send at all.
        notice:
          c.req.query("notice") === "email-sent"
            ? "Requested. If a confirmation message arrives, click its link to finish."
            : "",
        // The browser holding this request: /account is where a parent checks that the
        // machine in front of her is the one signed in.
        currentUserAgent: c.req.header("user-agent") ?? "",
      }),
    }),
  );
}

export async function getAccountPasskeys(c) {
  const session = await loadSession(c);
  if (!session) return signInRedirect(c);

  const client = clientFor(session);
  const { passkeys, unavailable } = await loadPasskeys(client, session);
  return html(
    c,
    layout({
      title: "Your account",
      email: session.email,
      current: "passkeys",
      body: passkeysPage({ csrf: ensureCsrf(c), email: session.email, passkeys, unavailable }),
    }),
  );
}

// ---------------------------------------------------------------------------
// Passkey registration, as a server-side proxy (R9-PT-05)
// ---------------------------------------------------------------------------
// These two routes are what `GET /auth/session/token` used to be for. The page needed a
// signed-in session to start a WebAuthn ceremony, and the only way it had of getting one was
// to ask the server for the account's own tokens — which put a bearer credential for the
// entire account into page memory. The ceremony still has to run in the browser (WebAuthn is
// a browser API), but the *session* stays here: the page gets a challenge and posts back an
// attestation, and this server forwards both to GoTrue with the token from the sealed cookie.

/**
 * Starts a registration ceremony for the signed-in account.
 *
 * @param {any} c
 */
export async function postPasskeyRegistrationOptions(c) {
  const session = await loadSession(c);
  if (!session) return c.json({ error: "unauthenticated" }, 401);

  const started = await startPasskeyRegistration(session.access_token);
  if (started.error) {
    console.warn("portal: passkey options failed:", started.error);
    return c.json({ error: started.error }, 502);
  }
  // The relying party is this deployment's own name and origin, echoed so the page's
  // ceremony is attempted with the values GoTrue will verify against. A mismatch here is a
  // broken deployment, not a request the caller can influence.
  const rp = passkeyRelyingParty(publicBaseUrl(c.req.raw));
  return c.json({ challenge_id: started.challengeId, options: started.options, rp });
}

/**
 * Finishes a registration ceremony with the browser's attestation.
 *
 * @param {any} c
 */
export async function postPasskeyRegistrationVerify(c) {
  const session = await loadSession(c);
  if (!session) return c.json({ error: "unauthenticated" }, 401);

  let body;
  try {
    body = JSON.parse((await readBodyLimited(c.req.raw, MAX_JSON_BYTES)).toString("utf8"));
  } catch (error) {
    if (error instanceof Error && error.name === "BodyTooLargeError") throw error;
    return c.json({ error: "invalid body" }, 400);
  }

  const verified = await verifyPasskeyRegistration(session.access_token, {
    challengeId: body?.challenge_id,
    credential: body?.credential,
  });
  if (verified.error) {
    console.warn("portal: passkey verify failed:", verified.error);
    const status = verified.error === "passkey_response_invalid" ? 400 : 502;
    return c.json({ error: verified.error }, status);
  }
  return c.json({ ok: true });
}

/**
 * Signing out is a POST, and a GET only asks.
 *
 * It used to end the session on a GET, which meant a browser prefetcher, a link
 * scanner, a bookmark sync, or any page able to include an `<img src="/sign-out">` could
 * sign a parent out with no click. A GET now renders a confirmation carrying the
 * double-submit token; nothing is revoked until the button is pressed.
 *
 * Deliberately reads the cookie instead of loadSession(): a parent reaching for sign-out
 * is often on a stale session, and this route must work when Supabase does not.
 */
export function getSignOut(c) {
  const session = readSessionCookie(c.req.raw);
  if (!session) return signInRedirect(c);
  // `?error=session` is where the central CSRF guard sends a stale sign-out form. The
  // sentence matters here more than anywhere else: a parent who pressed "sign out" and was
  // still signed in has to be told that nothing happened, or she closes the laptop believing
  // the opposite.
  const expired = c.req.query("error") === "session";
  return html(
    c,
    layout({
      title: "Sign out",
      email: session.email,
      body: signOutPage({
        csrf: ensureCsrf(c),
        email: session.email ?? "",
        ...(expired
          ? { error: "That form had expired, so nothing was signed out. The button below will work." }
          : {}),
      }),
    }),
  );
}

export async function postSignOut(c) {
  const session = readSessionCookie(c.req.raw);

  // The row first, then the tokens, then the cookie: if any later step fails the
  // session is already dead server-side, which is the direction that matters.
  if (session) await endPortalSession(session).catch(() => {});
  // Revoke server-side when we can, then drop the cookie regardless.
  //
  // `scope=global` rather than the default `local`: a parent pressing "sign out" on a
  // borrowed laptop is asking about every device, and the local scope leaves the refresh
  // tokens minted on her own phone alive. GoTrue revokes the whole token family for the
  // account, which is also what makes a copied cookie worthless afterwards.
  if (session?.access_token) {
    await fetch(`${config.supabaseUrl}/auth/v1/logout?scope=global`, {
      method: "POST",
      headers: { apikey: config.anonKey, Authorization: `Bearer ${session.access_token}` },
      // A sign-out that hangs is a browser that sits on a spinner after the parent has
      // already closed the tab; the cookie goes either way.
      signal: AbortSignal.timeout(5000),
    }).catch(() => {});
  }
  deleteCookie(c, config.cookieName, { path: "/", secure: config.secureCookies });
  return c.redirect("/sign-in?notice=signed-out", 303);
}
