// @ts-check

/** The same-origin script that gates the Reset and Remove submit buttons. */
export const DANGER_CONFIRM_SCRIPT_URL = "/assets/danger-confirm.js";

/** @returns {string} */
export function dangerConfirmationScript() {
  return `<script src="${DANGER_CONFIRM_SCRIPT_URL}" defer></script>`;
}
