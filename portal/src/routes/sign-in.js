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
import { callbackErrorKey, magicLinkFailure } from "../lib/magic-link.js";
import { recordMailFailure, recordMailSuccess } from "../lib/mailHealth.js";
import { formErrorPath } from "../lib/portal-controls.js";
import { signInFlash } from "../lib/sign-in-flash.js";
import { readSessionCookie, signInWithPasswordDev } from "../session.js";
import { fragmentCallbackPage, layout, signInPage } from "../views.js";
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
  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    // Back to the form, not a 400 page: the token the next GET issues is the one the
    // retry needs, and a POST response that a reload repeats is a page to avoid.
    return c.redirect(formErrorPath("/sign-in"), 303);
  }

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
  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    return c.redirect(formErrorPath("/sign-in"), 303);
  }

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
 */
export async function getAuthCallback(c) {
  const code = String(c.req.query("code") ?? "");
  const tokenHash = String(c.req.query("token_hash") ?? "");
  const type = String(c.req.query("type") ?? "magiclink");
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

  const result = code ? await exchangeCode(code) : await verifyTokenHash(tokenHash, type);

  if (!result.session) {
    console.warn("portal: sign-in callback failed:", result.error ?? "");
    return c.redirect(`/sign-in?error=${callbackErrorKey(result.error) || "sign-in-failed"}`, 303);
  }

  await issueSessionCookie(c, result.session);
  // Back to the page that asked her to sign in, if it remembered one.
  return c.redirect(consumeReturnTo(c), 303);
}

/**
 * Turns browser-held tokens into our cookie. Used by passkey sign-in and by the
 * implicit-flow callback; both verify with getUser before anything is trusted.
 */
export async function postAuthSession(c) {
  if (String(c.req.header("x-csrf") ?? "") !== getCookie(c, config.csrfCookie)) {
    return c.json({ error: "csrf" }, 400);
  }

  let body;
  try {
    body = await c.req.json();
  } catch {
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
  if (String(c.req.header("x-csrf") ?? "") !== getCookie(c, config.csrfCookie)) {
    return c.json({ error: "csrf" }, 400);
  }
  return c.json({ access_token: session.access_token, refresh_token: session.refresh_token });
}
