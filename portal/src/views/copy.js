// @ts-check
// The sentences a redirect or a refused action can carry.

import { escapeHtml, relativeTime } from "../lib/format.js";

/**
 * The sentence that answers "did that work?" after a redirect.
 *
 * Each entry carries its tone, because a redirect that reports a refusal in the same
 * green panel as a success is worse than silence: the shape is `{text, tone}` so the one
 * sentence a key stands for cannot be rendered in the wrong voice. `tone: "bad"` is an
 * error (role="alert", announced immediately); anything else is a confirmation
 * (role="status").
 */
export function noticeSentence(notice) {
  /** @type {Record<string, {text: string, tone?: "ok" | "bad"}>} */
  const sentences = {
    "family-created": { text: "Your family is set up. The next step is your child's phone." },
    "family-exists": { text: "You already had a family, so here it is — nothing was duplicated." },
    joined: { text: "You joined this family. You can see what it records, and so can the child." },
    "device-removed": { text: "That phone is removed from your list. Its history stays in the diary." },
    "home-set": { text: "Home is set. Each phone now says whether it is there." },
    "home-cleared": { text: "Home is forgotten. Nothing is inferred in its place." },
    "home-no-location": { text: "No phone has reported a location yet, so there is no place to use." },
    // A home that did not save used to arrive in the same green panel as one that did.
    "home-failed": { text: "That did not save. Try again.", tone: "bad" },
    "home-expired": { text: "That form expired. Try again.", tone: "bad" },
    // The invite form posts and redirects: a stale token or a refused RPC has to come
    // back as a sentence on the overview, because the POST response is no longer a page.
    "form-expired": { text: "That form expired. Try again.", tone: "bad" },
    "invite-failed": { text: "An invite could not be created just now. Try again.", tone: "bad" },
    // A command, an answered request and a capture setting are all POSTs that redirect.
    // Each one used to land on a page that said nothing about what had just happened —
    // the answer was recorded and the parent could not tell, so she answered again.
    "command-sent": { text: "Command queued. The device applies it on its next check-in." },
    // Ending one browser is a POST that redirects back to the list it acted on, so the
    // row it removed is gone by the time the page renders and the page has to say so.
    "session-ended": { text: "That browser is signed out. It stops on its next click." },
    // The bulk action is the same shape, and its rows are gone by the time the page
    // renders, so the sentence is the only record of what just happened.
    "sessions-ended": { text: "The other browsers are signed out. They stop on their next click." },
    "sessions-none": { text: "Nothing was left to sign out. This browser is the only one signed in." },
    "time-request-approved": { text: "Time granted. The phone adds the minutes on its next check-in." },
    "time-request-denied": { text: "No time added. The phone keeps today's limit for that app." },
    "capture-saved": { text: "Capture settings saved. The phone applies them on its next check-in." },
    // A bundle carried in is imported when the form is submitted, so the confirmation is
    // about what happened rather than what will happen on a check-in.
    "bundle-imported": { text: "The bundle was imported. Its entries follow the same rules as a normal upload." },
    // Deleting the family is the one action with nothing behind it, so the confirmation
    // says what happened and where the proof of it is. It is a notice, not an erasure:
    // saying so is the difference between a parent who can still change their mind and
    // one who believes it is already done.
    "deletion-requested": { text: "Deletion is scheduled. The family keeps working until the notice expires, and you can cancel it before then. Your receipt address is below." },
    "deletion-cancelled": { text: "The deletion is cancelled. The family and its phones are exactly as they were." },
    "deletion-approved": { text: "Your agreement is recorded. The deletion runs when the notice expires unless the owner cancels it." },
    // An acknowledgement is a record, not a repair. The sentence says which, so a parent
    // does not read "acknowledged" as "fixed" and stop looking.
    "alert-acknowledged": { text: "Alert acknowledged. Nothing changed on the phone — this records that you have seen it." },
    // The household page is a set of small POSTs that redirect, so each one has to say
    // what changed on the page it comes back to.
    "member-role-saved": { text: "That person's role is changed. The database enforces it from now on, not this page." },
    "member-removed": { text: "That adult is no longer part of the household. The diary still says who could read it." },
    "child-created": { text: "Child added. File screens under this child to share one budget." },
    "child-updated": { text: "Saved. The next check-in uses the new settings." },
    "device-assigned": { text: "That screen now reports into this child's budget." },
    // Release 0.3's four writes. Each says what the phone will do next, because a pause, a
    // capture request and a rung are all promises that are kept on the phone's own clock.
    "pause-started": { text: "Every managed phone is paused. Each one ends the pause on its own clock, so a phone without a network is still free when the time runs out." },
    "pause-ended": { text: "The pause is over. The phones resume on their next check-in." },
    "media-requested": { text: "The ask is queued. The phone shows it to the child, and it lapses in five minutes if nobody answers." },
    "trust-recorded": { text: "That level is recorded. The child can see it, and so can every later reader of the history." },
  };
  // `Object.hasOwn`, not a plain lookup: the key arrives in a URL, and `?notice=constructor`
  // would otherwise find Object.prototype.constructor and render "undefined" in a green
  // panel — a sentence the portal never wrote, produced by a string anyone can send.
  const entry = Object.hasOwn(sentences, notice) ? sentences[notice] : undefined;
  if (!entry) return "";
  const tone = entry.tone ?? "ok";
  return `<div class="notice ${tone}" role="${tone === "bad" ? "alert" : "status"}">${escapeHtml(entry.text)}</div>`;
}

/**
 * One error sentence in the one place an error is announced.
 * @param {string} text
 */
export function badNotice(text) {
  return `<div class="notice bad" role="alert">${escapeHtml(text)}</div>`;
}

/**
 * Why a form came back saying nothing was changed.
 *
 * Every mutating form is a POST with a double-submit token, and a tab left open long
 * enough outlives it. The route then redirects here rather than rendering a 400 page or
 * bouncing silently to the overview — the parent keeps the page, the sentence says what
 * happened, and the form they came for is still in front of them with a fresh token.
 *
 * The keys are looked up, never echoed: `?error=` arrives in a URL, and a URL is
 * something anyone can write.
 *
 * @param {string | undefined | null} code
 * @returns {string}
 */
export function formErrorSentence(code) {
  switch (String(code ?? "")) {
    case "session":
    case "csrf":
      return "That form expired, so nothing was changed. Try again.";
    case "confirm-name":
      return "That is not this phone's name, so nothing was changed.";
    case "confirm-reset":
      return "That is not this phone's name, so the phone was not reset.";
    // The family's own name is the confirmation, so the refusal is about the family —
    // and, unlike the device forms, this one says plainly that nothing was deleted.
    case "confirm-family":
      return "That is not this family's name, so nothing was deleted.";
    case "delete-forbidden":
      return "Only the owner can delete a family, so nothing was deleted.";
    case "delete-no-key":
      return "The server has no deletion key configured, so nothing was deleted. Whoever runs this portal has to set it first.";
    case "delete-failed":
      return "The deletion could not be started just now. Nothing was changed; try again.";
    // The notice can be taken back, but only by the owner and only before it runs. Both
    // refusals are about the same thing: the state moved, and nothing was changed.
    case "delete-not-pending":
      return "That deletion is not waiting any more, so nothing was changed.";
    case "delete-too-late":
      return "The notice has already expired and the deletion has started, so it cannot be cancelled.";
    case "approve-forbidden":
      return "Only a parent in this family can agree to a deletion.";
    case "approve-already":
      return "You have already agreed to this deletion.";
    case "approve-failed":
      return "That agreement could not be recorded just now. Nothing was changed; try again.";
    case "already":
      return "That phone is already removed.";
    case "missing":
      return "That phone is not in this family any more.";
    case "failed":
      return "That phone could not be removed just now. Try again.";
    // The household forms. A last owner is refused by a trigger rather than a page, so
    // the sentence has to explain the rule instead of asking her to try again.
    case "role-last-owner":
      return "A family always keeps one owner, so that change was refused. Give somebody else the owner role first.";
    case "role-forbidden":
      return "Only an owner can change an adult's role or remove that adult, so nothing was changed.";
    case "child-invalid":
      return "That child or limit setting was refused: a name is required, the timezone must be a real one, and the offline grace runs from 0 to 900 seconds.";
    case "child-failed":
      return "That did not save, so nothing was changed. Try again.";
    case "sync-request-expired":
      return "That sync form expired. Reload the page and try again.";
    case "sync-request-failed":
      return "The sync request could not be queued. The phone was not changed; try again.";
    // A day override names one of two days; anything else is refused before it is
    // queued, so the phone never receives a command it would reject on arrival.
    case "day-override-unknown":
      return "That is not a snow day or a sick day, so nothing was sent. Use one of the two buttons.";
    // A day override only means something on a phone whose policy has a school schedule;
    // queueing one for a phone with no managed block would report success over a no-op.
    case "day-override-no-policy":
      return "This phone has no managed-device controls yet, so there is no school day to override. Turn on managed-device controls first.";
    case "lost-needs-managed":
      return "Lost mode needs a fully managed phone, so nothing was sent.";
    case "override-invalid":
      return "That app or length could not be read, so nothing was sent. Pick an app from the list and 5 to 1,440 minutes.";
    // A capture toggle is its own POST, so its refusal has to be a sentence on the page
    // it came back to: the old 400 page left the parent on a dead end with no way back
    // to the control she was using.
    case "capture-failed":
      return "That capture setting was not saved. Nothing changed; try again.";
    // Break-glass codes can refuse for four different reasons, and a parent needs to know
    // which one: a phone that has not set up, a key the server does not have, a role that
    // may not ask, and a rate limit that will clear.
    case "breakglass-not-set-up":
      return "That phone has not set up an offline code yet, so there is nothing to derive. Try again after it checks in.";
    case "breakglass-unavailable":
      return "The server has no break-glass key configured, so it cannot make a code.";
    case "breakglass-forbidden":
      return "That code is for the family owner, so nothing was issued.";
    case "breakglass-rate-limited":
      return "Too many codes were requested in the last five minutes. Wait a moment, then try again.";
    case "breakglass-failed":
      return "The code could not be made just now. Nothing changed on the phone; try again.";
    // A bundle is a file, so every refusal is about the file rather than the phone.
    // "Passphrase" and "wrong file" are separated because they need different fixes.
    case "bundle-passphrase":
      return "That passphrase is too short. Use at least 12 characters, the same ones you type on the phone.";
    case "bundle-no-policy":
      return "This phone has no published policy to carry, so there is nothing to download yet.";
    case "bundle-not-bundle":
      return "That file could not be opened as a Phone Diary bundle. Check the file and the passphrase.";
    case "bundle-wrong-device":
      return "That bundle belongs to a different phone, so nothing was imported.";
    case "bundle-import-failed":
      return "The bundle was read but could not be imported just now. Nothing was lost; try again.";
    // Signing out one browser is its own POST, and the list is the page that can answer
    // for it. "Not signed in any more" is what a reloaded tab or a second press means.
    case "session-missing":
      return "That browser is not signed in any more. The list below is what is left.";
    case "session-failed":
      return "That browser could not be signed out just now. Nothing changed; try again.";
    // The bulk action can fail as a whole, and its sentence is about the many rather than
    // the one: "that browser could not be signed out" beside a button that ends all of
    // them would be a page answering a different question.
    case "session-others-failed":
      return "The other browsers could not be signed out just now. Nothing changed; try again.";
    // An acknowledgement is its own POST, and the queue is the page that can answer for
    // it. "Already gone" and "could not be saved" need different fixes, so they are
    // different sentences.
    case "alert-expired":
      return "That form expired, so the alert was not acknowledged. Try again.";
    case "alert-failed":
      return "That alert could not be acknowledged just now. Nothing changed; try again.";
    default:
      return "";
  }
}

// Reason codes the device can report. The parent should never see a bare
// identifier: "signature_invalid" tells them nothing about what to do, and a
// hardening failure arrives as "hardening_failed: <platform detail>" — the code is
// that first segment, and the detail belongs in a log, not in front of a parent.
/** @type {Record<string, string>} */
export const rejectionReason = {
  hash_mismatch: "the policy that arrived did not match its own hash — publish it again",
  signature_invalid:
    "the signature did not verify against the key this phone pinned — publish it again, and pair the phone again if the family's signing key was rotated",
  signature_not_base64: "the signature on it could not be read — publish it again",
  key_changed: "it was signed with a different key than this phone trusts — pair the phone again so it accepts the new key",
  incomplete_envelope: "it arrived without a signature to check — publish it again",
  hardening_failed: "the phone could not switch on all of the phone-management rules that came with it",
  invalid_policy: "the phone rejected the policy as invalid",
};

/**
 * The plain sentence for a device's reason code.
 *
 * `reason_code` is a small vocabulary the phone controls, but a hardening failure
 * carries the platform's own message after a colon. Only the code is translated; the
 * detail is deliberately dropped rather than shown, because an exception's text is not
 * an explanation a parent can act on.
 * @param {string | null | undefined} code
 */
export function rejectionSentence(code) {
  const kind = String(code ?? "").split(":")[0].trim();
  return rejectionReason[kind] ?? "the phone rejected this policy for an unspecified reason";
}

export function ackNotice(ack) {
  if (!ack) return "";
  if (ack.result === "applied") {
    // Announced as a status, not an alert: the phone did what it was told, and a
    // success that interrupts the screen reader is the same noise as a failure.
    return `<p class="meta" role="status">This phone accepted revision ${escapeHtml(String(ack.revision))} ${escapeHtml(relativeTime(ack.acknowledged_at))}.</p>`;
  }
  const why = rejectionSentence(ack.reason_code);
  return `<div class="notice bad" role="alert">
    <strong>This phone refused revision ${escapeHtml(String(ack.revision))}</strong> ${escapeHtml(relativeTime(ack.acknowledged_at))}:
    ${escapeHtml(why)}. The limits below are not in force until that is fixed.
  </div>`;
}

/** A banner on the family's own pages while it is not active. */
export function familyStateNotice(state) {
  if (!state || state === "active") return "";
  const text =
    state === "pending_deletion"
      ? "This family is scheduled for deletion. Nothing new is being recorded into it, and the records are erased when the notice expires — the owner can still cancel it."
      : "This family has been deleted. What is left here is read-only.";
  return `<div class="notice warn" role="status">${escapeHtml(text)}</div>`;
}
