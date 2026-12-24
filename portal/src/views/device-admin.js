// @ts-check
// The user-space device-admin observation, as one fact on the device page.
//
// The phone reports what Android itself says: whether it is the device owner, whether an
// admin component is active, and when it saw that admin switch off. The server derives
// the closed-list state from those booleans, so this module only reads the row it was
// handed and never invents a state of its own.
//
// Three things must stay separate, because a page that merges them lies:
//
//   * Removal deterrence (whether Android asks before the app is removed or switched
//     off) is not enforcement (whether time limits are applied). Turning deterrence off
//     does not turn limits off. Saying the second when only the first changed tells a
//     parent to act on something false.
//   * A device owner blocks removal without being an active admin, so `owner` is not
//     `active`, and neither is "no active admin".
//   * A phone that has never reported the capability has no state. Omitting the fact is
//     the honest rendering: a row would be an inference the phone did not make.

import { absoluteTime, escapeHtml } from "../lib/format.js";
import { t } from "../i18n/index.js";
import { statusBadge } from "./badges.js";

export const DEVICE_ADMIN_CAPABILITY = "device_admin";

/**
 * The one `device_admin` row the phone sent, or null.
 *
 * @param {any[] | null | undefined} capabilities
 * @returns {any} the row, or null when the phone has not reported this capability
 */
export function deviceAdminRow(capabilities) {
  for (const row of capabilities ?? []) {
    if (row?.capability === DEVICE_ADMIN_CAPABILITY) return row;
  }
  return null;
}

/**
 * The three states the server accepts for this capability, and what each one is.
 *
 * The tone and label are the badge; the sentence is the whole claim. `owner` gets its
 * own sentence because "Android will ask" is false for an owner — Android does not ask,
 * it blocks — and collapsing the two would be the same error as claiming limits are
 * unenforced.
 *
 * @type {Readonly<Record<string, {tone: "ok" | "warn" | "bad" | "active" | "neutral", labelKey: string, sentenceKey: string}>>}
 */
const STATES = Object.freeze({
  owner: {
    tone: "active",
    labelKey: "body.w11b.device-admin.owner.label",
    sentenceKey: "body.w11b.device-admin.owner",
  },
  active: {
    tone: "active",
    labelKey: "body.w11b.device-admin.active.label",
    sentenceKey: "body.w11b.device-admin.active",
  },
  inactive: {
    tone: "warn",
    labelKey: "body.w11b.device-admin.inactive.label",
    sentenceKey: "body.w11b.device-admin.inactive",
  },
});

/**
 * The fact, or an empty string when the phone has not reported the capability.
 *
 * An empty string is a real answer here: the fact list is a list of what the phone said,
 * and a fourth row reading "not reported" on every ordinary phone would teach a parent to
 * skip it. The page still shows the guard, which is a different fact with a different
 * source.
 *
 * @param {any[] | null | undefined} capabilities
 * @returns {string} the `<div>` for one `<dt>`/`<dd>` pair, or "" when there is no state
 */
export function deviceAdminFact(capabilities) {
  const row = deviceAdminRow(capabilities);
  if (!row) return "";

  const state = String(row.state ?? "");
  const spec = STATES[state];
  // A state the server does not know is not a state to display. Rendering it as "inactive"
  // would turn an unrecognised report into a claim about the phone.
  if (!spec) return "";

  const deactivatedAt = row.payload?.deactivatedAt;
  const deactivated =
    state === "inactive" && typeof deactivatedAt === "string" && deactivatedAt !== ""
      ? ` <span class="meta">${escapeHtml(t("body.w11b.device-admin.switchedOff", { when: absoluteTime(deactivatedAt) }))}</span>`
      : "";

  return `<div>
    <dt>${escapeHtml(t("body.w11b.device-admin.label"))}</dt>
    <dd>${statusBadge({ tone: spec.tone, label: t(spec.labelKey) })} ${escapeHtml(t(spec.sentenceKey))}${deactivated}</dd>
  </div>`;
}