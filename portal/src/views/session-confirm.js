// @ts-check

/** The same-origin script that gates the Sign out other sessions form. */
export const SESSION_CONFIRM_SCRIPT_URL = "/assets/session-confirm.js";

/** @returns {string} */
export function sessionConfirmationScript() {
  return `<script src="${SESSION_CONFIRM_SCRIPT_URL}" defer></script>`;
}
