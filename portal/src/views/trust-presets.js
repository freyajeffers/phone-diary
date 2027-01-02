// @ts-check
// The trust-level panel: the ladder, the preview of what a rung would change, and the
// graduation archive links.
//
// It sits outside the advanced editor's form on purpose. A button inside that form would
// submit the whole document as a publish in the same click, and a preset is a draft, not a
// decision — the parent presses Publish after reading the change list.

import { t } from "../i18n/index.js";
import { escapeHtml } from "../lib/format.js";
import { STARTER_TEMPLATES, TRUST_LEVELS, trustLevel } from "../lib/trust-presets.js";

/**
 * @param {{familyId: string, deviceId: string, csrf: string, currentLevel?: string, preview?: {level: any, changes: Array<{path: string, sentence: string, before: any, after: any}>} | null}} opts
 * @returns {string}
 */
export function trustLevelSection({ familyId, deviceId, csrf, currentLevel = "", preview = null }) {
  const current = trustLevel(currentLevel);
  const previewId = preview?.level?.id ?? "";
  const buttons = TRUST_LEVELS.map(
    (level) => `<button type="submit" name="level" value="${escapeHtml(level.id)}"${
      level.id === currentLevel ? ` aria-describedby="trust-current-${escapeHtml(level.id)}"` : ""
    }>Preview “${escapeHtml(level.name)}”</button>`,
  ).join("\n      ");

  const descriptions = TRUST_LEVELS.map(
    (level) => `<li id="trust-current-${escapeHtml(level.id)}"><strong>${escapeHtml(level.name)}</strong>${
      level.id === currentLevel ? ` <span class="pill">Current</span>` : ""
    } — ${escapeHtml(level.summary)}</li>`,
  ).join("\n    ");

  const changes = preview && preview.changes.length > 0
    ? `<div class="notice">
    <p><strong>${escapeHtml(preview.level.name)}</strong> would change ${preview.changes.length === 1 ? "one setting" : `${preview.changes.length} settings`}. Nothing has been published yet.</p>
    <ul class="list-plain">${preview.changes
      .map((change) => `<li><span class="meta">${escapeHtml(change.path)}</span> ${escapeHtml(change.sentence)}</li>`)
      .join("\n      ")}</ul>
    <p class="meta">${t("body.trust-presets.1")}</p>
  </div>`
    : preview
      ? `<div class="notice"><p>“${escapeHtml(preview.level.name)}” needs no setting changes; it only records the level. Nothing has been published yet.</p></div>`
      : "";

  const archived = previewId === "graduated" || currentLevel === "graduated"
    ? `<div class="stack">
    <h3>Graduation archive</h3>
    <p class="meta">${t("body.trust-presets.2")}</p>
    <ul class="list-plain">
      <li><a href="/f/${escapeHtml(familyId)}/devices/${escapeHtml(deviceId)}/export?format=csv">Diary as CSV</a></li>
      <li><a href="/f/${escapeHtml(familyId)}/devices/${escapeHtml(deviceId)}/export?format=json">Diary as JSON</a></li>
      <li><a href="/f/${escapeHtml(familyId)}/devices/${escapeHtml(deviceId)}/owner">${t("body.trust-presets.3")}</a></li>
    </ul>
    <p class="meta">${t("body.trust-presets.4")}</p>
  </div>`
    : "";

  return `<section class="card" aria-labelledby="trust-level-heading">
  <h2 id="trust-level-heading">Trust level</h2>
  <p class="meta">${current ? `Now: <strong>${escapeHtml(current.name)}</strong>.` : "No level is set for this phone yet."}</p>
  <ul class="list-plain">
    ${descriptions}
  </ul>
  <form method="post" action="/f/${escapeHtml(familyId)}/devices/${escapeHtml(deviceId)}/policy/preset" class="row">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    ${buttons}
  </form>
  ${changes}
  ${archived}
</section>`;
}

/**
 * Starter policy templates panel for the Limits page.
 *
 * Expanded by default when a phone has no app limits yet, and collapsed inside a
 * `<details>` disclosure when limits already exist (opening automatically when a
 * template preview is active). Sits outside the Limits publish form so previewing
 * never publishes automatically.
 *
 * @param {{
 *   familyId: string,
 *   deviceId: string,
 *   csrf: string,
 *   currentLevel?: string,
 *   collapsed?: boolean,
 *   preview?: {template: any, level: any, changes: Array<{path: string, sentence: string, before: any, after: any}>, bedtime?: {start: string, end: string} | null, noAppsYet?: boolean} | null,
 * }} opts
 * @returns {string}
 */
export function starterTemplatesSection({
  familyId,
  deviceId,
  csrf,
  currentLevel = "",
  collapsed = false,
  preview = null,
}) {
  const buttons = STARTER_TEMPLATES.map(
    (template) => `<button type="submit" name="template" value="${escapeHtml(template.id)}">Preview “${escapeHtml(template.name)}”</button>`,
  ).join("\n      ");

  const descriptions = STARTER_TEMPLATES.map(
    (template) => `<li><strong>${escapeHtml(template.name)}</strong> (${escapeHtml(template.audience)})${
      template.id === currentLevel ? ` <span class="pill">Current</span>` : ""
    } — ${escapeHtml(template.summary)}</li>`,
  ).join("\n    ");

  let previewHtml = "";
  if (preview) {
    const headline = preview.changes.length > 0
      ? `<p><strong>${escapeHtml(preview.template.name)}</strong> would change ${preview.changes.length === 1 ? "one setting" : `${preview.changes.length} settings`}. Nothing has been published yet.</p>
    <ul class="list-plain">${preview.changes
      .map((change) => `<li><span class="meta">${escapeHtml(change.path)}</span> ${escapeHtml(change.sentence)}</li>`)
      .join("\n      ")}</ul>`
      : `<p>“${escapeHtml(preview.template.name)}” matches the settings already in force. Nothing has been published yet.</p>`;
    previewHtml = `<div class="notice" role="status">
    ${headline}
    ${preview.noAppsYet ? `<p class="meta">${t("body.trust-presets.starter.noApps")}</p>` : ""}
    <p class="meta">${t("body.trust-presets.starter.review")}</p>
  </div>`;
  }

  const inner = `<p class="meta">${t("body.trust-presets.starter.intro")}</p>
  <ul class="list-plain">
    ${descriptions}
  </ul>
  <form method="post" action="/f/${escapeHtml(familyId)}/devices/${escapeHtml(deviceId)}/policy/preset" class="row">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <input type="hidden" name="section" value="limits">
    ${buttons}
  </form>
  ${previewHtml}`;

  if (collapsed) {
    return `<details class="card"${preview ? " open" : ""}>
  <summary>Starter templates</summary>
  <div class="stack">
    ${inner}
  </div>
</details>`;
  }

  return `<section class="card stack" aria-labelledby="starter-templates-heading">
  <h2 id="starter-templates-heading">Starter templates</h2>
  ${inner}
</section>`;
}
