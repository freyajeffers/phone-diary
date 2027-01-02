// @ts-check
// The sentences a redirect or a refused action can carry.
//
// Every sentence lives in the i18n catalog (`../i18n/locales/en.js`, `es.js`), keyed by the
// stable code the route already uses in its URL. Nothing here spells English: a redirect
// arrives after the middleware has chosen a locale, and `t()` reads that choice. A code
// that is not in the catalog renders nothing rather than echoing the query string, because
// `?notice=` is a value anyone can type and a sentence produced by an attacker is not one
// this portal wrote.

import { escapeHtml, relativeTime } from "../lib/format.js";
import { t } from "../i18n/index.js";

/**
 * The tone each notice carries. A redirect that reports a refusal in the same green panel
 * as a success is worse than silence, so tone is a property of the key rather than a
 * second string a caller can forget. `tone: "bad"` is an error (role="alert", announced
 * immediately); anything else is a confirmation (role="status").
 *
 * @type {Record<string, "ok" | "bad">}
 */
const NOTICE_TONES = {
  "family-created": "ok",
  "family-exists": "ok",
  joined: "ok",
  "device-removed": "ok",
  "device-deleted": "ok",
  "device-merged": "ok",
  "device-already-tombstoned": "ok",
  "home-set": "ok",
  "home-cleared": "ok",
  "home-no-location": "ok",
  "home-failed": "bad",
  "home-expired": "bad",
  "form-expired": "bad",
  "invite-failed": "bad",
  "command-sent": "ok",
  "session-ended": "ok",
  "sessions-ended": "ok",
  "sessions-none": "ok",
  "time-request-approved": "ok",
  "time-request-denied": "ok",
  "capture-saved": "ok",
  "capture-reconciled": "ok",
  "capture-reconcile-failed": "bad",
  "bundle-imported": "ok",
  "deletion-requested": "ok",
  "deletion-cancelled": "ok",
  "deletion-approved": "ok",
  "alert-acknowledged": "ok",
  "member-role-saved": "ok",
  "member-removed": "ok",
  "child-created": "ok",
  "child-updated": "ok",
  "device-assigned": "ok",
  "pause-started": "ok",
  "pause-ended": "ok",
  "media-requested": "ok",
  "trust-recorded": "ok",
  "cosigned": "ok",
  "recovery-revoked": "ok",
  "recovery-superseded": "ok",
};

/** Every notice key, for the catalog-completeness gate. */
export const NOTICE_KEYS = Object.freeze(Object.keys(NOTICE_TONES));

/**
 * The sentence that answers "did that work?" after a redirect.
 * @param {string | undefined | null} notice
 */
export function noticeSentence(notice) {
  // `Object.hasOwn`, not a plain lookup: the key arrives in a URL, and `?notice=constructor`
  // would otherwise find Object.prototype.constructor and render "undefined" in a green
  // panel — a sentence the portal never wrote, produced by a string anyone can send.
  const key = String(notice ?? "");
  if (!Object.hasOwn(NOTICE_TONES, key)) return "";
  const tone = NOTICE_TONES[key];
  return `<div class="notice ${tone}" role="${tone === "bad" ? "alert" : "status"}">${escapeHtml(t(`notice.${key}`))}</div>`;
}

/**
 * One error sentence in the one place an error is announced.
 * @param {string} text
 */
export function badNotice(text) {
  return `<div class="notice bad" role="alert">${escapeHtml(text)}</div>`;
}

/**
 * The codes `?error=` may name. Kept as a list because the sentence is the catalog's:
 * this module only decides which codes are real.
 */
export const FORM_ERROR_CODES = Object.freeze([
  "session",
  "csrf",
  "confirm-name",
  "confirm-reset",
  "confirm-family",
  "confirm-cosign",
  "second-parent-required",
  "second-parent-required-action",
  "delete-forbidden",
  "delete-no-key",
  "delete-failed",
  "delete-not-pending",
  "delete-too-late",
  "approve-forbidden",
  "approve-already",
  "approve-failed",
  "already",
  "missing",
  "failed",
  "role-last-owner",
  "role-forbidden",
  "child-invalid",
  "child-failed",
  "sync-request-expired",
  "raw-mode-required",
  "not-managed",
  "sync-request-failed",
  "day-override-unknown",
  "day-override-no-policy",
  "lost-needs-managed",
  "override-invalid",
  "capture-failed",
  "breakglass-not-set-up",
  "breakglass-unavailable",
  "breakglass-forbidden",
  "breakglass-rate-limited",
  "breakglass-failed",
  "breakglass-scope-retired",
  "bundle-passphrase",
  "bundle-no-policy",
  "bundle-not-bundle",
  "bundle-wrong-device",
  "bundle-import-failed",
  "session-missing",
  "session-failed",
  "session-others-failed",
  "alert-expired",
  "alert-failed",
  "restore-forbidden",
  "restore-not-found",
  "restore-failed",
  "recovery-failed",
  "cosign-required",
  "cosign-rejected",
  "pause-existing",
  "release-forbidden",
  "release-invalid",
  "release-conflict",
  "release-failed",
]);

/** @type {Set<string>} */
const FORM_ERROR_SET = new Set(FORM_ERROR_CODES);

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
  const key = String(code ?? "");
  return FORM_ERROR_SET.has(key) ? t(`error.${key}`) : "";
}

/** The rejection codes the phone can send, after the colon is stripped. */
const REJECTION_CODES = Object.freeze([
  "hash_mismatch",
  "signature_invalid",
  "signature_not_base64",
  "key_changed",
  "incomplete_envelope",
  "hardening_failed",
  "invalid_policy",
]);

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
  return t(REJECTION_CODES.includes(kind) ? `rejection.${kind}` : "rejection.unknown");
}

export function ackNotice(ack) {
  if (!ack) return "";
  if (ack.result === "applied") {
    // Announced as a status, not an alert: the phone did what it was told, and a
    // success that interrupts the screen reader is the same noise as a failure.
    return `<p class="meta" role="status">${escapeHtml(
      t("ack.accepted", {
        revision: String(ack.revision),
        when: relativeTime(ack.acknowledged_at),
      }),
    )}</p>`;
  }
  const reason = rejectionSentence(ack.reason_code);
  return `<div class="notice bad" role="alert">
    <strong>${escapeHtml(t("ack.refusedHeading", { revision: String(ack.revision) }))}</strong>
    ${escapeHtml(
      t("ack.refusedSuffix", {
        when: relativeTime(ack.acknowledged_at),
        reason,
      }),
    )}
  </div>`;
}

/** A banner on the family's own pages while it is not active. */
export function familyStateNotice(state) {
  if (!state || state === "active") return "";
  const text = state === "pending_deletion" ? t("family.pendingDeletion") : t("family.deleted");
  return `<div class="notice warn" role="status">${escapeHtml(text)}</div>`;
}
