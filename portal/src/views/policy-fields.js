// @ts-check
// Field names, drafts, problems and the bedroom bar shared by both policy editors.

import { t } from "../i18n/index.js";
import { accessibleDuration, escapeHtml, relativeTime } from "../lib/format.js";
import {
  clockMinutes,
  dailyWindowCrossesMidnight,
  dailyWindowMinutes,
} from "../lib/policy-editor.js";
import { statusBadge } from "./badges.js";
import { rejectionSentence } from "./copy.js";

/** A day, in minutes. */
export const DAY_MINUTES = 24 * 60;

/** The policy document, with the shape the editor expects. */
export function policyBody(revision) {
  return revision?.body ?? {
    rules: { apps: [], exceptions: [{ kind: "emergency_calling" }] },
    bedtime: { start: "21:00", end: "07:00" },
  };
}

/**
 * Each app's daily budget, in seconds, from the policy the phone is being asked to apply.
 *
 * Only a positive budget is a limit. `0` closes an app for the day rather than allowing it,
 * and a rule with no `daily_budget_seconds` is "Unlimited" — neither is a number a chart can
 * compare foreground time against, and treating either as one would draw a limit the policy
 * does not have.
 *
 * @param {any} revision
 * @returns {Map<string, number>}
 */
export function appBudgets(revision) {
  /** @type {Map<string, number>} */
  const budgets = new Map();
  const apps = policyBody(revision)?.rules?.apps;
  if (!Array.isArray(apps)) return budgets;
  for (const app of apps) {
    const pkg = String(app?.package ?? "");
    const seconds = Math.round(Number(app?.daily_budget_seconds));
    if (pkg && Number.isFinite(seconds) && seconds > 0) budgets.set(pkg, seconds);
  }
  return budgets;
}

/** What is in force versus what was published — the gap is invisible without words. */
export function inForceSentence(policy, revision, ack) {
  const current = Number(policy?.current_revision ?? revision?.revision ?? 0);
  if (current === 0) return `<p class="meta">${t("body.w11b.policy-fields.1")}</p>`;
  if (ack && Number(ack.revision) >= current && ack.result === "applied") {
    // The human sentence leads; the revision stays in the line because a parent may be
    // asked "which one?" by support, and because the device page's own test reads it.
    return `<p class="meta" role="status">${statusBadge({ tone: "ok", label: t("policyFields.status.inForce") })} ${t("policyFields.inForce.applied", { time: escapeHtml(relativeTime(ack.acknowledged_at)), revision: String(current) })}</p>`;
  }
  if (ack && Number(ack.revision) >= current && ack.result === "rejected") {
    const why = rejectionSentence(ack.reason_code);
    return `<p class="meta" role="status">${statusBadge({ tone: "bad", label: t("policyFields.status.rejected") })} ${t("policyFields.inForce.rejected", { time: escapeHtml(relativeTime(ack.acknowledged_at)), reason: escapeHtml(why) })}</p>`;
  }
  return `<p class="meta" role="status">${statusBadge({ tone: "warn", label: t("policyFields.status.pending") })} ${revision?.published_at ? t("policyFields.inForce.pendingWithTime", { revision: String(current), time: escapeHtml(relativeTime(revision.published_at)) }) : t("policyFields.inForce.pending", { revision: String(current) })}</p>`;
}

/**
 * One field as the form posted it, or `null` when the form did not carry it.
 *
 * `draft` is the body of a refused publish (`c.get("formBody")`). Rendering from it is
 * what keeps a parent's typed number on the page after the server refused it: the policy
 * document does not contain a value that failed its range, so reading only the document
 * would show the old number beside the sentence complaining about the new one.
 *
 * @param {{get?: (name: string) => unknown} | null | undefined} draft
 * @param {string} name
 * @returns {string | null}
 */
export function draftValue(draft, name) {
  if (!draft || typeof draft.get !== "function") return null;
  const value = draft.get(name);
  return value === null || value === undefined ? null : String(value);
}

/**
 * Every value the form posted under `name`.
 *
 * @param {{getAll?: (name: string) => unknown[]} | null | undefined} draft
 * @param {string} name
 * @returns {string[]}
 */
export function draftValues(draft, name) {
  if (!draft || typeof draft.getAll !== "function") return [];
  return (draft.getAll(name) ?? []).map((value) => String(value));
}

/**
 * The problem a field has, if any.
 *
 * @param {ReadonlyArray<any>} problems
 * @param {string} field
 * @returns {{field: string, message: string} | null}
 */
export function fieldProblem(problems, field) {
  if (!Array.isArray(problems)) return null;
  return problems.find((problem) => problem && typeof problem === "object" && problem.field === field) ?? null;
}

/** @param {{field: string, message: string} | null} problem @param {string} field */
export function fieldErrorHtml(problem, field) {
  return problem
    ? `<span class="field-error" id="${field}-error">${escapeHtml(problem.message)}</span>`
    : "";
}

/**
 * `aria-invalid` and every id that describes a field, in one attribute.
 *
 * A field can be described by the sentence that refused it *and* by the hint that says
 * what it wants, and `aria-describedby` is a single attribute: writing it twice keeps
 * only the last one, so the refused number would lose its hint, or the hint would swallow
 * the refusal. One helper writes both, in the order a reader should hear them.
 *
 * @param {{field: string, message: string} | null} problem
 * @param {string} field
 * @param {ReadonlyArray<string>} [hints] ids of the hint sentences beside the field
 */
export function fieldAria(problem, field, hints = []) {
  const ids = [...(problem ? [`${field}-error`] : []), ...hints].filter(Boolean);
  return `${problem ? ` aria-invalid="true"` : ""}${ids.length ? ` aria-describedby="${ids.join(" ")}"` : ""}`;
}

/**
 * The sentence a field points at with `aria-describedby`.
 *
 * @param {string} id
 * @param {string} text
 */
export function hintHtml(id, text) {
  return `<span class="meta field-hint" id="${id}">${escapeHtml(text)}</span>`;
}

/** How the advanced page words each interval: the unit is part of the question. */
/** @type {Readonly<Record<string, string>>} */
const CAPTURE_FIELD_LABEL_KEYS = Object.freeze({
  capture_screen_text: "policyFields.capture.screenText",
  capture_app_open: "policyFields.capture.appOpen",
  capture_usage_reseed: "policyFields.capture.usageReseed",
  capture_sync: "policyFields.capture.sync",
});

/** @param {string} name @param {string} fallback */
export function captureFieldLabel(name, fallback) {
  const key = CAPTURE_FIELD_LABEL_KEYS[name];
  return key ? t(key) : fallback;
}

/**
 * What a pair of clock times adds up to, in words.
 *
 * "21:00 to 07:00" looks backwards, and that is exactly the pair a parent second-guesses
 * before saving it. The sentence says whether the window crosses midnight and how long it
 * lasts, so the form answers the question instead of leaving the reader to work it out.
 * A window that is blank, half-typed or degenerate gets no sentence: there is no length
 * to report, and the field's own problem says why.
 *
 * @param {{start: string, end: string}} window
 * @param {string} label
 * @param {string} id
 */
export function dayWindowSentence(window, label, id) {
  const minutes = dailyWindowMinutes(window);
  if (minutes === null) return "";
  const crossing = dailyWindowCrossesMidnight(window);
  const span = accessibleDuration(minutes * 60).label;
  return `<p class="meta" id="${id}">${crossing
    ? t("policyFields.dayWindowCrossing", { label: escapeHtml(label), start: escapeHtml(window.start), end: escapeHtml(window.end), span: escapeHtml(span) })
    : t("policyFields.dayWindow", { label: escapeHtml(label), start: escapeHtml(window.start), end: escapeHtml(window.end), span: escapeHtml(span) })}</p>`;
}

/**
 * The day as twenty-four cells, with the window painted across them.
 *
 * A bedtime of 21:00 to 07:00 is the one setting on this page whose shape a reader has
 * to work out from two numbers that look backwards, and the sentence below it says the
 * length in words. This is the same fact seen at once: a run of night across a day.
 *
 * The hours are written here rather than computed in the stylesheet, because the server
 * already knows both clock times. The coloured ruler is decorative; the ordered list beside
 * it is visually clipped but remains in the accessibility tree, so every one-hour segment
 * has a spoken equivalent rather than asking a reader to infer a colour.
 *
 * @param {{start?: string, end?: string}} window
 */
export function bedtimeBar(window) {
  const minutes = dailyWindowMinutes(window);
  const start = clockMinutes(window?.start);
  if (minutes === null || start === null) return "";
  const hours = Array.from({ length: 24 }, (_, hour) => {
    const inside = (hour * 60 - start + DAY_MINUTES) % DAY_MINUTES < minutes;
    const startLabel = `${String(hour).padStart(2, "0")}:00`;
    const endLabel = hour === 23 ? "24:00" : `${String(hour + 1).padStart(2, "0")}:00`;
    return { inside, startLabel, endLabel };
  });
  const cells = hours.map(({ inside }) => (inside ? `<span class="night"></span>` : `<span></span>`)).join("");
  const schedule = hours
    .map(({ inside, startLabel, endLabel }) => `<li>${startLabel}–${endLabel}: ${inside ? t("policyFields.bedtimeBar.bedtime") : t("policyFields.bedtimeBar.daytime")}</li>`)
    .join("");
  return `<figure class="bedtime-figure" aria-describedby="bedtime-window">
      <div class="bedtime-bar" aria-hidden="true">${cells}</div>
      <p class="bedtime-axis" aria-hidden="true"><span>00:00</span><span>06:00</span><span>12:00</span><span>18:00</span><span>24:00</span></p>
      <ol class="sr-only" aria-label="${escapeHtml(t("policyFields.bedtimeBar.ariaLabel"))}">${schedule}</ol>
    </figure>`;
}
