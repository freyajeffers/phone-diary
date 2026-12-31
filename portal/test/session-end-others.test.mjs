// @ts-check
import assert from "node:assert/strict";
import test from "node:test";

import { formErrorSentence, sessionsPage } from "../src/views.js";

// "Sign out other sessions": the one press that ends the browsers a parent is not holding.
//
// The page has three ways to end a session and they are for three different situations.
// A row's form ends the one browser named beside it; "sign out everywhere" ends the
// session reading the page; this ends the many and keeps the one in hand. Two facts about
// it are easy to get wrong and are what this file holds: it is offered exactly when there
// is another browser, and its sentences describe the many rather than the one.

const NOW = "2026-12-06T18:00:00Z";
const EARLIER = "2026-12-05T10:00:00Z";
const LATER = "2026-12-06T18:30:00Z";
const csrf = "csrf-token";

const current = {
  id: "0b7f9d0e-1a2b-4c3d-8e4f-5a6b7c8d9e0f",
  user_agent: "",
  started_at: EARLIER,
  last_seen_at: NOW,
  idle_expires_at: LATER,
};
const laptop = {
  id: "1c8e0f1a-2b3c-4d5e-9f60-6b7c8d9e0f1a",
  user_agent: "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_7) AppleWebKit/605.1.15 Version/18.1 Safari/605.1.15",
  started_at: EARLIER,
  last_seen_at: NOW,
  idle_expires_at: LATER,
};

test("signing out the other browsers is one press, and the sentence counts them", () => {
  const one = sessionsPage({ csrf, sessions: [current, laptop], currentSessionId: current.id });
  assert.match(one, /<form[^>]+action="\/account\/sessions\/end-others"/);
  assert.match(one, /data-session-confirm-form/);
  assert.match(one, /<button type="submit"[^>]*data-session-confirm-trigger[^>]*>Sign out other sessions<\/button>/);
  assert.match(one, /<dialog[^>]+class="session-confirm"[^>]+role="dialog"/);
  assert.match(one, /data-session-confirm-cancel/);
  assert.match(one, /data-session-confirm-accept/);
  assert.match(one, /id="sessions-feedback"[^>]+aria-live="polite"/);
  assert.match(one, /Ends the other browser and leaves this one signed in\./);

  const two = sessionsPage({
    csrf,
    sessions: [current, laptop, { ...laptop, id: "2d9f1a2b-3c4d-5e6f-8a70-7c8d9e0f1a2b" }],
    currentSessionId: current.id,
  });
  assert.match(two, /Ends the other 2 browsers and leaves this one signed in\./);

  // Nothing to end: the control is not drawn at all, because a button that can only say
  // "nothing happened" reads as broken. Signing out everywhere is still offered.
  const none = sessionsPage({ csrf, sessions: [current], currentSessionId: current.id });
  assert.doesNotMatch(none, /end-others/);
  assert.match(none, /action="\/account\/sessions\/end-all"/);
});

test("a bulk sign-out answers on the page it came back to", () => {
  assert.equal(
    sessionsPage({ csrf, sessions: [current], notice: "sessions-ended" }).includes(
      "The other browsers are signed out. They stop on their next click.",
    ),
    true,
  );
  assert.match(
    sessionsPage({ csrf, sessions: [current], notice: "sessions-none" }),
    /Nothing was left to sign out\. This browser is the only one signed in\./,
  );
  assert.equal(
    formErrorSentence("session-others-failed"),
    "The other browsers could not be signed out just now. Nothing changed; try again.",
  );
  // The one-browser refusal keeps its own words: "the other browsers" on a row's failure
  // would name browsers the parent never asked about.
  assert.equal(
    formErrorSentence("session-failed"),
    "That browser could not be signed out just now. Nothing changed; try again.",
  );
});
