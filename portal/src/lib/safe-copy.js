// @ts-check
// Centralized user-safe error copy and forbidden internal UI metadata rules.
//
// Portal routes and views must never echo raw database, PostgREST, or backend
// verification strings into rendered HTML. Every error surface maps known backend
// codes or reasons through an explicit allowlist and falls back to plain-language
// defaults for anything unrecognized.

import { FLASH_KEYS } from "./ux-helpers.js";

/** Generic plain-language fallback when no specific safe copy applies. */
export const GENERIC_SAFE_ERROR = "Something went wrong. Nothing was changed. Try again.";

/**
 * Return an allowlisted generic fallback message.
 *
 * @param {string} [fallback]
 * @returns {string}
 */
export function safeErrorMessage(fallback = GENERIC_SAFE_ERROR) {
  const candidate = typeof fallback === "string" ? fallback.trim() : "";
  return candidate || GENERIC_SAFE_ERROR;
}

/**
 * Map `rpc_prepare_destructive_action_v1` errors to allowlisted plain-language summaries.
 * Raw `error.details`, `error.message`, and SQLSTATE text are never returned.
 *
 * @param {any} error
 * @param {string} [action]
 * @returns {string}
 */
export function custodyRpcErrorSummary(error, action = "") {
  const code = String(error?.code ?? "").toUpperCase();
  const message = String(error?.message ?? "").toUpperCase();
  const details = String(error?.details ?? "").toLowerCase();

  if (
    code.includes("PT409") ||
    message.includes("CONFLICT_STATE") ||
    details.includes("request the deletion first")
  ) {
    return action === "delete_family"
      ? "Request the household deletion first, then return here to co-sign it."
      : "This action is not ready to co-sign yet. Start it from the household page first.";
  }
  if (code.includes("PT404") || message.includes("NOT_FOUND")) {
    return "That phone was not found in this household.";
  }
  if (code.includes("PT403") || message.includes("FORBIDDEN") || message.includes("INSUFFICIENT_ROLE")) {
    return "Only an owner or a parent can co-sign this action.";
  }
  if (code.includes("PT400") || message.includes("VALIDATION_FAILED")) {
    return "That co-sign request is not valid. Start again from the household page.";
  }
  return "This action cannot be co-signed right now. Start it from the household page and try again.";
}

/** Allowlisted plain-language explanations for deletion receipt verification failures. */
const DELETION_RECEIPT_REASONS = Object.freeze({
  "payload-changed": "the receipt content does not match its recorded digest",
  "signature-mismatch": "the receipt signature does not match",
  "fingerprint-mismatch": "the receipt does not match the recorded household fingerprint",
});

/** Safe default when a receipt failed verification for an unknown or unmapped reason. */
export const DELETION_RECEIPT_UNKNOWN_REASON = "the verification check failed";

/**
 * Map a deletion receipt verification reason to allowlisted user-safe copy.
 * Returns an empty string when no reason was provided, or a safe generic explanation
 * for any unrecognized backend string.
 *
 * @param {unknown} reason
 * @returns {string}
 */
export function deletionReceiptReasonCopy(reason) {
  if (reason === null || reason === undefined) return "";
  const normalized = String(reason).trim().toLowerCase();
  if (!normalized) return "";
  if (Object.hasOwn(DELETION_RECEIPT_REASONS, normalized)) {
    return DELETION_RECEIPT_REASONS[/** @type {keyof typeof DELETION_RECEIPT_REASONS} */ (normalized)];
  }
  return DELETION_RECEIPT_UNKNOWN_REASON;
}

/** Allowlisted plain-language sentences for refused Release 0.3 actions. */
const RELEASE_ERROR_MESSAGES = Object.freeze({
  session: "That form expired, so nothing was changed. Try again.",
  [FLASH_KEYS.releaseGated]:
    "Release 0.3 is switched off until both approvals are on file. Nothing was changed.",
  [FLASH_KEYS.releaseGraduated]:
    "That phone has graduated. It is not asked for media and it is not paused.",
  [FLASH_KEYS.pauseExisting]:
    "A pause is already running. End it before starting another.",
  [FLASH_KEYS.mediaPending]:
    "One ask is already waiting on that phone. Let it lapse or be answered first.",
  [FLASH_KEYS.releaseConflict]:
    "That is not a change this phone can make from where it is. Nothing was recorded.",
  [FLASH_KEYS.releaseForbidden]:
    "Only an owner or a parent can do that.",
  [FLASH_KEYS.releaseInvalid]:
    "That value is not one this page sends. Nothing was changed.",
  [FLASH_KEYS.mediaUnavailable]:
    "The capture could not be opened just now. Private storage may not be connected yet.",
  [FLASH_KEYS.graduationUnavailable]:
    "The graduation manifest could not be built just now. Try again.",
});

/** Default plain-language message for unmapped Release 0.3 failures. */
export const RELEASE_DEFAULT_ERROR = "That did not go through. Nothing was changed.";

/**
 * Map a Release 0.3 flash error key to an allowlisted plain-language sentence.
 *
 * @param {unknown} key
 * @returns {string}
 */
export function releaseErrorMessage(key) {
  const normalized = typeof key === "string" ? key : "";
  if (Object.hasOwn(RELEASE_ERROR_MESSAGES, normalized)) {
    return RELEASE_ERROR_MESSAGES[normalized];
  }
  return RELEASE_DEFAULT_ERROR;
}

/**
 * Shared forbidden internal metadata rules enforced across portal views, locales,
 * and public repository documentation by the metadata hygiene scanner.
 *
 * Scopes:
 * - `"ui"`: `portal/src/views/` and `portal/src/i18n/`
 * - `"views"`: `portal/src/views/` only
 * - `"all"`: portal views, locales, and public root/supabase docs
 *
 * @typedef {{ id: string, description: string, scope: "ui" | "views" | "all", pattern: RegExp }} HygieneRule
 */

/** @type {readonly HygieneRule[]} */
export const FORBIDDEN_UI_TOKENS = Object.freeze([
  Object.freeze({
    id: "vendor-gotrue",
    description: "Internal auth vendor name (GoTrue) in user-facing copy or public docs",
    scope: "all",
    pattern: /\bGoTrue\b/i,
  }),
  Object.freeze({
    id: "vendor-supabase-ui",
    description: "Backend vendor name (Supabase) in user-facing portal UI strings",
    scope: "ui",
    pattern: /\bSupabase\b/i,
  }),
  Object.freeze({
    id: "internal-tools-path",
    description: "Internal repository script path (tools/...) in UI copy or public privacy notice",
    scope: "all",
    pattern: /(?<![/\w.-])\btools\/[^\s"'`<>)]+/,
  }),
  Object.freeze({
    id: "internal-docs-path",
    description: "Internal repository specification path (docs/...) in UI copy",
    scope: "all",
    pattern: /(?<![/\w.-])\bdocs\/[^\s"'`<>)]+/,
  }),
  Object.freeze({
    id: "server-env-portal-dpc",
    description: "Server environment variable name (PORTAL_DPC_*) in UI copy or public docs",
    scope: "all",
    pattern: /\bPORTAL_DPC_[A-Z0-9_]+\b/,
  }),
  Object.freeze({
    id: "view-html-comment",
    description: "Developer HTML comment block (<!-- ... -->) in portal view template",
    scope: "views",
    pattern: /<!--/,
  }),
  Object.freeze({
    id: "hosted-supabase-url",
    description: "Hosted Supabase project API URL with 20-character project ref",
    scope: "all",
    pattern: /https?:\/\/[a-z]{20}\.supabase\.co\b/i,
  }),
  Object.freeze({
    id: "supabase-project-ref",
    description: "20-character lowercase Supabase project or organization identifier",
    scope: "all",
    pattern: /(?<![A-Za-z0-9_/-])`[a-z]{20}`(?![A-Za-z0-9_/-])|\b(?:raqtetzymzzqskhukgzp|dmmvrnkzfqbdjsrjyudl|qtdxygdyvixedwcseokj)\b/,
  }),
]);
