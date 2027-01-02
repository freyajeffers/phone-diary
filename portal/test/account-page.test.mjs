import assert from "node:assert/strict";
import { test } from "node:test";

import { runWithLocale } from "../src/i18n/index.js";
import { accountPage, formErrorSentence, sessionsPage, signInPage } from "../src/views.js";

/**
 * The markup contract for a status badge: tone class, shape attribute, label, and the
 * text that follows it.
 *
 * The two SVGs between the shape attribute and the label are the icon and the shape
 * itself; pinning their path data here would be testing the drawing rather than the
 * contract, and the drawing is tested where it is generated. What this pins is the part
 * a reader depends on: the tone, the silhouette that carries the state without colour,
 * and the word.
 */
function badgePattern(tone, label, after = "") {
  const shapes = { ok: "circle", warn: "triangle", bad: "square", active: "diamond", neutral: "bar" };
  const shape = shapes[tone];
  assert.ok(shape, `unknown badge tone ${tone}`);
  const tail = after.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  return new RegExp(
    `<span class="badge badge-${tone}" data-shape="${shape}">[\\s\\S]*?` +
      `<span class="badge-label">${label}</span>${tail}`,
  );
}

// GoTrue signs in by email, not by identity row: an account created by Google with no
// email identity still accepts a magic link and lands on the same user. Verified on the
// local stack — same user id before and after, identities unchanged. So there is no
// "add email sign-in" step to build, and this page must not pretend there is.
test("a Google-only account is told that a link works too, with nothing to set up", () => {
  const html = accountPage({ email: "p@example.com", providers: ["google"], hasEmailIdentity: false });
  assert.match(html, badgePattern("ok", "connected"));
  // "available", not "not connected": the link works for this account already.
  assert.match(html, badgePattern("ok", "available"));
  assert.match(html, /also signs you in, to this same account/);
  assert.match(html, /nothing to set up/);
  assert.doesNotMatch(html, /Add email sign-in/);
  assert.doesNotMatch(html, /action="\/account\/email"/);
});

test("an emailed account is told plainly", () => {
  const html = accountPage({ email: "p@example.com", providers: ["email"], hasEmailIdentity: true });
  assert.match(html, badgePattern("ok", "available"));
  assert.match(html, /A link sent to p@example\.com signs you in\./);
});

test("passkeys are counted in words, not as 1 passkeys", () => {
  assert.match(accountPage({ email: "p@example.com", passkeys: 1 }), /Passkey — /);
  assert.match(accountPage({ email: "p@example.com", passkeys: 2 }), /Passkeys — /);
  assert.match(accountPage({ email: "p@example.com", passkeys: 0 }), badgePattern("warn", "none yet"));
});

test("the account page names the browser this session is using", () => {
  const html = accountPage({ email: "p@example.com", providers: ["google"], currentUserAgent: CHROMIUM });
  assert.match(html, badgePattern("active", "Current session", "</span> Chrome on Android — this browser, signed in now."));
  // An agent the portal cannot name gets the one true sentence instead of a guess. "Other
  // browser — this browser" would be the page arguing with itself.
  for (const unknown of ["SomeBot/1.0", ""]) {
    const fallback = accountPage({ email: "p@example.com", currentUserAgent: unknown });
    assert.match(fallback, badgePattern("active", "Current session", "</span> This browser, signed in now."));
    assert.doesNotMatch(fallback, /Other browser|not identified/);
  }
});

// ---------------------------------------------------------------------------
// Where you are signed in: one badge, real times, and one form per other browser
// ---------------------------------------------------------------------------

const CHROMIUM =
  "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36";
const SAFARI = "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_7) AppleWebKit/605.1.15 Version/18.1 Safari/605.1.15";
const CURRENT = "0b7f9d0e-1a2b-4c3d-8e4f-5a6b7c8d9e0f";
const OTHER = "1c8e0f1a-2b3c-4d5e-9f60-6b7c8d9e0f1a";

test("the browser holding this request is a badge, not part of the browser's name", () => {
  const html = sessionsPage({
    csrf: "csrf",
    email: "parent@example.com",
    currentSessionId: CURRENT,
    currentUserAgent: CHROMIUM,
    sessions: [
      {
        id: CURRENT,
        user_agent: "",
        started_at: "2026-12-06T16:00:00Z",
        last_seen_at: "2026-12-06T18:00:00Z",
        idle_expires_at: "2026-12-06T18:30:00Z",
      },
      {
        id: OTHER,
        user_agent: SAFARI,
        started_at: "2026-12-05T10:00:00Z",
        last_seen_at: "2026-12-06T09:00:00Z",
        idle_expires_at: "2026-12-06T09:30:00Z",
      },
    ],
  });
  assert.match(html, /Chrome on Android <span class="badge badge-active" data-shape="diamond">[\s\S]*?<span class="badge-label">Current session<\/span>/);
  assert.doesNotMatch(html, /\(this browser\)/);
  // The row that names this browser has no POST of its own: a form here would end the row
  // while the cookie stayed, so it links to the sign-out form, which revokes both.
  assert.doesNotMatch(html, new RegExp(`action="/account/sessions/${CURRENT}/end"`));
  const currentRow = html.match(new RegExp(`<td data-label="Browser">Chrome on Android[\\s\\S]*?</tr>`))?.[0] ?? "";
  assert.match(currentRow, /<a href="\/sign-out" aria-label="Sign out of Phone Diary in this browser">Sign out<\/a>/);
  assert.match(html, new RegExp(`<form method="post" action="/account/sessions/${OTHER}/end">`));
});

test("each other browser gets its own CSRF-protected sign-out naming it", () => {
  const html = sessionsPage({
    csrf: "csrf-token",
    email: "parent@example.com",
    currentSessionId: CURRENT,
    currentUserAgent: CHROMIUM,
    sessions: [{ id: OTHER, user_agent: SAFARI, last_seen_at: "2026-12-06T09:00:00Z" }],
  });
  const form =
    html.match(new RegExp(`<form method="post" action="/account/sessions/${OTHER}/end">[\\s\\S]*?</form>`))?.[0] ??
    "";
  assert.match(form, /<input type="hidden" name="csrf" value="csrf-token">/);
  // The button says "Sign out" because the row already says which browser it is; the
  // accessible name says both, because a screen reader reads the button alone.
  assert.match(form, />Sign out<\/button>/);
  assert.match(form, /aria-label="Sign out Safari, last used [^"]+"/);
});

test("session times are <time datetime> values, in ISO whatever shape the row arrived in", () => {
  const html = sessionsPage({
    csrf: "csrf",
    email: "parent@example.com",
    currentSessionId: CURRENT,
    currentUserAgent: CHROMIUM,
    sessions: [
      {
        id: CURRENT,
        user_agent: "",
        // PostgREST prints a timestamptz with a space, which is not a datetime value.
        started_at: "2026-11-30 10:00:00+00",
        last_seen_at: "2026-12-06T18:00:00Z",
        idle_expires_at: "2026-12-06T18:30:00Z",
      },
    ],
  });
  assert.match(html, /Signed in <time datetime="2026-11-30T10:00:00.000Z" title="[^"]+ UTC">/);
  assert.match(html, /<time datetime="2026-12-06T18:00:00.000Z" title="[^"]+ UTC">/);
  assert.match(html, /<time datetime="2026-12-06T18:30:00.000Z" title="[^"]+ UTC">/);
  // A column that is not a time is plain text: `<time datetime="">` is invalid HTML and
  // claims a fact the portal does not have.
  assert.doesNotMatch(html, /datetime=""/);
});

test("the list says what happened after one browser was ended", () => {
  const ended = sessionsPage({ csrf: "csrf", sessions: [], email: "parent@example.com", notice: "session-ended" });
  assert.match(ended, /role="status">That browser is signed out\. It stops on its next click\./);
  // Looked up, never echoed: a key out of a URL cannot put words on the page. A plain
  // object lookup would find Object.prototype.constructor and render "undefined".
  assert.doesNotMatch(
    sessionsPage({ csrf: "csrf", sessions: [], email: "p@example.com", notice: "constructor" }),
    /undefined/,
  );
  assert.doesNotMatch(
    sessionsPage({ csrf: "csrf", sessions: [], email: "p@example.com", notice: "<script>x</script>" }),
    /script/,
  );
});

test("a refusal to end one browser says nothing changed", () => {
  // The route resolves the key through the allowlist; the page renders the sentence it is
  // given, so both halves are pinned: an unknown key is no sentence at all.
  const failed = formErrorSentence("session-failed");
  assert.match(failed, /^That browser could not be signed out just now\. Nothing changed; try again\.$/);
  const html = sessionsPage({ csrf: "csrf", sessions: [], email: "p@example.com", error: failed });
  assert.match(html, /<div class="notice bad" role="alert">That browser could not be signed out just now\./);
  assert.match(formErrorSentence("session-missing"), /not signed in any more/);
  assert.equal(formErrorSentence("somebody-elses-words"), "");
});

test("sessions page renders a collapsed trust disclosure covering cookie sealing, timeouts, and RLS", () => {
  const html = sessionsPage({
    csrf: "csrf",
    email: "parent@example.com",
    currentSessionId: CURRENT,
    currentUserAgent: CHROMIUM,
    sessions: [],
  });
  const disclosure = html.match(/<details class="trust-note">([\s\S]*?)<\/details>/)?.[0] ?? "";
  assert.ok(disclosure, "expected a collapsed-by-default <details class=\"trust-note\"> on /account/sessions");
  assert.doesNotMatch(disclosure, /<details[^>]*\bopen\b/);
  assert.match(disclosure, /<summary>How your browser sessions are protected<\/summary>/);
  assert.match(disclosure, /AES-256-GCM/);
  assert.match(disclosure, /__Host-/);
  assert.match(disclosure, /30 minutes/);
  assert.match(disclosure, /12 hours/);
  assert.match(disclosure, /Row Level Security/);
  assert.match(disclosure, /no service-role key/);
  assert.doesNotMatch(disclosure, /passkey step-up|key retirement|GET invite/i);
});

test("sign-in and account pages agree on Google accounts and email magic links in English and Spanish", () => {
  for (const [locale, expectedSignIn, expectedAccount] of [
    ["en", /also signs you into that same account/i, /also signs you in, to this same account/i],
    ["es", /también inicia sesión en esa misma cuenta/i, /también inicia sesión en esta misma cuenta/i],
  ]) {
    const signInHtml = runWithLocale(locale, () => signInPage({ csrf: "csrf", emailSignIn: true }));
    const accountHtml = runWithLocale(locale, () =>
      accountPage({ email: "parent@example.com", providers: ["google"], hasEmailIdentity: false }),
    );
    const magicLinkForm = signInHtml.match(/<form[^>]*action="\/auth\/magic-link"[\s\S]*?<\/form>/)?.[0] ?? "";
    assert.match(magicLinkForm, expectedSignIn, `${locale} /sign-in must state magic links work for Google accounts`);
    assert.match(accountHtml, expectedAccount, `${locale} /account must state magic links work for Google accounts`);
    assert.doesNotMatch(magicLinkForm, /Supabase sends no link|GoTrue|Supabase/i);
    assert.doesNotMatch(accountHtml, /GoTrue|Supabase/i);
  }
});
