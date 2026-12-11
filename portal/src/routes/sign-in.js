// @ts-check
// Every way in: magic link, Google, passkey, development password.

import {
  exchangeCode,
  googleAuthorizeUrl,
  publicBaseUrl,
  startMagicLink,
  userFromAccessToken,
  verifyTokenHash,
} from "../auth.js";
import { config } from "../env.js";
import { MAX_JSON_BYTES, readBodyLimited } from "../lib/body.js";
import {
  callbackErrorKey,
  magicLinkFailure,
  magicLinkTokenShape,
  magicLinkType,
} from "../lib/magic-link.js";
import { recordMailFailure, recordMailSuccess } from "../lib/mailHealth.js";
import { signInFlash } from "../lib/sign-in-flash.js";
import { readSessionCookie, signInWithPasswordDev } from "../session.js";
import { fragmentCallbackPage, layout, magicLinkPage, signInPage } from "../views.js";
import { formValue } from "./form-values.js";
import { html } from "./page-frame.js";
import {
  consumeReturnTo,
  emailSignInOffered,
  ensureCsrf,
  issueSessionCookie,
} from "./session-cookie.js";
import { deleteCookie, getCookie } from "hono/cookie";

export function getSignIn(c) {
  const csrf = ensureCsrf(c);
  // A session ended by the server (revoked, idle, expired) leaves its reason in a
  // two-minute cookie; the sentence is written in `sign-in-flash.js` rather than in a
  // redirect parameter, so the page cannot be made to say anything by editing the URL.
  const signedOutReason = getCookie(c, "pd_signed_out") ?? "";
  if (signedOutReason) deleteCookie(c, "pd_signed_out", { path: "/" });

  // Both query keys are looked up in a static allowlist and an unknown one says nothing.
  // They are URL text: reflecting them would let a link someone else wrote put a sentence
  // of their choosing on the real sign-in page, and the provider's own error text
  // ("Email link is invalid or has expired") came through the same door.
  const flash = signInFlash({
    notice: String(c.req.query("notice") ?? ""),
    error: String(c.req.query("error") ?? ""),
    signedOut: signedOutReason,
  });

  return html(
    c,
    layout({
      title: "Sign in",
      body: signInPage({
        csrf,
        error: flash.error,
        notice: flash.notice,
        passwordLogin: config.devPasswordLogin,
        emailSignIn: emailSignInOffered(),
      }),
    }),
  );
}

/**
 * Magic link. The response is deliberately identical whether or not the address
 * has an account: telling an anonymous visitor "no such user" turns this page into
 * a way to enumerate a family's parents.
 */
export async function postMagicLink(c) {
  const csrf = ensureCsrf(c);

  if (!emailSignInOffered()) {
    // The route stays reachable so an old tab gets a sentence rather than a dead form.
    return html(
      c,
      layout({
        title: "Sign in",
        body: signInPage({
          csrf,
          emailSignIn: false,
          error: "This portal cannot send sign-in email yet. Use Continue with Google.",
        }),
      }),
      503,
    );
  }

  const email = String(formValue(c, "email")).trim();
  if (!email.includes("@")) {
    return html(c, layout({ title: "Sign in", body: signInPage({ csrf, error: "That does not look like an email address." }) }), 400);
  }

  const redirectTo = `${publicBaseUrl(c.req.raw)}/auth/callback`;
  const result = await startMagicLink(email, redirectTo);

  // A provider failure is worth surfacing (SMTP down is the common one); whether the
  // account exists is not.
  //
  // A rate limit is not a bad gateway. The hosted project's built-in SMTP allows only a
  // couple of messages an hour, and the old mapping turned that into a 502 — so
  // Cloudflare showed "Bad gateway" and the parent concluded the site was down. It is a
  // 429 with a sentence, and the sentence names the path that has no email in it.
  const failure = result.error ? magicLinkFailure(result.error) : null;
  const message = failure?.message ?? "";

  // Remember the verdict so the page itself stops offering the form: a parent should not
  // have to discover the mailer is broken by trying twice.
  if (failure?.status === 429) recordMailFailure();
  else if (!result.error) recordMailSuccess();

  return html(
    c,
    layout({
      title: "Sign in",
      body: signInPage({
        csrf,
        error: message,
        notice: result.error ? "" : "Check your email. The link signs you in on this device.",
      }),
    }),
    failure ? failure.status : 200,
  );
}

/**
 * Development-only password sign-in. Absent by default: the route does not exist
 * unless PORTAL_DEV_PASSWORD_LOGIN=1, so production has no password endpoint to
 * defend rather than one that is merely hidden.
 */
export async function postSignIn(c) {
  if (!config.devPasswordLogin) return c.notFound();

  const csrf = ensureCsrf(c);

  const email = String(formValue(c, "email")).trim();
  const password = String(formValue(c, "password"));
  const result = await signInWithPasswordDev(email, password);
  if (!result.session) {
    return html(c, layout({ title: "Sign in", body: signInPage({ csrf, passwordLogin: true, error: result.error ?? "Sign-in failed" }) }), 401);
  }

  await issueSessionCookie(c, result.session);
  return c.redirect(consumeReturnTo(c), 303);
}

export async function getAuthGoogle(c) {
  const redirectTo = `${publicBaseUrl(c.req.raw)}/auth/callback`;
  const result = await googleAuthorizeUrl(redirectTo);
  if (!result.url) {
    return html(
      c,
      layout({ title: "Sign in", body: signInPage({ csrf: ensureCsrf(c), error: `Google sign-in is not configured: ${result.error}` }) }),
      502,
    );
  }
  return c.redirect(result.url, 303);
}

/**
 * Both magic links and OAuth land here. A magic link carries a token hash (it is
 * opened in whatever browser read the mail); OAuth carries a PKCE code.
 *
 * The two are not the same request and are not handled the same way. A `code` was minted
 * for this browser and is bound to a verifier this portal holds (that binding is Wave
 * S0-3A2's work), so it is exchanged here. A `token_hash` came through a mailbox: it is a
 * bearer value that any mail client, link scanner or chat preview could fetch before the
 * parent does, and a GET that spends it signs in whoever fetched first. So a token link
 * gets a page and a button — `postAuthCallback` below is the request that spends it.
 */
export async function getAuthCallback(c) {
  const code = String(c.req.query("code") ?? "");
  const tokenHash = String(c.req.query("token_hash") ?? "");
  const type = magicLinkType(c.req.query("type"));
  const errorDescription = String(c.req.query("error_description") ?? c.req.query("error") ?? "");

  // The provider's sentence is logged, not forwarded: it is written for developers and it
  // can carry whatever the provider decided to include. The sign-in page is given a key
  // and reads the sentence it already owns.
  if (errorDescription) {
    console.warn("portal: sign-in callback refused:", errorDescription);
    return c.redirect(`/sign-in?error=${callbackErrorKey(errorDescription)}`, 303);
  }

  if (!code && !tokenHash) {
    // Implicit flow: the tokens are in the fragment, so hand the page to the
    // browser to post them back for verification.
    return html(
      c,
      layout({ title: "Signing in", body: fragmentCallbackPage({ csrf: ensureCsrf(c) }) }),
    );
  }

  if (!code) {
    return html(
      c,
      layout({
        title: "Finish signing in",
        body: magicLinkPage({ csrf: ensureCsrf(c), tokenHash, type: type || "magiclink" }),
      }),
    );
  }

  const result = await exchangeCode(code);

  if (!result.session) {
    console.warn("portal: sign-in callback failed:", result.error ?? "");
    return c.redirect(`/sign-in?error=${callbackErrorKey(result.error) || "sign-in-failed"}`, 303);
  }

  await issueSessionCookie(c, result.session);
  // Back to the page that asked her to sign in, if it remembered one.
  return c.redirect(consumeReturnTo(c), 303);
}

/**
 * The button on the magic-link page.
 *
 * This is the request that spends a token, and it is the reason the link in the email is
 * harmless on its own: the token is not read from the URL, so it cannot be replayed by
 * opening an address, only by posting a form this portal rendered to this browser. The
 * central CSRF guard covers the POST, so a hostile page cannot submit the form either —
 * which is what stops login CSRF (signing a parent into an account somebody else owns).
 *
 * Nothing about the outcome is rendered: every branch redirects, so a reload re-posts
 * nothing and a spent token is spent once.
 *
 * @param {any} c
 */
export async function postAuthCallback(c) {
  const tokenHash = String(formValue(c, "token_hash") ?? "").trim();
  const type = magicLinkType(formValue(c, "type"));

  if (!type || !magicLinkTokenShape(tokenHash)) {
    return c.redirect("/sign-in?error=link-invalid", 303);
  }

  const result = await verifyTokenHash(tokenHash, type);

  if (!result.session) {
    console.warn("portal: sign-in callback failed:", result.error ?? "");
    return c.redirect(`/sign-in?error=${callbackErrorKey(result.error) || "sign-in-failed"}`, 303);
  }

  await issueSessionCookie(c, result.session);
  return c.redirect(consumeReturnTo(c), 303);
}

/**
 * Turns browser-held tokens into our cookie. Used by passkey sign-in and by the
 * implicit-flow callback; both verify with getUser before anything is trusted.
 */
export async function postAuthSession(c) {
  // Two tokens and nothing else: 64 KiB is generous, and it is a ceiling rather than a
  // hope. `c.req.json()` buffers whatever it is handed, so a caller could otherwise make
  // this route allocate as much as it liked before the first field was read.
  let body;
  try {
    body = JSON.parse((await readBodyLimited(c.req.raw, MAX_JSON_BYTES)).toString("utf8"));
  } catch (error) {
    if (error instanceof Error && error.name === "BodyTooLargeError") throw error;
    return c.json({ error: "invalid body" }, 400);
  }

  const accessToken = String(body?.access_token ?? "");
  const refreshToken = String(body?.refresh_token ?? "");
  if (!accessToken || !refreshToken) return c.json({ error: "tokens required" }, 400);

  const verified = await userFromAccessToken(accessToken);
  if (!verified.user) return c.json({ error: verified.error }, 401);

  const session = {
    access_token: accessToken,
    refresh_token: refreshToken,
    expires_at: Math.floor(Date.now() / 1000) + 3600,
    user: { id: verified.user.id, email: verified.user.email },
  };
  try {
    await issueSessionCookie(c, session);
  } catch (error) {
    return c.json({ error: String(error?.message ?? error) }, 503);
  }
  // The page navigates after this, so it needs the same destination the server-rendered
  // callback would have used. `consumeReturnTo` is the only source, and it only ever
  // returns a same-origin path.
  return c.json({ ok: true, next: consumeReturnTo(c) });
}

/** The signed-in session, handed to the browser only to register a new passkey. */
export function getAuthSessionToken(c) {
  const session = readSessionCookie(c.req.raw);
  if (!session?.access_token) return c.json({ error: "unauthenticated" }, 401);
  return c.json({ access_token: session.access_token, refresh_token: session.refresh_token });
}
