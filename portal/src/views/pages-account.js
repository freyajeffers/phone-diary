// @ts-check
// Account, passkeys, sessions, and the browser label they print.

import { passkeyConfig } from "../auth.js";
import { escapeHtml, relativeTime } from "../lib/format.js";
import { statusBadge } from "./badges.js";
import { badNotice, noticeSentence } from "./copy.js";
import { accountSubNav } from "./frame.js";
import { jsonBlock, timeElement } from "./primitives.js";

/**
 * The account page: which ways in this person has, and the one fact about the browser she
 * is holding.
 *
 * A parent opening `/account` is asking two things — "can I still get in?" and "is this
 * the browser I think it is?". The first was answered; the second was only a link to a
 * list she then had to read. The request's own User-Agent answers it in one line, and
 * nothing here is inferred beyond what the browser itself said: an unknown agent gets
 * "This browser" rather than a guess, and "Other browser" is not repeated, because the
 * badge already says which browser this is ("other" than what?).
 *
 * @param {{email: string, providers?: string[], hasEmailIdentity?: boolean, passkeys?: number, notice?: string, error?: string, currentUserAgent?: string}} opts
 */
export function accountPage({
  email,
  providers = [],
  hasEmailIdentity = false,
  passkeys = 0,
  notice = "",
  error = "",
  currentUserAgent = "",
}) {
  // "connected" is the wrong word for a way in that works without being set up: a magic
  // link signs in a Google-only account because GoTrue matches the address, so calling it
  // "not connected" beside a paragraph saying it works was the page arguing with itself.
  const method = (name, state) =>
    `<li>${escapeHtml(name)} — ${statusBadge({
      tone: state === "connected" || state === "available" ? "ok" : "warn",
      label: state,
      icon: state === "connected" || state === "available" ? "key" : "alert",
    })}</li>`;
  // browserLabel() answers "Browser not identified" and "Other browser" for agents it
  // does not know; beside a "Current session" badge both would read as a contradiction,
  // so the sentence falls back to the one thing that is certainly true.
  const agent = browserLabel(currentUserAgent);
  const named = agent === "Browser not identified" || agent === "Other browser" ? "" : agent;
  const currentBrowserLine = named ? `${escapeHtml(named)} — this browser, signed in now` : "This browser, signed in now";
  return `<h1>Your account</h1>
${accountSubNav("account")}
<p class="lede">${escapeHtml(email)}</p>
${notice ? `<div class="notice ok" role="status">${escapeHtml(notice)}</div>` : ""}
${error ? `<div class="notice bad" role="alert">${escapeHtml(error)}</div>` : ""}

<h2>How you sign in</h2>
<ul>
  ${method("Google", providers.includes("google") ? "connected" : "not connected")}
  ${method("Email link", "available")}
  ${method(`Passkey${passkeys === 1 ? "" : "s"}`, passkeys > 0 ? "connected" : "none yet")}
</ul>

<p class="meta">${hasEmailIdentity
    ? `A link sent to ${escapeHtml(email)} signs you in.`
    : `A link sent to ${escapeHtml(email)} also signs you in, to this same account — GoTrue
       matches on the address, so there is nothing to set up. It needs the portal's mail
       service; the sign-in page says whether that is working.`}</p>

<h2>Passkeys</h2>
<p><a href="/account/passkeys">Manage passkeys</a></p>

<h2>Where you are signed in</h2>
<p>${statusBadge({ tone: "active", label: "Current session", icon: "key" })} ${currentBrowserLine}.</p>
<p><a href="/account/sessions">Every browser signed in to this account</a>, and a way to end
one you do not recognise.</p>`;
}

/**
 * Manage passkeys for the signed-in account.
 *
 * Two halves of one ceremony. The page is readable with scripts off, so what needs
 * JavaScript says so in a `<noscript>` rather than leaving a button that quietly does
 * nothing; and while the browser's own prompt is open the region holding the button is
 * `aria-busy`, with a status line saying what is being waited for — a disabled button is
 * not re-announced, so a changed label reaches only the people who can see it.
 *
 * Split custody (`R6-04`) changes what this page offers. In a latched household a passkey
 * cannot be added on the strength of the session alone: the parent re-asserts an existing
 * hardware credential first, and the button appears only once that has happened. Three states
 * are rendered, and the difference between them is a real difference —
 *
 *   - open: "Add a passkey", as before;
 *   - latched, no fresh ticket: an explanation and a *Confirm it's you* button;
 *   - latched, ticket still valid: the register button plus how long the confirmation holds.
 *
 * @param {{csrf: string, email: string, passkeys?: any[], unavailable?: boolean,
 *          latched?: boolean, custodyChecked?: boolean, stepUpSecondsLeft?: number}} opts
 */
export function passkeysPage({
  csrf,
  email,
  passkeys = [],
  unavailable = false,
  latched = false,
  custodyChecked = true,
  stepUpSecondsLeft = 0,
}) {
  const rows = passkeys
    .map((k) => {
      // `created_at` arrives in whatever shape the provider prints — a `<time datetime>`
      // needs ISO, and the reader needs words rather than `2026-11-30 10:00:00+00`.
      const added = k.created_at ? timeElement(k.created_at) : "Not recorded";
      return `<tr><td>${escapeHtml(k.friendly_name || "Passkey")}</td>
      <td class="meta">${added}</td></tr>`;
    })
    .join("");
  const content = unavailable
    ? `<div class="notice bad" role="alert"><p><strong>Passkeys are temporarily unavailable.</strong></p><p>Reload this page to try again. Your existing sign-in methods are unchanged.</p></div>`
    : rows
      ? `<table><thead><tr><th>Name</th><th>Added</th></tr></thead><tbody>${rows}</tbody></table>`
      : `<p class="meta">No passkeys yet.</p>`;

  // The enrolment control, in whichever of the three states applies. The step-up button is a
  // separate action (`passkey-stepup`) because it is a different ceremony: it asserts an
  // existing credential rather than creating one.
  const enrolment = latched && stepUpSecondsLeft <= 0
    ? `<div id="passkey-panel" aria-busy="false">
  <p class="meta">This household has confirmed that a new passkey must be added from a
  device that already holds one. Confirm it is you with a passkey you already have, and the
  button below will appear.</p>
  ${custodyChecked ? "" : `<p class="meta">We could not check your household's custody settings just now. Reload this page to try again.</p>`}
  <button type="button" id="passkey-stepup">Confirm it's you with a passkey</button>
  <p class="meta" id="passkey-status" data-enhance-only role="status"></p>
  <div class="notice bad" id="passkey-error" data-enhance-only hidden></div>
</div>`
    : `<div id="passkey-panel" aria-busy="false">
  <p class="meta">A passkey lets you sign in without email, and cannot be reused on another site.</p>
  ${stepUpSecondsLeft > 0 ? `<p class="meta">Confirmed with a passkey. You can add one for the next ${Math.max(1, Math.round(stepUpSecondsLeft / 60))} minutes.</p>` : ""}
  <button type="button" id="passkey-register">Add a passkey</button>
  <p class="meta">Your browser asks for your fingerprint, face, or screen lock. That check
  happens on this device; the portal only receives the public half.</p>
  <p class="meta" id="passkey-status" data-enhance-only role="status"></p>
  <div class="notice bad" id="passkey-error" data-enhance-only hidden></div>
</div>`;

  const action = latched && stepUpSecondsLeft <= 0 ? "passkey-stepup" : "passkey-register";

  return `
<h1>Your account</h1>
${accountSubNav("passkeys")}
<p class="lede">${escapeHtml(email)}</p>
<h2>Passkeys</h2>
${content}
${enrolment}
<noscript>
  <div class="notice warn" role="status">
    <p><strong>Adding a passkey needs JavaScript.</strong> Your browser runs the ceremony,
    and this page cannot start it with scripts switched off — the button above will not
    respond.</p>
    <p>You can still sign in with an email link or your Google account, and a passkey you
    already have keeps working.</p>
  </div>
</noscript>
<script src="/assets/supabase.js"></script>
<script type="application/json" id="pd-auth-config">${jsonBlock({ action, csrf, supabaseUrl: passkeyConfig.supabaseUrl, anonKey: passkeyConfig.anonKey })}</script>
<script src="/assets/portal-auth.js"></script>`;
}

/**
 * "Where you are signed in" — the list §13.11 asks for, and the only place a parent can
 * end a session they no longer control (a laptop left at work, a shared tablet).
 *
 * Two things the list used to leave the reader to work out. The browser she is holding
 * was only marked with "(this browser)" inside the label, which reads as part of the
 * browser's name; it is now a badge in the row, and that row carries no sign-out form —
 * leaving from here is the sign-out form, which revokes the row and the cookie together.
 * And every time was a sentence ("2 hours ago") with nothing a machine could read, so the
 * exact moment was unavailable to a screen reader, a translation, or a copied line: each
 * one is a `<time datetime>` now.
 *
 * The two bulk actions are not the same action. *Sign out everywhere, including here* is
 * for "I do not recognise any of this" and costs the browser the parent is reading the
 * page in; *Sign out other sessions* is for the ordinary case — a laptop left at work, a
 * tablet a child borrowed — and keeps the session in hand. That second one is drawn only
 * when there is another browser to end, because a control with nothing to act on reads as
 * a broken button.
 *
 * @param {{csrf: string, sessions: any[], email?: string, unavailable?: boolean, error?: string, notice?: string, currentSessionId?: string, currentUserAgent?: string}} opts
 */
export function sessionsPage({
  csrf,
  sessions,
  email = "",
  unavailable = false,
  error = "",
  notice = "",
  currentSessionId = "",
  currentUserAgent = "",
}) {
  const rows = sessions
    .map((s) => {
      const current = s.id === currentSessionId;
      const agent = s.user_agent || (current ? currentUserAgent : "");
      const label = browserLabel(agent);
      const badge = current ? ` ${statusBadge({ tone: "active", label: "Current session", icon: "key" })}` : "";
      // The row's own start time, not the browser's: "how long has this been open" and
      // "when was it last used" are different questions, and a session list that answers
      // only the second cannot explain a machine left signed in since Tuesday.
      const signedIn = s.started_at
        ? `<br><span class="meta">Signed in ${timeElement(s.started_at)}</span>`
        : "";
      const action = current
        ? // This row is the browser making the request, so its sign-out is the portal's own
          // sign-out form — a POST from here would end the row while the cookie stayed, and
          // the next click would meet a session the server has already revoked.
          `<a href="/sign-out" aria-label="Sign out of Phone Diary in this browser">Sign out</a>`
        : `<form method="post" action="/account/sessions/${escapeHtml(String(s.id))}/end">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <button type="submit" class="secondary"
            aria-label="Sign out ${escapeHtml(spokenBrowser(label))}, last used ${escapeHtml(relativeTime(s.last_seen_at))}">Sign out</button>
  </form>`;
      return `<tr>
  <td data-label="Browser">${escapeHtml(label)}${badge}${signedIn}</td>
  <td data-label="Last used">${timeElement(s.last_seen_at)}</td>
  <td data-label="Ends if unused">${timeElement(s.idle_expires_at)}</td>
  <td data-label="Sign out">${action}</td>
</tr>`;
    })
    .join("");
  // How many browsers are signed in besides this one. The bulk action is only drawn when
  // there is something for it to end, and the count in its sentence is this same number,
  // so the button and the words beside it cannot disagree about how many it means.
  const others = sessions.filter((s) => s.id !== currentSessionId).length;
  return `<h1>Where you are signed in</h1>
${accountSubNav("sessions")}
<p class="lede">Each entry is a browser holding a working sign-in. Ending one here stops
it on its next click.</p>
${noticeSentence(notice)}
${error ? badNotice(error) : ""}
${
  unavailable
    ? `<div class="notice bad" role="alert">Could not load signed-in sessions. Reload this page to try again.</div>`
    : sessions.length
      ? `<table class="table-cards"><thead><tr><th>Browser</th><th>Last used</th><th>Ends if unused</th><th>Sign out</th></tr></thead>
<tbody>${rows}</tbody></table>`
      : `<p class="meta">No other browsers are signed in.</p>`
}
${
  others > 0
    ? `<form class="stack" method="post" action="/account/sessions/end-others">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <button type="submit">Sign out other sessions</button>
  <p class="meta">Ends ${others === 1 ? "the other browser" : `the other ${others} browsers`} and leaves this one signed in.</p>
</form>`
    : ""
}
<form method="post" action="/account/sessions/end-all">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <button type="submit" class="secondary">Sign out everywhere, including here</button>
</form>
<p class="meta">Signed in as ${escapeHtml(email)}.</p>`;
}

/** @param {string} userAgent */
export function browserLabel(userAgent) {
  const value = String(userAgent ?? "");
  const lower = value.toLowerCase();
  const ios = /iphone|ipad|ipod/.test(lower);
  const android = /android/.test(lower);
  if (!value) return "Browser not identified";

  // Embedded browsers should be named before the engine token they often carry.
  if (/instagram\s|\binstagram\//i.test(value)) return "Instagram in-app browser";
  if (/\bFBAN\//i.test(value) || /\bFBAV\//i.test(value) || /\bFB_IAB\//i.test(value)) {
    return "Facebook in-app browser";
  }
  if (/\bLine\//i.test(value)) return "LINE in-app browser";
  if (/\bTwitter(?: for (?:iPhone|Android)|Android)\b/i.test(value)) {
    return "X in-app browser";
  }
  if (/\bSnapchat\//i.test(value)) return "Snapchat in-app browser";
  if (/\bTikTok\//i.test(value)) return "TikTok in-app browser";
  if (/\bLinkedInApp\//i.test(value)) return "LinkedIn in-app browser";
  if (/\bPinterest\//i.test(value)) return "Pinterest in-app browser";
  if (/\bGSA\//i.test(value)) return "Google app browser";

  // Android WebView normally includes both Chrome and the standalone `wv` token.
  if (android && (/(?:;|\s)wv(?:;|\s|\)|$)/i.test(value) || /Version\/4\.0.*\bChrome\//i.test(value))) {
    return "Android WebView";
  }
  if (/\bElectron\//i.test(value)) return "Electron";
  if (/\bTauri\//i.test(value)) return "Tauri";

  if (/EdgiOS\//i.test(value)) return "Microsoft Edge on iPhone";
  if (/EdgA\//i.test(value)) return "Microsoft Edge on Android";
  if (/Edg\//i.test(value) || /Edge\//i.test(value)) return "Microsoft Edge";
  if (/OPiOS\//i.test(value)) return "Opera on iPhone";
  if (/OPR\//i.test(value) || /Opera (?:Mini|Mobi)\//i.test(value)) {
    return android ? "Opera on Android" : "Opera";
  }
  if (/SamsungBrowser\//i.test(value)) return "Samsung Internet";
  if (/YaBrowser\//i.test(value)) return "Yandex Browser";
  if (/UCBrowser\//i.test(value)) return "UC Browser";
  if (/HuaweiBrowser\//i.test(value)) return "Huawei Browser";
  if (/Vivaldi\//i.test(value)) return "Vivaldi";
  if (/\bBrave\//i.test(value)) return "Brave";
  if (/DuckDuckGo\//i.test(value)) return "DuckDuckGo";
  if (/Arc\//i.test(value)) return "Arc";
  if (/Whale\//i.test(value)) return "Whale";
  if (/Puffin\//i.test(value)) return "Puffin";
  if (/Kiwi\//i.test(value)) return "Kiwi Browser";
  if (/Ecosia\//i.test(value)) return "Ecosia";

  if (/FxiOS\//i.test(value)) return "Firefox on iPhone";
  if (/Firefox Focus\//i.test(value)) return ios ? "Firefox Focus on iPhone" : "Firefox Focus";
  if (/Firefox\//i.test(value)) return android ? "Firefox on Android" : "Firefox";
  if (/HeadlessChrome\//i.test(value) || /Chromium\//i.test(value)) return "Chromium";
  if (/CriOS\//i.test(value)) return "Chrome on iPhone";
  if (/Chrome\//i.test(value)) return android ? "Chrome on Android" : "Chrome";
  if (/Safari\//i.test(value)) {
    if (/iphone|ipod/i.test(value)) return "Safari on iPhone";
    if (/ipad/i.test(value)) return "Safari on iPad";
    return "Safari";
  }
  return "Other browser";
}

/**
 * How a row's browser is named in a button label.
 *
 * The visible label can say "Browser not identified" because the column beside it lists
 * browsers; a button's accessible name is read out of context, so the same words would
 * arrive as a sentence with no noun in it.
 *
 * @param {string} label
 */
export function spokenBrowser(label) {
  return label === "Browser not identified" ? "the browser that did not name itself" : label;
}
