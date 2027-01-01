// @ts-check
// The page a co-parent sees when two people edited the same policy at once.
//
// It is a real 409, not a sentence under a form: the document this parent was editing no
// longer exists as a single revision, and the honest answer is to show all three versions
// and let her choose per field. Everything the two edits did not collide on is already
// merged, so the page only asks about the fields where "keep mine" and "take theirs" are
// genuinely different futures.

import { t } from "../i18n/index.js";
import { duration, escapeHtml } from "../lib/format.js";
import { prettifyPackage } from "../lib/usage.js";
import { badNotice } from "./copy.js";

/**
 * Human names for the fields a parent can actually collide on. Anything not here falls
 * back to the path itself, so a policy field added later is still mergeable — it just
 * reads like its JSON key instead of a sentence nobody wrote for it.
 */
const FIELD_LABELS = Object.freeze({
  "rules.capture.screen_text_seconds": "Screen text interval",
  "rules.capture.app_open_seconds": "App open interval",
  "rules.capture.usage_reseed_seconds": "Usage re-read interval",
  "rules.capture.sync_minutes": "Check-in interval",
  "rules.capture.location_seconds": "Location interval",
  "rules.capture.location_providers": "Location sources",
  "rules.collection.required": "What the policy requires collected",
  "rules.exceptions": "Exceptions",
});

/**
 * @param {{device: any, family: any, csrf: string, conflicts?: any[], baseRevision?: number, theirsRevision?: number, mineJson?: string, section?: string, error?: string}} opts
 */
export function policyMergePage({
  device,
  family,
  csrf,
  conflicts = [],
  baseRevision = 0,
  theirsRevision = 0,
  mineJson = "{}",
  section = "limits",
  error = "",
  action,
  hidden = {},
}) {
  const rows = conflicts
    .map((conflict, index) => {
      const field = describeField(conflict.path);
      return `<tr>
      <td data-label="Field"><strong>${escapeHtml(field.label)}</strong>
        <br><span class="meta">${escapeHtml(field.hint)}</span></td>
      <td data-label="Co-parent">${escapeHtml(formatValue(conflict.path, conflict.theirs))}</td>
      <td data-label="You">${escapeHtml(formatValue(conflict.path, conflict.mine))}</td>
      <td data-label="Keep"><fieldset class="chips" aria-label="Keep which value for ${escapeHtml(field.label)}">
        <div class="chips-row">
          <label class="chip"><input type="radio" name="merge_${index}" value="mine" checked><span>Yours</span></label>
          <label class="chip"><input type="radio" name="merge_${index}" value="theirs"><span>Theirs</span></label>
        </div>
      </fieldset></td>
    </tr>`;
    })
    .join("");

  const count = conflicts.length;
  return `
<h1>${t("body.pages-merge.1")}</h1>
${error ? badNotice(error) : ""}
<p class="lede">Somebody else published these limits while you were editing
${escapeHtml(device.nickname)}. Nothing has been lost: the changes you made to fields they
did not touch are already combined with theirs, and both of your values are below for the
${count === 1 ? "one field" : `${count} fields`} you both changed.</p>
<p class="meta">You started from revision ${escapeHtml(String(baseRevision))}; they published
revision ${escapeHtml(String(theirsRevision))}. Publishing here makes revision
${escapeHtml(String(Number(theirsRevision) + 1))}.</p>

<form method="post" action="${escapeHtml(action ?? `/f/${family.id}/devices/${device.id}/policy`)}" class="stack">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  ${Object.entries(hidden).map(([name, value]) => `<input type="hidden" name="${escapeHtml(name)}" value="${escapeHtml(String(value))}">`).join("")}
  <input type="hidden" name="mode" value="merge">
  <input type="hidden" name="section" value="${escapeHtml(section)}">
  <input type="hidden" name="merge_base" value="${escapeHtml(String(baseRevision))}">
  <input type="hidden" name="merge_theirs" value="${escapeHtml(String(theirsRevision))}">
  <input type="hidden" name="merge_mine" value="${escapeHtml(mineJson)}">

  <table class="table-cards">
    <thead><tr><th scope="col">Field</th><th scope="col">Co-parent</th><th scope="col">You</th><th scope="col">Keep</th></tr></thead>
    <tbody>${rows}</tbody>
  </table>

  <div class="row policy-actions">
    <button type="submit">${t("body.pages-merge.2")}</button>
    <a href="/f/${family.id}/devices/${device.id}/policy">${t("body.pages-merge.3")}</a>
  </div>
</form>

<p class="meta">${t("body.pages-merge.4")}</p>`;
}

/**
 * @param {string[]} path
 * @returns {{label: string, hint: string}}
 */
function describeField(path) {
  const key = path.join(".");
  /** @type {Record<string, string>} */
  const labels = FIELD_LABELS;
  const known = labels[key];
  if (known) return { label: known, hint: key };

  if (path[0] === "rules" && path[1] === "apps" && typeof path[2] === "string") {
    const app = prettifyPackage(path[2]);
    if (path.length === 3) return { label: `${app} · the whole rule`, hint: path[2] };
    const tail = path.slice(3).join(".");
    return {
      label: `${app} · ${tail === "daily_budget_seconds" ? "daily limit" : tail}`,
      hint: path[2],
    };
  }

  const human = path
    .map((part) => part.replace(/_/g, " "))
    .filter((part) => part !== "rules")
    .join(" · ");
  return { label: human, hint: key };
}

/**
 * The value as a parent reads it, not as JSON writes it.
 *
 * @param {string[]} path
 * @param {unknown} value
 * @returns {string}
 */
function formatValue(path, value) {
  if (value === undefined) return "Not set";
  const tail = path[path.length - 1];
  if (tail === "daily_budget_seconds" && Number.isFinite(Number(value))) {
    const minutes = Math.round(Number(value) / 60);
    return minutes === 1 ? "1 minute a day" : `${minutes} minutes a day`;
  }
  if (tail.endsWith("_seconds") && Number.isFinite(Number(value))) {
    return duration(Number(value));
  }
  // A whole app rule: the row is the unit, so the value a parent compares is the number
  // in it, not the JSON that carries it.
  if (value && typeof value === "object" && !Array.isArray(value) && Number.isFinite(Number(value.daily_budget_seconds))) {
    const minutes = Math.round(Number(value.daily_budget_seconds) / 60);
    return minutes === 1 ? "1 minute a day" : `${minutes} minutes a day`;
  }
  if (Array.isArray(value)) {
    if (value.length === 0) return "None";
    return value
      .map((entry) => (entry && typeof entry === "object" ? entry.kind ?? entry.package ?? JSON.stringify(entry) : String(entry)))
      .join(", ");
  }
  if (value && typeof value === "object") return JSON.stringify(value);
  if (value === true) return "On";
  if (value === false) return "Off";
  if (value === null) return "Not set";
  return String(value);
}
