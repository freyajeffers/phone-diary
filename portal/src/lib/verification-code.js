// Verification codes are masked for presentation only. The audited event payload remains the
// raw, consented message body; this helper derives a display string without rewriting storage.

export const REDACTED_VERIFICATION_CODE = "[REDACTED_VERIFICATION_CODE]";

// A forward code has an explicit verification context immediately before the digits. Keeping
// the grammar tight avoids treating an arbitrary number merely because it is near the word
// "code" (for example, an order number in "code for order 123456").
const FORWARD_CODE =
  /(\b(?:verification\s+code|security\s+code|login\s+code|one[- ]time(?:\s+password)?|passcode|password|otp|pin|code|2fa)\b\s*(?::|=|-)?\s*(?:is\s+)?)(\d{4,8})\b/giu;

// A reverse code has the same explicit context after the digits, with only the ordinary
// "is/as your/the" bridge allowed between the code and its label.
const REVERSE_CODE =
  /\b\d{4,8}\b(?=\s+(?:(?:is|as)\s+(?:your|the)\s+)?(?:verification\s+code|security\s+code|login\s+code|one[- ]time(?:\s+password)?|passcode|password|otp|pin|code|2fa)\b)/giu;

/**
 * Derive a safe SMS/MMS display body without changing the raw audited payload.
 *
 * The only masked values are 4–8 digit tokens in a forward, reverse, or bare 2FA context.
 * This intentionally does not use a distance-based match around the word "code".
 *
 * @param {unknown} value
 * @returns {string}
 */
export function redactVerificationCodes(value) {
  const text = String(value ?? "");
  const forward = text.replace(FORWARD_CODE, (_match, prefix) => `${prefix}${REDACTED_VERIFICATION_CODE}`);
  return forward.replace(REVERSE_CODE, () => REDACTED_VERIFICATION_CODE);
}
