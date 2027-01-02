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
 * The two ways a phone row stops being a phone: deleted, or folded into another.
 *
 * They are one card because they are one decision - "this row is not a phone" - and
 * because the difference between them is the thing a parent has to understand before
 * choosing: a delete keeps the records and unbinds the row, a merge also names the
 * survivor so the identifiers stay findable. Both confirmations name what happens, not
 * just "are you sure": the source's queued commands are cancelled, its records stay, and
 * for a merge the survivor is named explicitly.
 *
 * Only shown when there is more than one phone to choose from for a merge, and never for
 * a row that is already a tombstone.
 *
 * @param {{csrf: string, familyId: string, device: any, familyDevices?: any[]}} opts
 */
export function childEntitySection({ csrf, familyId, device, familyDevices = [] }) {
  const tombstone = String(device?.tombstone_kind ?? "");
  if (tombstone !== "") return "";

  const rows = Array.isArray(familyDevices) ? familyDevices : [];
  // A revoked phone cannot be the survivor: nothing reactivates it, so both rows would stop
  // syncing. Tombstones are excluded for the same reason, one step further.
  const others = rows.filter((d) => {
    return d && d.id !== device.id && !d.tombstone_kind && d.enrollment_state !== "revoked";
  });
  const name = dangerConfirmationName(device.nickname, DANGER_FALLBACK_WORDS.remove);

  return `<details id="child-entity" class="danger-action">
  <summary>${t("body.w11b.device-danger.47")}</summary>
  <p class="meta">${t("body.w11b.device-danger.48")}</p>
  <form method="post" action="/f/${familyId}/devices/${device.id}/delete-child-entity" class="stack">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <p class="meta">${t("body.w11b.device-danger.49")}</p>
    <label for="delete-entity-confirm">${t("deviceDanger.typeToConfirm", { word: `<strong>${escapeHtml(name)}</strong>` })}</label>
    <input id="delete-entity-confirm" name="confirm" autocomplete="off" autocapitalize="none" spellcheck="false" required>
    <button type="submit" class="danger">${t("body.w11b.device-danger.50")}</button>
  </form>
  ${others.length === 0 ? `<p class="meta">${t("body.w11b.device-danger.54")}</p>` : ""}
  ${others.length !== 0
    ? `<form method="post" action="/f/${familyId}/devices/${device.id}/merge-child-entity" class="stack">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <p class="meta">${t("body.w11b.device-danger.51")}</p>
    <label for="merge-survivor">${t("body.w11b.device-danger.52")}</label>
    <select id="merge-survivor" name="survivor" required>${others
      .map(
        (d) =>
          `<option value="${escapeHtml(d.id)}">${escapeHtml(d.nickname || t("body.w11b.device-danger.25"))}${d.model ? ` (${escapeHtml(d.model)})` : ""}</option>`,
      )
      .join("")}</select>
    <label for="merge-entity-confirm">${t("deviceDanger.typeToConfirm", { word: `<strong>${escapeHtml(name)}</strong>` })}</label>
    <input id="merge-entity-confirm" name="confirm" autocomplete="off" autocapitalize="none" spellcheck="false" required>
    <button type="submit" class="danger">${t("body.w11b.device-danger.53")}</button>
  </form>`
    : ""}
</details>`;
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
  <form method="post" action="/f/${familyId}/devices/${device.id}/commands" class="stack" data-danger-confirm-form>
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <input type="hidden" name="kind" value="reset_device">
    <label for="reset-confirm">${t("deviceDanger.typeToConfirm", { word: `<strong>${escapeHtml(word)}</strong>` })}</label>
    <input id="reset-confirm" name="confirm" data-danger-confirm-input data-confirmation-value="${escapeHtml(word)}" autocomplete="off" autocapitalize="none" spellcheck="false" required>
    <button type="submit" data-danger-confirm-submit disabled>${t("body.w11b.device-danger.3")}</button>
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
    <label for="unenroll-confirm">${t("deviceDanger.typeToConfirm", { word: `<strong>${UNENROLL_CONFIRMATION}</strong>` })}</label>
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
  <form method="post" action="/f/${familyId}/devices/${device.id}/remove" class="stack" data-danger-confirm-form>
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <label for="remove-confirm">${t("deviceDanger.typeToConfirm", { word: `<strong>${escapeHtml(word)}</strong>` })}</label>
    <input id="remove-confirm" name="confirm" data-danger-confirm-input data-confirmation-value="${escapeHtml(word)}" autocomplete="off" autocapitalize="none" spellcheck="false" required>
    <button type="submit" data-danger-confirm-submit disabled>${t("deviceDanger.removeButton")}</button>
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
 * @param {{device: any, family: any, csrf: string, managed?: boolean, readOnly?: boolean, familyDevices?: any[]}} opts
 */
export function dangerZone({ device, family, csrf, managed = false, readOnly = false, familyDevices = [] }) {
  if (String(device.enrollment_state ?? "") === "revoked") return "";
  const actions = [
    managed && !readOnly ? unenrollSection({ csrf, familyId: family.id, device }) : "",
    readOnly ? "" : removeSection({ csrf, familyId: family.id, device }),
    readOnly ? "" : resetSection(device, csrf, family.id),
    // The two ways a row stops being a phone. Last, after the actions that keep it one:
    // a delete is not an alternative to a remove, it is what is left when the row is not
    // coming back.
    readOnly ? "" : childEntitySection({ csrf, familyId: family.id, device, familyDevices }),
  ].filter(Boolean);

  return `<section id="danger-zone" class="panel danger" aria-labelledby="danger-zone-heading">
  <h2 id="danger-zone-heading">${t("deviceDanger.heading")}</h2>
  <p class="meta">${t("body.w11b.device-danger.10")}</p>
  ${readOnly
    ? `<p class="meta">${t("deviceDanger.readOnlyNote")}</p>`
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
  const qr = code ? codeQr(code.code, t("deviceDanger.restoreQrLabel", { name: device.nickname })) : "";
  return `<h2>${t("deviceDanger.restoreHeading")}</h2>
<p class="meta">${t("body.w11b.device-danger.11")}</p>
${code
    ? `<div id="device-restore-code" class="notice ok" role="status"><p><strong>${t("body.w11b.device-danger.21")}</strong></p><div class="pair">
        ${qr}
        <div class="pair-words">
          <p class="restore-code">${escapeHtml(code.code)}</p>
          <p class="meta">${t("deviceDanger.restoreExpires", { time: escapeHtml(relativeTime(code.expiresAt)) })}</p>
        </div>
      </div></div>`
    : ""}
${code ? "" : `<form method="post" action="/f/${familyId}/devices/${device.id}/restore-code">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <button type="submit">${t("deviceDanger.generateRestoreButton")}</button>
</form>`}`;
}

/**
 * The devices a parent can pick a recovery target from, as a real list.
 *
 * Every row carries the four facts that identify a device and nothing that would let
 * two of them look the same: the family, the device id, the model and the nickname.
 * The radio's value is the device id, so the POST names exactly one row; there is no
 * text field to type a code into, and no "recover by code alone" shortcut, because a
 * code that is not bound to a chosen device is a pairing code with a different label.
 *
 * @param {any[]} devices
 * @param {string} familyId
 * @returns {string}
 */
export function recoveryTargetChooser(devices, familyId) {
  const rows = (Array.isArray(devices) ? devices : []).filter(Boolean);
  if (rows.length === 0) return `<p class="meta">${t("body.w11b.device-danger.23")}</p>`;
  return `<fieldset class="recovery-target">
  <legend>${t("body.w11b.device-danger.24")}</legend>
  ${rows
    .map(
      (d) => `<div class="recovery-target-row">
    <label>
      <input type="radio" name="target" value="${escapeHtml(d.id)}" required>
      <strong>${escapeHtml(d.nickname || t("body.w11b.device-danger.25"))}</strong>
      <span class="meta">${escapeHtml([d.model, d.enrollment_state].filter(Boolean).join(" · "))}</span>
      <span class="meta">${t("body.w11b.device-danger.26", { device: escapeHtml(d.id), family: escapeHtml(familyId) })}</span>
    </label>
  </div>`,
    )
    .join("\n  ")}
</fieldset>`;
}

/**
 * One server state, said as one sentence, with the tone it deserves.
 *
 * The RPC answers with `reused` (the same live code came back) or not (a new one was
 * minted), and a code can be expired, revoked or superseded, or refused because the
 * phone's install id belongs to another family. Each of those is a different thing for
 * the parent to do next, so each gets its own sentence rather than one generic "ok".
 *
 * @param {{status?: string, reason?: string}} state
 * @returns {{tone: string, heading: string, detail: string}}
 */
export function recoveryStateCopy(state) {
  const status = String(state?.status ?? "");
  switch (status) {
    case "reused":
      return {
        tone: "ok",
        heading: t("body.w11b.device-danger.27"),
        detail: t("body.w11b.device-danger.28"),
      };
    case "minted":
      return {
        tone: "ok",
        heading: t("body.w11b.device-danger.22"),
        detail: t("body.w11b.device-danger.29"),
      };
    case "expired":
      return {
        tone: "warn",
        heading: t("body.w11b.device-danger.30"),
        detail: t("body.w11b.device-danger.31"),
      };
    case "revoked":
      return {
        tone: "warn",
        heading: t("body.w11b.device-danger.32"),
        detail: t("body.w11b.device-danger.33"),
      };
    case "superseded":
      return {
        tone: "warn",
        heading: t("body.w11b.device-danger.34"),
        detail: t("body.w11b.device-danger.35"),
      };
    case "cross-family":
      return {
        tone: "bad",
        heading: t("body.w11b.device-danger.36"),
        detail: t("body.w11b.device-danger.37"),
      };
    case "refused":
      return {
        tone: "bad",
        heading: t("body.w11b.device-danger.38"),
        detail: t("body.w11b.device-danger.39"),
      };
    default:
      return { tone: "", heading: "", detail: "" };
  }
}

/**
 * Recovering an existing phone: pick the exact device, get one code, verify it is the
 * right one, and revoke it if it is not.
 *
 * Deliberately outside the Danger Zone and before it. Nothing here is destructive:
 * the code reconnects a reinstall to the device row that already exists, and the row,
 * its policy history and the phone's own stores survive. The destructive path is the
 * separate "Start over" below, behind its own typed confirmation, and the copy here
 * names the difference so the two are never read as one choice.
 *
 * @param {any} device the device whose page this is, or any member of the family
 * @param {any} code the one-shot RPC answer, decoded by `decodeRecoveryCode`
 * @param {string} familyId
 * @param {string} csrf
 * @param {{devices?: any[], state?: {status?: string, reason?: string}}} [opts]
 */
export function recoverySection(device, code, familyId, csrf, opts = {}) {
  const model = code?.model || device?.model || "";
  const nickname = code?.nickname || device?.nickname || "";
  const target = model ? `${nickname} (${model})` : nickname;
  const expires = code?.expires_at || code?.expiresAt || "";
  const qr = code ? codeQr(code.code, t("deviceDanger.recoveryQrLabel", { target })) : "";
  const copy = recoveryStateCopy(code ? { status: code.reused ? "reused" : "minted" } : opts.state ?? {});
  // The parent's path is one device at a time, chosen from a list. On a device page the
  // list is that device alone; the family overview offers every phone.
  const choices = Array.isArray(opts.devices) && opts.devices.length !== 0 ? opts.devices : device ? [device] : [];
  const chooser = recoveryTargetChooser(choices, familyId);
  const countdown = code
    ? `<p class="meta recovery-countdown" data-expires-at="${escapeHtml(expires)}">${t("deviceDanger.recoveryExpires", { time: escapeHtml(timeUntil(expires)), exact: timeElement(expires, t("deviceDanger.exactExpiry")) })}<span data-countdown data-enhance-only hidden></span></p>`
    : "";
  // What the code is bound to, so the parent can check it against the phone in her hand
  // before she reads it aloud. Computed last so the block sits beside the return.
  const details = code
    ? `<dl class="facts recovery-target-facts">
      <div><dt>${t("body.w11b.device-danger.40")}</dt><dd>${escapeHtml(familyId)}</dd></div>
      <div><dt>${t("body.w11b.device-danger.41")}</dt><dd>${escapeHtml(code.device_id || device?.id || "")}</dd></div>
      <div><dt>${t("body.w11b.device-danger.42")}</dt><dd>${escapeHtml(model || "—")}</dd></div>
      <div><dt>${t("body.w11b.device-danger.43")}</dt><dd>${escapeHtml(nickname || "—")}</dd></div>
    </dl>`
    : "";

  return `<h2>${t("body.w11b.device-danger.12")}</h2>
<p>${t("body.w11b.device-danger.13")}</p>
<p class="meta">${t("body.w11b.device-danger.45")}</p>
${copy.heading
    ? `<div id="device-recovery-code" class="notice ${escapeHtml(copy.tone)}" role="status">
  <p><strong>${escapeHtml(copy.heading)}</strong></p>
  <p>${escapeHtml(copy.detail)}</p>
  ${code
    ? `<div class="pair">
    ${qr}
    <div class="pair-words">
      <p class="restore-code">${escapeHtml(code.code)}</p>
      ${countdown}
    </div>
  </div>
  ${details}
  <p class="meta">${t("body.w11b.device-danger.17", { device: escapeHtml(code.device_id || device?.id || "") })}</p>`
    : ""}
</div>`
    : ""}
<form method="post" action="/f/${familyId}/devices/${escapeHtml(device?.id ?? "")}/recovery-code" class="stack" data-recovery-form>
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  ${chooser}
  <button type="submit">${code ? t("body.w11b.device-danger.18") : t("body.w11b.device-danger.19")}</button>
</form>
${code
    ? `<form method="post" action="/f/${familyId}/devices/${escapeHtml(device?.id ?? "")}/recovery-code" class="inline" data-recovery-replace>
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="replace" value="1">
  <button type="submit" class="secondary">${t("body.w11b.device-danger.20")}</button>
</form>
<form method="post" action="/f/${familyId}/devices/${escapeHtml(device?.id ?? "")}/recovery-code/revoke" class="inline" data-recovery-revoke>
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="confirm" value="revoke">
  <button type="submit" class="secondary danger">${t("body.w11b.device-danger.46")}</button>
</form>`
    : ""}`;
}
