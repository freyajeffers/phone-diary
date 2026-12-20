// @ts-check
// The destructive device controls, each behind its own confirmation.

import { t } from "../i18n/index.js";
import { escapeHtml, relativeTime, timeUntil } from "../lib/format.js";
import {
  DANGER_FALLBACK_WORDS,
  UNENROLL_CONFIRMATION,
  dangerConfirmationName,
} from "../lib/portal-controls.js";
import { qrSvg } from "../lib/qr-svg.js";
import { timeElement } from "./primitives.js";

/**
 * A code as a square a camera reads, or "" when the code is empty.
 *
 * The letters stay beside it: a phone with a cracked lens, or a parent reading the code
 * aloud down a phone line, cannot use a photograph. The label says what the square is
 * *for*, not that it is a QR code, because that is what a screen reader should hear.
 *
 * @param {string} code
 * @param {string} label
 */
function codeQr(code, label) {
  const text = String(code ?? "").trim();
  if (!text) return "";
  try {
    return `<div class="pair-qr">${qrSvg(text, { label })}</div>`;
  } catch {
    return "";
  }
}

/**
 * Erasing the phone and putting it back to setup.
 *
 * Remote on purpose: doing it from the device would let whoever holds the phone
 * erase the diary, which is the opposite of the point. The confirmation is typed
 * because it is the only action here with nothing to undo.
 *
 * A disclosure rather than a heading and a bare form: it is the last thing in the
 * Danger Zone and the only one that destroys anything, and a button a scroll away from
 * "Pause the phone" is a button pressed by mistake. The confirmation is the phone's own
 * name rather than a word: two handsets in one family can be called the same thing, and
 * the name is the only string in the form that says which phone this erases.
 *
 * @param {any} device
 * @param {string} csrf
 * @param {string} familyId
 */
export function resetSection(device, csrf, familyId) {
  const word = dangerConfirmationName(device.nickname, DANGER_FALLBACK_WORDS.reset);
  return `<details id="start-over" class="danger-action">
  <summary>${t("body.w11b.device-danger.1")}</summary>
  <p class="meta">${t("body.w11b.device-danger.2")}</p>
  <form method="post" action="/f/${familyId}/devices/${device.id}/commands" class="stack">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <input type="hidden" name="kind" value="reset_device">
    <label for="reset-confirm">Type <strong>${escapeHtml(word)}</strong> to confirm</label>
    <input id="reset-confirm" name="confirm" autocomplete="off" autocapitalize="none" spellcheck="false" required>
    <button type="submit">${t("body.w11b.device-danger.3")}</button>
  </form>
</details>`;
}

export function unenrollSection({ csrf, familyId, device }) {
  return `<details id="unenroll" class="danger-action">
  <summary>${t("body.w11b.device-danger.4")}</summary>
  <p class="meta">${t("body.w11b.device-danger.5")}</p>
  <p class="meta">${t("body.w11b.device-danger.6")}</p>
  <form method="post" action="/f/${familyId}/devices/${device.id}/commands" class="stack">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <input type="hidden" name="kind" value="unenroll_device_owner">
    <label for="unenroll-confirm">Type <strong>${UNENROLL_CONFIRMATION}</strong> to confirm</label>
    <input id="unenroll-confirm" name="confirmation" autocomplete="off" autocapitalize="characters" spellcheck="false" required>
    <button type="submit">${t("body.w11b.device-danger.7")}</button>
  </form>
</details>`;
}

/**
 * Removing a phone from the family.
 *
 * This stops a phone reporting without touching what is on it, which is the right answer
 * when a handset was replaced or an app was reinstalled and left a stale row behind. It
 * sits above "Start over" in the Danger Zone because it costs less: the diary on the
 * phone survives, and the only loss is the connection. It mirrors the typed-confirmation
 * pattern, because a parent with two identically named phones can click the wrong one.
 *
 * @param {{csrf: string, familyId: string, device: any}} opts
 */
export function removeSection({ csrf, familyId, device }) {
  const word = dangerConfirmationName(device.nickname, DANGER_FALLBACK_WORDS.remove);
  return `<details id="remove-phone" class="danger-action">
  <summary>${t("body.w11b.device-danger.8")}</summary>
  <p class="meta">${t("body.w11b.device-danger.9")}</p>
  <form method="post" action="/f/${familyId}/devices/${device.id}/remove" class="stack">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <label for="remove-confirm">Type <strong>${escapeHtml(word)}</strong> to confirm</label>
    <input id="remove-confirm" name="confirm" autocomplete="off" autocapitalize="none" spellcheck="false" required>
    <button type="submit">Remove this phone</button>
  </form>
</details>`;
}

/**
 * The actions that end this phone's place in the family, in one labelled box.
 *
 * They were in two places and one was inside the other: "Remove this phone from the
 * family" was a disclosure nested inside "Start over on this phone", so a parent who
 * opened the erase confirmation read a second, different action's consequences in the
 * middle of it — and both sat a half-screen below "Pause for 15 minutes" with nothing
 * but a border colour between an ordinary control and an irreversible one.
 *
 * Inside the zone they are ordered by what they cost: stop managing (reversible, and
 * only offered when the phone is managed), remove (the phone keeps everything, the
 * family loses the phone), start over (the phone loses everything). Each is its own
 * `<details>` with its own confirmation, so no action is one click from the page — and
 * reset and remove ask for this phone's name, not a word that would do for any phone.
 *
 * A revoked phone gets no zone: every control in it would target a phone that no longer
 * receives commands, and the summary card already says it was removed. The demo page
 * keeps the box and its explanation, because its whole purpose is to show what a real
 * family's page holds.
 *
 * @param {{device: any, family: any, csrf: string, managed?: boolean, readOnly?: boolean}} opts
 */
export function dangerZone({ device, family, csrf, managed = false, readOnly = false }) {
  if (String(device.enrollment_state ?? "") === "revoked") return "";
  const actions = [
    managed && !readOnly ? unenrollSection({ csrf, familyId: family.id, device }) : "",
    readOnly ? "" : removeSection({ csrf, familyId: family.id, device }),
    readOnly ? "" : resetSection(device, csrf, family.id),
  ].filter(Boolean);

  return `<section id="danger-zone" class="panel danger" aria-labelledby="danger-zone-heading">
  <h2 id="danger-zone-heading">Danger Zone</h2>
  <p class="meta">${t("body.w11b.device-danger.10")}</p>
  ${readOnly
    ? `<p class="meta">In a real family this is where you would stop managing this phone,
  remove it from the family, or start over on it.</p>`
    : actions.join("\n")}
</section>`;
}

/**
 * A restore code, shown once.
 *
 * This is the only thing that lets a phone take its history back after the app is
 * reinstalled, and it is deliberately short-lived: fifteen minutes, one use. It is
 * rendered large because it gets read across a room.
 * @param {any} device
 * @param {any} code
 * @param {string} familyId
 * @param {string} csrf
 */
export function restoreSection(device, code, familyId, csrf) {
  const qr = code ? codeQr(code.code, `Restore code for ${device.nickname}, as a square the Phone Diary app can scan.`) : "";
  return `<h2>Restoring this phone</h2>
<p class="meta">${t("body.w11b.device-danger.11")}</p>
${code
    ? `<div id="device-restore-code" class="notice ok" role="status"><p><strong>${t("body.w11b.device-danger.21")}</strong></p><div class="pair">
        ${qr}
        <div class="pair-words">
          <p class="restore-code">${escapeHtml(code.code)}</p>
          <p class="meta">Expires ${escapeHtml(relativeTime(code.expiresAt))}. It works once.</p>
        </div>
      </div></div>`
    : ""}
${code ? "" : `<form method="post" action="/f/${familyId}/devices/${device.id}/restore-code">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <button type="submit">Generate a restore code</button>
</form>`}`;
}

/** @param {any} device @param {any} code @param {string} familyId @param {string} csrf */
export function recoverySection(device, code, familyId, csrf) {
  const model = code?.model || device.model || "";
  const target = model ? `${device.nickname} (${model})` : device.nickname;
  const expires = code?.expires_at || code?.expiresAt || "";
  const qr = code ? codeQr(code.code, `Recovery code for ${target}, as a square the Phone Diary app can scan.`) : "";
  return `<h2>${t("body.w11b.device-danger.12")}</h2>
<p>${t("body.w11b.device-danger.13")} ${t("body.w11b.device-danger.14")}</p>
${code ? `<div id="device-recovery-code" class="notice ok" role="status">
  <p><strong>${t("body.w11b.device-danger.22")}</strong></p>
  <div class="pair">
    ${qr}
    <div class="pair-words">
      <p class="restore-code">${escapeHtml(code.code)}</p>
      <p class="meta">${t("body.w11b.device-danger.15")} <strong>${escapeHtml(target)}</strong>; ${t("body.w11b.device-danger.16")} ${escapeHtml(timeUntil(expires))} (${timeElement(expires, "exact expiry")}).</p>
      <p class="meta">${t("body.w11b.device-danger.17", { device: escapeHtml(device.id) })}</p>
    </div>
  </div>
</div>` : ""}
<form method="post" action="/f/${familyId}/devices/${device.id}/recovery-code">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <button type="submit">${code ? t("body.w11b.device-danger.18") : t("body.w11b.device-danger.19")}</button>
</form>
${code ? `<form method="post" action="/f/${familyId}/devices/${device.id}/recovery-code" class="inline">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="replace" value="1">
  <button type="submit" class="secondary">${t("body.w11b.device-danger.20")}</button>
</form>` : ""}`;
}
