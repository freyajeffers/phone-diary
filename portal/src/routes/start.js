// @ts-check
// First run: create a family, join one, or accept an invite.

import { config } from "../env.js";
import { formErrorPath, inviteToken } from "../lib/portal-controls.js";
import { listFamilies } from "../lib/queries.js";
import { clientFor } from "../session.js";
import { errorPage, formErrorSentence, joinPage, layout, startPage } from "../views.js";
import { formValue } from "./form-values.js";
import { html } from "./page-frame.js";
import { ensureCsrf, loadSession, signInRedirect } from "./session-cookie.js";
import { deleteCookie, getCookie, setCookie } from "hono/cookie";

// ---------------------------------------------------------------------------
// First run: start a family, or join one
//
// The backend has always had rpc_create_family_v1 / rpc_accept_invite_v1; nothing
// called them. A signed-in account with no family was told to "create one from the
// app" — the app is on the child's phone — and offered no control at all. These two
// routes are that missing door, with the choice stated plainly rather than inferred.
// ---------------------------------------------------------------------------

/** Turns an invite failure into a sentence a parent can act on. */
export function inviteErrorSentence(error) {
  const code = String(error?.code ?? "");
  const message = String(error?.message ?? "");
  if (code === "PT410" || message === "EXPIRED") {
    return "That invite has expired. Ask for a fresh one — they last seven days.";
  }
  if (code === "PT409" || message === "CONFLICT_STATE") {
    return "That invite has already been used, or you are already in that family.";
  }
  if (code === "PT404" || message === "NOT_FOUND") {
    return "That invite was not recognised. Check you pasted all of it, and ask for a new link if it still fails.";
  }
  return "That invite could not be accepted. Ask for a new link.";
}

// The sentences a redirect can carry (`?error=` and `?notice=`) live in views.js:
// `index.js` starts a server at import time, so anything a test needs to read has to be
// in a module that can be imported.

export async function getStart(c) {
  const session = await loadSession(c);
  if (!session) return signInRedirect(c);

  const client = clientFor(session);
  const families = await listFamilies(client);
  if (families.length === 1) return c.redirect(`/f/${families[0].id}`, 303);
  if (families.length > 1) return c.redirect("/", 303);

  // A clicked invite link parks its token here until the new parent signs in.
  const pendingToken = getCookie(c, "pd_invite") ?? "";

  return html(
    c,
    layout({
      title: "Set up Phone Diary",
      email: session.email,
      body: startPage({
        csrf: ensureCsrf(c),
        pendingToken,
        error: formErrorSentence(c.req.query("error")),
      }),
    }),
  );
}

export async function postStartFamily(c) {
  const session = await loadSession(c);
  if (!session) return signInRedirect(c);
  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    // A stale tab, not an attack: send it back to the form it was working in, with a
    // sentence, instead of a 400 page the browser will re-post on reload.
    return c.redirect(formErrorPath("/start"), 303);
  }

  const name = formValue(c, "name").trim();
  const { data, error } = await clientFor(session).rpc("rpc_create_family_v1", { p_name: name });
  if (error) {
    return html(
      c,
      layout({
        title: "Set up Phone Diary",
        email: session.email,
        body: startPage({
          csrf: ensureCsrf(c),
          error: "Give your household a name of 1 to 80 characters.",
        }),
      }),
      400,
    );
  }

  // created:false means this was a double submit; the redirect is the same either way,
  // which is the point — a second tap must not look like an error.
  return c.redirect(`/f/${data.family_id}?notice=${data.created ? "family-created" : "family-exists"}`, 303);
}

export async function postStartJoin(c) {
  const session = await loadSession(c);
  if (!session) return signInRedirect(c);
  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    return c.redirect(formErrorPath("/start"), 303);
  }

  // A pasted link is the common case; take the token off the end of it. An invite link
  // itself is also the only thing a parent can be handed, so a value that is not a token
  // is refused here rather than sent to the backend to fail obscurely.
  const raw = formValue(c, "token").trim();
  const token = inviteToken(raw);
  const client = clientFor(session);
  const { data, error } = token
    ? await client.rpc("rpc_accept_invite_v1", { p_token: token })
    : { data: null, error: { code: "PT404", message: "NOT_FOUND" } };

  if (error) {
    // An account with a family of its own never sees /start again, so its failure has to
    // be shown on the page it came from — otherwise the invite is refused by a page it
    // was never on.
    const families = await listFamilies(client);
    const message = inviteErrorSentence(error);
    const body = families.length > 0
      ? joinPage({ csrf: ensureCsrf(c), token: raw, email: session.email ?? "", error: message })
      : startPage({ csrf: ensureCsrf(c), error: message, pendingToken: raw });
    return html(
      c,
      layout({
        title: families.length > 0 ? "Join a family" : "Set up Phone Diary",
        email: session.email,
        body,
      }),
      400,
    );
  }

  deleteCookie(c, "pd_invite", { path: "/" });
  return c.redirect(`/f/${data.family_id}?notice=joined`, 303);
}

// The invite arrives as a link. Park it, sign in, then /start offers it prefilled —
// so a parent who has no account yet does not lose the token at the sign-in wall.
export async function getJoin(c) {
  const token = inviteToken(c.req.param("token"));
  if (!token) {
    return html(
      c,
      layout({
        title: "Invite link",
        body: errorPage({
          message:
            "That invite link is not complete. Ask for a new one — or paste the whole link into the join form.",
        }),
      }),
      400,
    );
  }

  setCookie(c, "pd_invite", token, {
    httpOnly: true,
    sameSite: "Lax",
    path: "/",
    secure: config.secureCookies,
    maxAge: 60 * 60 * 24,
  });
  const session = await loadSession(c);
  if (!session) return signInRedirect(c);

  // A parent who already belongs to a family is sent to that family by /start, so the
  // parked token was never offered again and the link looked like it did nothing. Ask
  // here instead; the button that joins is a POST, because a GET that adds an account to
  // another family is a link anyone can make a parent follow.
  const families = await listFamilies(clientFor(session));
  if (families.length > 0) {
    return html(
      c,
      layout({
        title: "Join a family",
        email: session.email,
        body: joinPage({ csrf: ensureCsrf(c), token, email: session.email ?? "" }),
      }),
    );
  }
  return c.redirect("/start", 303);
}
