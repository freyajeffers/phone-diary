// @ts-check
// Status badges and the states they name.

import { escapeHtml } from "../lib/format.js";
import { t, tp } from "../i18n/index.js";
import { BADGE_SHAPES, iconSvg } from "../lib/icons.js";

/**
 * The shape a status badge's mark takes, as a tiny filled path.
 *
 * A separate element from the icon rather than a background image, because the
 * shape has to be in the accessibility tree's blind spot *and* in the printout:
 * `aria-hidden` on an inline SVG does both, while a CSS background would vanish in
 * forced-colors mode and a glyph from a font would drag in a font dependency.
 *
 * @param {keyof typeof BADGE_SHAPES} shape
 */
export function badgeShape(shape) {
  const mark = BADGE_SHAPES[shape];
  if (!mark) throw new Error(`unknown badge shape: ${shape}`);
  return (
    `<svg class="badge-shape" viewBox="0 0 12 12" width="10" height="10"` +
    ` aria-hidden="true" focusable="false"><path d="${mark.d}"/></svg>`
  );
}

/**
 * One state, said three ways at once: a shape, a glyph and a word.
 *
 * The word is the badge's text and the only thing a screen reader hears; the shape
 * and the glyph are `aria-hidden`, because repeating "warning triangle" before
 * "not on the phone yet" is noise, not information. What they buy is the reader who
 * cannot tell the amber from the sage: the triangle and the square are still
 * different shapes in a greyscale screenshot, in a monochrome print, and in
 * Windows High Contrast, which is the whole of WCAG 1.4.1.
 *
 * Colours are theme tokens on the tone's soft container — never a solid brand fill,
 * whose light-theme success pair measured 6.37:1 and would have made the AAA claim
 * false. `portal/test/badges-empty-states.test.mjs` walks all five themes x five
 * tones against a 7.74:1 floor.
 *
 * @param {{tone?: "ok"|"warn"|"bad"|"active"|"neutral", label: string, icon?: string}} opts
 */
export function statusBadge({ tone = "neutral", label, icon }) {
  const spec = BADGE_TONES[tone];
  if (!spec) throw new Error(`unknown badge tone: ${tone}`);
  // A badge is a word first. An empty or missing label would render a pill that says
  // "undefined" — a state invented by a caller's bug, on the page a parent trusts.
  if (typeof label !== "string" || label.trim() === "") {
    throw new Error("a status badge needs a label");
  }
  const glyph = icon ?? spec.icon;
  return (
    `<span class="badge badge-${tone}" data-shape="${spec.shape}">` +
    `${badgeShape(spec.shape)}${iconSvg(glyph)}` +
    `<span class="badge-label">${escapeHtml(label)}</span></span>`
  );
}

/**
 * The five tones, and the shape and glyph each one owns.
 *
 * Shape and tone are one-to-one on purpose: a test asserts that no two tones share a
 * shape, so "triangle" always means "look at this" no matter which page it is on.
 * The icons are the semantic ones — a tick, a warning triangle, a cross, a shield —
 * rather than a generic dot per colour.
 */
export const BADGE_TONES = Object.freeze({
  ok: Object.freeze({ shape: "circle", icon: "check" }),
  warn: Object.freeze({ shape: "triangle", icon: "alert" }),
  bad: Object.freeze({ shape: "square", icon: "cross" }),
  active: Object.freeze({ shape: "diamond", icon: "shield" }),
  // The hourglass, not the clock: a clock's face is a circle, and beside the circle
  // badge it read as two circles with a dash between them. The silhouette has to be
  // unmistakable on its own, so the neutral glyph is the one that is not round.
  neutral: Object.freeze({ shape: "bar", icon: "hourglass" }),
});

/**
 * The badge tone for a pill class that predates badges.
 *
 * The `.pill` vocabulary is older and coarser than the badge vocabulary — it has
 * `stale` and an empty string where a badge has `warn` and `neutral` — and it is
 * still used for inline labels that carry no state (a count, a disclosure). This map
 * is the one place the two vocabularies are bridged, so a status that was `active`
 * becomes a badge with a shape and a glyph rather than a differently-coloured pill.
 *
 * @type {Readonly<Record<string, "ok"|"warn"|"bad"|"active"|"neutral">>}
 */
export const BADGE_TONE_FOR_PILL = Object.freeze({
  "": "neutral",
  active: "ok",
  warn: "warn",
  stale: "warn",
  bad: "bad",
});

/**
 * A status badge from a legacy pill class and its label.
 *
 * @param {string} label @param {string} pillTone
 */
export function pillBadge(label, pillTone) {
  return statusBadge({ tone: BADGE_TONE_FOR_PILL[pillTone] ?? "neutral", label });
}

/**
 * The count of waiting asks, as a pill inside the Requests link.
 *
 * A child who is waiting is the one thing on the portal that needs an answer rather
 * than a reading, and before this the only page that said so was the one she had to
 * open first. The number now travels in the frame, so it is on every family page.
 *
 * The digits are hidden from the assistive tree and the sentence behind them is not:
 * read literally the link would be "Requests 2 (2 pending)", the same number twice.
 * Sighted speech-input users still get "Requests" as the start of the visible label,
 * which is what WCAG 2.5.3 asks for.
 *
 * Zero renders nothing at all — a pill reading 0 is a badge about a problem that does
 * not exist, and it would sit in the header of every quiet day.
 *
 * @param {number} count
 */
export function requestsBadge(count) {
  const n = Number(count);
  // A count is a whole number no smaller than one. A fraction would be a bug upstream,
  // and rounding it into a badge would turn that bug into a plausible-looking figure.
  if (!Number.isInteger(n) || n < 1) return "";
  // The space before the pill separates the two visible parts; the spoken sentence
  // follows the hidden digits directly, so the link is read "Requests (2 pending)". The
  // count goes through CLDR because a language with more than two forms would otherwise
  // read the English `other` sentence beside a number that needs a different one.
  return ` <span class="pill" aria-hidden="true">${n}</span><span class="sr-only">(${escapeHtml(tp("shell.pending", n))})</span>`;
}

/**
 * "named by the phone" — the name is the child's, not the parent's.
 *
 * A child can rename her own handset, and that stays possible (the default is a model
 * string, useless when a family has two). What the parent must not have to infer is whose
 * word "old phone" is.
 *
 * The explanation is a `<details>` rather than a `title` tooltip: a tooltip is reachable
 * by a mouse and by nothing else — no keyboard focus, no touch, no screen reader — and
 * this is the one pill on the page whose meaning is not obvious from its words. It is a
 * block element, so it renders after the heading rather than inside it.
 */
export function namedByPill(device) {
  if (device?.nickname_set_by !== "child") return "";
  return ` <details class="pill-note">
  <summary><span class="pill warn">${t("badge.namedByPhone")}</span></summary>
  <p class="meta">${t("badge.namedByPhoneNote")}</p>
</details>`;
}

/**
 * Whether this app can put the time-limit switch back on by itself — the third fact on
 * the summary card.
 *
 * The distinction a parent needs: an ordinary install can only report that limits are off, a
 * managed phone can re-enable them. Naming which one they have is the difference between a
 * warning they can act on and one they cannot.
 *
 * It reads as the value of a <dt>/<dd> pair, so it returns the sentence rather than a
 * paragraph: the fact's `<dd>` is the block. It used to sit five sections down, under the
 * pause controls, where a parent had already decided the page said nothing about it.
 *
 * @param {any} device
 * @param {any} family
 */
export function guardStanding(device, family, demo = false) {
  const revoked = String(device.enrollment_state ?? "") === "revoked";
  if (revoked) {
    return `${statusBadge({ tone: "bad", label: "removed" })} This phone was removed from the family. Its synced history remains readable, but it no longer receives commands.`;
  }
  const managed = String(device.info?.device_owner ?? "") === "true";
  const href = `/f/${family.id}/devices/${device.id}/owner`;
  // On `/demo` there is no owner page to open: the family is invented, so the link would
  // be one more control that lands on sign-in. The sentence is the part a parent is
  // reading for, and it stays exactly as it is.
  const details = demo
    ? ""
    : managed
      ? ` <a href="${href}">Details</a>`
      : ` <a href="${href}">Make limits enforceable</a>`;
  return managed
    ? `${statusBadge({ tone: "active", label: "managed phone" })} Limits that are switched off are switched back on by the app, and the child sees that it happened.${details}`
    : `${statusBadge({ tone: "warn", label: "not managed" })} Anyone can switch time limits off in Settings, and the app can only report it.${details}`;
}

/** @type {Record<string, [string, string]>} */
export const policyLabel = {
  // `policy_state` is what the DEVICE has applied, not what the parent published. The
  // old label said "no limits yet" beside "Revision 1 · published a minute ago", which
  // reads as "your limit vanished" during the minutes before the phone checks in.
  none: ["not applied yet", "warn"],
  active: ["policy active", "active"],
  stale: ["policy stale", "stale"],
  rejected: ["policy rejected", "bad"],
};
