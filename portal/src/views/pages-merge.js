// @ts-check
// The page a co-parent sees when two people edited the same policy at once.
//
// It is a real 409, not a sentence under a form: the document this parent was editing no
// longer exists as a single revision, and the honest answer is to show all three versions
// and let her choose per field. Everything the two edits did not collide on is already
// merged, so the page only asks about the fields where "keep mine" and "take theirs" are
// genuinely different futures.

import { t, tp } from "../i18n/index.js";
import { duration, escapeHtml } from "../lib/format.js";
import { prettifyPackage } from "../lib/usage.js";
import { badNotice } from "./copy.js";

/**
 * Human names for the fields a parent can actually collide on. Anything not here falls
 * back to the path itself, so a policy field added later is still mergeable — it just
 * reads like its JSON key instead of a sentence nobody wrote for it.
 */
const FIELD_LABEL_KEYS = Object.freeze({
  "rules.capture.screen_text_seconds": "merge.field.screenText",
  "rules.capture.app_open_seconds": "merge.field.appOpen",
  "rules.capture.usage_reseed_seconds": "merge.field.usageReseed",
  "rules.capture.sync_minutes": "merge.field.syncMinutes",
  "rules.capture.location_seconds": "merge.field.locationSeconds",
  "rules.capture.location_providers": "merge.field.locationProviders",
  "rules.collection.required": "merge.field.collectionRequired",
  "rules.exceptions": "merge.field.exceptions",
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
  const colField = escapeHtml(t("merge.colField"));
  const colCoParent = escapeHtml(t("merge.colCoParent"));
  const colYou = escapeHtml(t("merge.colYou"));
  const colKeep = escapeHtml(t("merge.colKeep"));
  const rows = conflicts
    .map((conflict, index) => {
      const field = describeField(conflict.path);
      return `<tr>
      <td data-label="${colField}"><strong>${escapeHtml(field.label)}</strong>
        <br><span class="meta">${escapeHtml(field.hint)}</span></td>
      <td data-label="${colCoParent}">${escapeHtml(formatValue(conflict.path, conflict.theirs))}</td>
      <td data-label="${colYou}">${escapeHtml(formatValue(conflict.path, conflict.mine))}</td>
      <td data-label="${colKeep}"><fieldset class="chips" aria-label="${escapeHtml(t("merge.keepAria", { field: field.label }))}">
        <div class="chips-row">
          <label class="chip"><input type="radio" name="merge_${index}" value="mine" checked><span>${t("merge.yours")}</span></label>
          <label class="chip"><input type="radio" name="merge_${index}" value="theirs"><span>${t("merge.theirs")}</span></label>
        </div>
      </fieldset></td>
    </tr>`;
    })
    .join("");

  const count = conflicts.length;
  return `
<h1>${t("body.pages-merge.1")}</h1>
${error ? badNotice(error) : ""}
<p class="lede">${tp("merge.lede", count, { device: escapeHtml(device.nickname) })}</p>
<p class="meta">${t("merge.revisionsMeta", {
    base: escapeHtml(String(baseRevision)),
    theirs: escapeHtml(String(theirsRevision)),
    next: escapeHtml(String(Number(theirsRevision) + 1)),
  })}</p>

<form method="post" action="${escapeHtml(action ?? `/f/${family.id}/devices/${device.id}/policy`)}" class="stack">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  ${Object.entries(hidden).map(([name, value]) => `<input type="hidden" name="${escapeHtml(name)}" value="${escapeHtml(String(value))}">`).join("")}
  <input type="hidden" name="mode" value="merge">
  <input type="hidden" name="section" value="${escapeHtml(section)}">
  <input type="hidden" name="merge_base" value="${escapeHtml(String(baseRevision))}">
  <input type="hidden" name="merge_theirs" value="${escapeHtml(String(theirsRevision))}">
  <input type="hidden" name="merge_mine" value="${escapeHtml(mineJson)}">

  <table class="table-cards">
    <thead><tr><th scope="col">${colField}</th><th scope="col">${colCoParent}</th><th scope="col">${colYou}</th><th scope="col">${colKeep}</th></tr></thead>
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
  const labelKeys = FIELD_LABEL_KEYS;
  const known = labelKeys[key];
  if (known) return { label: t(known), hint: key };

  if (path[0] === "rules" && path[1] === "apps" && typeof path[2] === "string") {
    const app = prettifyPackage(path[2]);
    if (path.length === 3) return { label: t("merge.field.wholeRule", { app }), hint: path[2] };
    const tail = path.slice(3).join(".");
    return {
      label: `${app} · ${tail === "daily_budget_seconds" ? t("merge.field.dailyLimit") : tail}`,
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
  if (value === undefined) return t("merge.value.notSet");
  const tail = path[path.length - 1];
  if (tail === "daily_budget_seconds" && Number.isFinite(Number(value))) {
    const minutes = Math.round(Number(value) / 60);
    return tp("merge.value.minutesPerDay", minutes);
  }
  if (tail.endsWith("_seconds") && Number.isFinite(Number(value))) {
    return duration(Number(value));
  }
  // A whole app rule: the row is the unit, so the value a parent compares is the number
  // in it, not the JSON that carries it.
  if (value && typeof value === "object" && !Array.isArray(value) && Number.isFinite(Number(value.daily_budget_seconds))) {
    const minutes = Math.round(Number(value.daily_budget_seconds) / 60);
    return tp("merge.value.minutesPerDay", minutes);
  }
  if (Array.isArray(value)) {
    if (value.length === 0) return t("merge.value.none");
    return value
      .map((entry) => (entry && typeof entry === "object" ? entry.kind ?? entry.package ?? JSON.stringify(entry) : String(entry)))
      .join(", ");
  }
  if (value && typeof value === "object") return JSON.stringify(value);
  if (value === true) return t("merge.value.on");
  if (value === false) return t("merge.value.off");
  if (value === null) return t("merge.value.notSet");
  return String(value);
}
