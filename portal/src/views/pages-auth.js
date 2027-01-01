// @ts-check
// Sign-in, first run, joining, and the managed-phone page.

import { t } from "../i18n/index.js";
import { passkeyConfig } from "../auth.js";
import { escapeHtml } from "../lib/format.js";
import { deviceNavigation } from "./frame.js";
import { jsonBlock } from "./primitives.js";

/** @param {{csrf: string, error?: string, notice?: string, passkeysAvailable?: boolean, passwordLogin?: boolean, emailSignIn?: boolean}} opts */
export function signInPage({ csrf, error = "", notice = "", passkeysAvailable = true, passwordLogin = false, emailSignIn = true }) {
  return `
<section class="panel stack signin-hero">
  <h1>${escapeHtml(t("signIn.heroTitle"))}</h1>
  <p class="lede">${escapeHtml(t("signIn.heroBody"))}</p>
  <p class="row">
    <a class="button" href="/docs">${escapeHtml(t("signIn.docsCta"))}</a>
    <a class="button secondary" href="/demo">${escapeHtml(t("signIn.demoCta"))}</a>
    <a class="button secondary" href="https://github.com/freyajeffers/phone-diary" rel="noopener noreferrer">${escapeHtml(t("signIn.githubCta"))}</a>
  </p>
  <div class="signin-features">
    <div class="signin-feature">
      <h2>${escapeHtml(t("signIn.feature1Title"))}</h2>
      <p class="meta">${escapeHtml(t("signIn.feature1Body"))}</p>
    </div>
    <div class="signin-feature">
      <h2>${escapeHtml(t("signIn.feature2Title"))}</h2>
      <p class="meta">${escapeHtml(t("signIn.feature2Body"))}</p>
    </div>
    <div class="signin-feature">
      <h2>${escapeHtml(t("signIn.feature3Title"))}</h2>
      <p class="meta">${escapeHtml(t("signIn.feature3Body"))}</p>
    </div>
  </div>
</section>

<section class="panel stack signin-auth">
<h2>${escapeHtml(t("signIn.authHeading"))}</h2>
<p class="lede">${t("body.w11b.pages-auth.1")}</p>
<p class="meta">${passwordLogin
    ? "Development mode: password sign-in is enabled as well."
    : emailSignIn
      ? "There is no password. Use a link, your Google account, or a passkey."
      : "There is no password. Use your Google account or a passkey."}</p>
${error ? `<div class="notice bad" role="alert">${escapeHtml(error)}</div>` : ""}
${notice ? `<div class="notice" role="status">${escapeHtml(notice)}</div>` : ""}

${emailSignIn
    ? `<h2>Email me a link</h2>
<form class="stack" method="post" action="/auth/magic-link">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <label for="email">Email</label>
  <input id="email" name="email" type="email" autocomplete="email" required>
  <button type="submit">Send the link</button>
  <p class="meta">Already signed in with Google? Use Google again. Supabase sends no link
  for an account created that way, so an email that never arrives is not a fault.</p>
</form>`
    : `<div class="notice warn" role="status">
  <p><strong>Email sign-in is not available on this portal yet.</strong></p>
  <p class="meta">It cannot send mail until the owner finishes the email setup. Use
  <strong>Continue with Google</strong> below — it signs you in without sending anything.</p>
</div>`}

<h2>Continue with Google</h2>
<p class="meta">${t("body.w11b.pages-auth.2")}</p>
<a class="button" href="/auth/google">Continue with Google</a>

<h2>Use a passkey</h2>
<p class="meta">${t("body.w11b.pages-auth.3")}</p>
${passkeysAvailable
    ? `<div id="passkey-panel" aria-busy="false">
  <button type="button" id="passkey-signin">Sign in with a passkey</button>
  <p class="meta" id="passkey-status" data-enhance-only role="status"></p>
  <div class="notice bad" id="passkey-error" data-enhance-only aria-live="polite" hidden></div>
</div>
<noscript>
  <div class="notice warn" role="status">
    <p><strong>Signing in with a passkey needs JavaScript.</strong> The browser runs the
    ceremony, so the button above will not respond with scripts switched off — use the
    email link or <em>Continue with Google</em>, which both finish on the server.</p>
  </div>
</noscript>
<script src="/assets/supabase.js"></script>
<script type="application/json" id="pd-auth-config">${jsonBlock({ action: "passkey-signin", csrf, supabaseUrl: passkeyConfig.supabaseUrl, anonKey: passkeyConfig.anonKey })}</script>
<script src="/assets/portal-auth.js"></script>`
    : `<p class="meta">Passkeys need HTTPS. Use a link or Google on this address.</p>`}
<p class="meta">${t("body.w11b.pages-auth.4")}<a href="/account/passkeys">your account</a>.</p>
<p class="meta">${t("auth.signIn.trustLinks", {
    privacy: `<a href="/privacy">${t("shell.nav.privacy")}</a>`,
    security: `<a href="/security">${t("shell.nav.security")}</a>`,
  })}</p>
${passwordLogin ? `<h2>Development: password</h2>
<form class="stack" method="post" action="/sign-in">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <label for="dev-email">Email</label>
  <input id="dev-email" name="email" type="email" autocomplete="email" required>
  <label for="dev-password">Password</label>
  <input id="dev-password" name="password" type="password" autocomplete="current-password" required>
  <button type="submit">Sign in with a password</button>
</form>` : ""}
</section>`;
}

/**
 * The page a magic link opens.
 *
 * The link in the email is a GET, and a GET must not end in a session: mail clients and
 * scanners fetch a link before the parent does, and a link that signs in on first fetch is
 * spent by whichever machine opened it. Worse, a page that sets a cookie on a GET can be
 * driven from a hostile page with an `<img src>`, which is login CSRF — the parent ends up
 * signed into somebody else's account and records her family's day into it.
 *
 * So the link renders a button, and the button posts the token. The form is the whole page
 * and needs no script: it works with JavaScript off, and the bfcache cannot replay it into
 * a second sign-in because the POST answers with a redirect.
 *
 * @param {{csrf: string, tokenHash: string, type: string}} opts
 */
export function magicLinkPage({ csrf, tokenHash, type }) {
  return `
<h1>Finish signing in</h1>
<p class="lede">${t("body.w11b.pages-auth.5")}</p>
<p class="meta">${t("body.w11b.pages-auth.6")}</p>
<form class="stack" method="post" action="/auth/callback">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="token_hash" value="${escapeHtml(tokenHash)}">
  <input type="hidden" name="type" value="${escapeHtml(type)}">
  <button type="submit">Sign in</button>
</form>
<p class="meta">Not you? <a href="/sign-in">Go back to sign in</a>${t("body.w11b.pages-auth.7")}</p>`;
}

/** @param {{families: any[], email: string}} opts */
export function noFamilyPage({ families, email }) {
  if (families.length > 0) {
    return `<h1>Choose a family</h1>
<ul>${families.map((f) => `<li><a href="/f/${f.id}">${escapeHtml(f.name)}</a></li>`).join("")}</ul>`;
  }
  // Reachable only if a redirect is skipped; the chooser lives at /start.
  return `<h1>No family yet</h1>
<p class="lede">${t("body.w11b.pages-auth.8")}</p>
<p><a class="button" href="/start">${t("body.w11b.pages-auth.9")}</a></p>`;
}

/**
 * The first screen a new parent sees, and the only one where the two paths are put
 * side by side: start a household, or join the one they were invited to. The old page
 * told them to "create one from the app" and offered neither.
 *
 * @param {{csrf: string, error?: string, notice?: string, pendingToken?: string}} opts
 */
export function startPage({ csrf, error = "", notice = "", pendingToken = "" }) {
  return `<h1>Set up Phone Diary</h1>
<p class="lede">${t("body.w11b.pages-auth.10")}</p>
${error ? `<div class="notice bad" role="alert">${escapeHtml(error)}</div>` : ""}
${notice ? `<div class="notice" role="status">${escapeHtml(notice)}</div>` : ""}

<section class="panel">
  <h2>Start a new family</h2>
  <p>${t("body.w11b.pages-auth.11")}</p>
  <form method="post" action="/start/family">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <label for="family-name">${t("body.w11b.pages-auth.12")}</label>
    <input id="family-name" name="name" required maxlength="80" autocomplete="off"
           placeholder="e.g. Winslow household">
    <button type="submit">Create our family</button>
  </form>
</section>

<section class="panel">
  <h2>${t("body.w11b.pages-auth.13")}</h2>
  <p>${t("body.w11b.pages-auth.14")}</p>
  <form method="post" action="/start/join">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <label for="invite-token">Invite link or code</label>
    <input id="invite-token" name="token" required autocomplete="off"
           value="${escapeHtml(pendingToken)}">
    <button type="submit">Join the family</button>
  </form>
</section>

<p class="meta">${t("body.w11b.pages-auth.15")}</p>`;
}

/**
 * A parent who already has a family, clicking an invite link.
 *
 * `/start` cannot answer this: it sends an account that already belongs to a family
 * straight to its own overview, so the token was parked in a cookie and never offered
 * again — the link appeared to do nothing. This page says what the link is for, and the
 * button is a POST, because a GET that silently adds an account to another family is a
 * link anyone could make a parent follow.
 *
 * @param {{csrf: string, token: string, email?: string, error?: string}} opts
 */
export function joinPage({ csrf, token, email = "", error = "" }) {
  return `<h1>Join this family</h1>
<p class="lede">${email ? `You are signed in as ${escapeHtml(email)}. ` : ""}The invitation
adds this account to the family that sent it. You will see the same screens that family's
other parent sees — and so will the child.</p>
${error ? `<div class="notice bad" role="alert">${escapeHtml(error)}</div>` : ""}
<form method="post" action="/start/join" class="stack">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="token" value="${escapeHtml(token)}">
  <button type="submit">Join this family</button>
</form>
<p class="meta"><a href="/">Not now</a>${t("body.w11b.pages-auth.16")}</p>`;
}

/**
 * The page for a family that is gone, or no longer this account's.
 *
 * RLS makes "deleted" and "you are not a member" indistinguishable to the portal, and that
 * is deliberate: confirming that a family id exists is a membership oracle. The page
 * therefore says both possibilities and gives a way forward, instead of one line that reads
 * like a broken link.
 */
export function familyUnavailablePage({ email = "", state = "missing" } = {}) {
  const sentences = {
    missing:
      "This family is not available to your account. It may have been deleted, or your " +
      "access to it may have been removed by another parent.",
    pending_deletion:
      "This family is scheduled for deletion. Nothing new is being recorded into it, and " +
      "its data will be removed.",
    deleted: "This family was deleted. Its records are gone with it.",
  };
  return `<h1>${state === "missing" ? "That family is not available" : "This family is closing"}</h1>
<p class="lede">${escapeHtml(email)}</p>
<div class="notice warn" role="status">${escapeHtml(sentences[state] ?? sentences.missing)}</div>
<p>${t("body.w11b.pages-auth.17")}</p>
<p><a class="button" href="/start">${t("body.w11b.pages-auth.18")}</a></p>
<p class="meta">${t("body.w11b.pages-auth.19")}</p>`;
}

/** Manage passkeys for the signed-in account. */
/**
 * Account settings: which ways in this person has.
 *
 * A Google-first parent has no email credential of their own — GoTrue created the account
 * from the provider — so "sign in with a link" would silently depend on a mailbox they
 * never confirmed here. This page makes the gap visible and offers the link step.
 */
/**
 * The Device Owner walkthrough.
 *
 * The re-arm code ships, but a parent could not reach it: nothing in the product said what
 * provisioning is, what it costs, or what to type. This page is that missing path, and it
 * leads with the cost, because the first step erases the phone.
 *
 * Nothing here is guessed: the component name is PhoneDiaryAdmin.component(), and every
 * caveat below is one §24.3 of docs/13-guard-hardening.md already records.
 */
export function managedPhonePage({ device, family, email = "" }) {
  const component = "com.jeffers.phonediary/.admin.PhoneDiaryAdmin";
  return `<h1>${t("body.w11b.pages-auth.20")}</h1>
${deviceNavigation(family, device, "status")}
<p class="lede">Optional. ${escapeHtml(device.nickname)} keeps working without this.</p>

<div class="notice bad" role="alert">
  <p><strong>${t("body.w11b.pages-auth.21")}</strong> Provisioning only works on a device
  that has just been reset and has no accounts on it. Everything on ${escapeHtml(device.nickname)}
  goes, including photos and messages. Do not start this on a phone that is in use.</p>
</div>

<h2>What it changes</h2>
<p>${t("body.w11b.pages-auth.22")}</p>
<p>${t("body.w11b.pages-auth.23")}</p>

<h2>What you need</h2>
<ul>
  <li>${t("body.w11b.pages-auth.24")}<code>adb</code> installed.</li>
  <li>${t("body.w11b.pages-auth.25")}</li>
  <li>${t("body.w11b.pages-auth.26")}</li>
</ul>

<h2>Steps</h2>
<ol>
  <li><strong>${t("body.w11b.pages-auth.27")}</strong>${t("body.w11b.pages-auth.28")}</li>
  <li><strong>Factory reset</strong>${t("body.w11b.pages-auth.29")}<strong>skip signing in</strong>${t("body.w11b.pages-auth.30")}</li>
  <li>${t("body.w11b.pages-auth.31")}<strong>${t("body.w11b.pages-auth.32")}</strong>.</li>
  <li>${t("body.w11b.pages-auth.33")}<code>${t("body.w11b.pages-auth.34")}</code></li>
  <li>${t("body.w11b.pages-auth.35")}<pre class="command" tabindex="0"><code>adb shell dpm set-device-owner ${escapeHtml(component)}</code></pre>
    A line reading <code>Success</code> is what you want.</li>
  <li>Open Phone Diary and pair it to ${escapeHtml(family.name)} with a pairing code, as usual.</li>
</ol>

<h2>Undoing it</h2>
<p>${t("body.w11b.pages-auth.36")}</p>

<p class="meta">${t("body.w11b.pages-auth.37")}<code>${t("body.w11b.pages-auth.38")}</code> §24.3.</p>`;
}
