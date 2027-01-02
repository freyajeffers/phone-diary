// @ts-check
// Guided post-pairing policy setup wizard (3 steps, zero-JS HTML forms).
//
// Every step carries a "Skip for now" link back to the Family Overview so a parent is
// never trapped in onboarding, and every POST form carries the double-submit CSRF token.

import { t } from "../i18n/index.js";
import { escapeHtml } from "../lib/format.js";
import { APP_BUDGET_EXACT, APP_BUDGET_PRESETS, BEDTIME_WINDOW } from "../lib/policy-editor.js";
import { blockingFindings } from "../lib/policy-linter.js";
import { SETUP_POSTURES } from "../lib/setup-wizard.js";
import { badNotice } from "./copy.js";
import { deviceNavigation } from "./frame.js";
import { fieldAria, fieldErrorHtml, fieldProblem } from "./policy-fields.js";
import { policyLintSection } from "./policy-lint.js";

/**
 * @param {Array<{package: string, label: string, key: string, preset: string, exact: string, minutes: number | null}>} apps
 */
function hiddenAppInputs(apps) {
  return apps
    .map((app) => {
      const k = escapeHtml(app.key);
      const exactInput = app.preset === APP_BUDGET_EXACT
        ? `\n  <input type="hidden" name="minutes_exact_${k}" value="${escapeHtml(app.exact)}">`
        : "";
      return `<input type="hidden" name="minutes_${k}" value="${escapeHtml(app.preset)}">${exactInput}`;
    })
    .join("\n  ");
}

/**
 * @param {{
 *   device: any,
 *   family: any,
 *   csrf: string,
 *   step?: 1 | 2 | 3,
 *   managed?: boolean,
 *   expectedRevision?: number,
 *   draft?: {
 *     trustLevel: string,
 *     bedtimeStart: string,
 *     bedtimeEnd: string,
 *     apps: Array<{package: string, label: string, key: string, preset: string, exact: string, minutes: number | null}>,
 *   },
 *   changes?: Array<{path: string, sentence: string}>,
 *   lint?: ReadonlyArray<{severity: string, sentence: string, path: string, inForce?: boolean}>,
 *   problems?: ReadonlyArray<{field: string, message: string}>,
 *   error?: string,
 * }} opts
 */
export function setupWizardPage({
  device,
  family,
  csrf,
  step = 1,
  managed = false,
  expectedRevision = 0,
  draft = { trustLevel: "balanced", bedtimeStart: "", bedtimeEnd: "", apps: [] },
  changes = [],
  lint = [],
  problems = [],
  error = "",
}) {
  const familyHref = `/f/${escapeHtml(family.id)}`;
  const setupAction = `/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}/setup`;
  const limitsHref = `/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}/policy`;
  const skipLink = `<a href="${familyHref}" class="secondary">${escapeHtml(t("setup.skip"))}</a>`;

  const stepHeading =
    step === 1
      ? t("setup.step1.heading")
      : step === 2
        ? t("setup.step2.heading")
        : t("setup.step3.heading");
  const stepProgress = t("setup.progress", { current: String(step), total: "3" });

  let stepForm = "";

  if (step === 1) {
    const chosen = draft.trustLevel || "balanced";
    const cards = SETUP_POSTURES.map((posture) => {
      const id = escapeHtml(posture.id);
      const checked = posture.id === chosen ? " checked" : "";
      return `<label class="card stack">
        <span class="row">
          <input type="radio" name="trust_level" value="${id}"${checked}>
          <strong>${escapeHtml(posture.name)}</strong>
        </span>
        <span class="meta">${escapeHtml(posture.summary)}</span>
        <span class="meta">${escapeHtml(posture.sentence)}</span>
      </label>`;
    }).join("\n      ");

    stepForm = `<form method="post" action="${setupAction}" class="stack">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="expected_revision" value="${escapeHtml(String(expectedRevision))}">
  <fieldset class="stack">
    <legend>${escapeHtml(t("setup.step1.legend"))}</legend>
    <p class="meta">${escapeHtml(t("setup.step1.lede"))}</p>
    <div class="stack">
      ${cards}
    </div>
  </fieldset>
  <div class="row policy-actions">
    <button type="submit" name="step" value="1">${escapeHtml(t("setup.step1.continue"))}</button>
    ${skipLink}
  </div>
</form>`;
  } else if (step === 2) {
    const startProblem = fieldProblem(problems, BEDTIME_WINDOW.startField);
    const endProblem = fieldProblem(problems, BEDTIME_WINDOW.endField);
    const bedtimeSection = managed
      ? `<fieldset class="stack">
    <legend>${escapeHtml(t("setup.step2.bedtimeLegend"))}</legend>
    <p class="meta" id="setup-bedtime-hint">${escapeHtml(t("setup.step2.bedtimeHint"))}</p>
    <div class="row">
      <label for="setup-bedtime-start">${escapeHtml(t("setup.step2.bedtimeStart"))}</label>
      <input id="setup-bedtime-start" name="${escapeHtml(BEDTIME_WINDOW.startField)}" type="time" value="${escapeHtml(draft.bedtimeStart)}"${fieldAria(startProblem, BEDTIME_WINDOW.startField, ["setup-bedtime-hint"])}>
      <label for="setup-bedtime-end">${escapeHtml(t("setup.step2.bedtimeEnd"))}</label>
      <input id="setup-bedtime-end" name="${escapeHtml(BEDTIME_WINDOW.endField)}" type="time" value="${escapeHtml(draft.bedtimeEnd)}"${fieldAria(endProblem, BEDTIME_WINDOW.endField, ["setup-bedtime-hint"])}>
    </div>
    ${fieldErrorHtml(startProblem, BEDTIME_WINDOW.startField)}
    ${fieldErrorHtml(endProblem, BEDTIME_WINDOW.endField)}
  </fieldset>`
      : `<section class="card">
    <h2>${escapeHtml(t("setup.step2.bedtimeLegend"))}</h2>
    <p class="meta">${escapeHtml(t("setup.step2.bedtimeUnmanaged"))}</p>
  </section>`;

    const appRows = draft.apps
      .map((app) => {
        const k = escapeHtml(app.key);
        const problem = fieldProblem(problems, `minutes_${app.key}`);
        const chips = APP_BUDGET_PRESETS.map(
          (preset) =>
            `<label class="chip"><input type="radio" name="minutes_${k}" value="${escapeHtml(preset.value)}"${app.preset === preset.value ? " checked" : ""}><span>${escapeHtml(preset.label)}</span></label>`,
        ).join("");
        return `<tr>
      <td data-label="${escapeHtml(t("setup.step2.colApp"))}"><strong>${escapeHtml(app.label)}</strong><br><span class="meta">${escapeHtml(app.package)}</span></td>
      <td data-label="${escapeHtml(t("setup.step2.colLimit"))}">
        <fieldset class="chips" aria-label="${escapeHtml(t("setup.step2.appAria", { app: app.label }))}"${fieldAria(problem, `minutes_${app.key}`, ["setup-limits-hint"])}>
          <div class="chips-row">${chips}<label class="chip"><input type="radio" name="minutes_${k}" value="${escapeHtml(APP_BUDGET_EXACT)}"${app.preset === APP_BUDGET_EXACT ? " checked" : ""}><span>${escapeHtml(t("setup.step2.exact"))}</span></label>
            <label class="chip-exact"><span class="sr-only">${escapeHtml(t("setup.step2.exactAria", { app: app.label }))}</span>
              <input name="minutes_exact_${k}" type="number" inputmode="numeric" min="0" max="1440" step="5" value="${escapeHtml(app.exact)}" aria-describedby="setup-limits-hint"></label>
          </div>
        </fieldset>${fieldErrorHtml(problem, `minutes_${app.key}`)}
      </td>
    </tr>`;
      })
      .join("\n    ");

    const appsSection = draft.apps.length > 0
      ? `<fieldset class="stack">
    <legend>${escapeHtml(t("setup.step2.appsLegend"))}</legend>
    <p class="meta" id="setup-limits-hint">${escapeHtml(t("setup.step2.appsHint"))}</p>
    <table class="table-cards">
      <thead><tr><th>${escapeHtml(t("setup.step2.colApp"))}</th><th>${escapeHtml(t("setup.step2.colLimit"))}</th></tr></thead>
      <tbody>
    ${appRows}
      </tbody>
    </table>
  </fieldset>`
      : `<div class="notice" role="status">
    <p><strong>${escapeHtml(t("setup.step2.noAppsHeading"))}</strong></p>
    <p class="meta">${escapeHtml(t("setup.step2.noAppsBody"))} <a href="${limitsHref}">${escapeHtml(t("setup.step2.limitsLink"))}</a>.</p>
  </div>`;

    stepForm = `<form method="post" action="${setupAction}" class="stack">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="trust_level" value="${escapeHtml(draft.trustLevel)}">
  <input type="hidden" name="expected_revision" value="${escapeHtml(String(expectedRevision))}">
  ${bedtimeSection}
  ${appsSection}
  <div class="row policy-actions">
    <button type="submit" name="step" value="2">${escapeHtml(t("setup.step2.continue"))}</button>
    <button type="submit" name="step" value="back-1" class="secondary">${escapeHtml(t("setup.back"))}</button>
    ${skipLink}
  </div>
</form>`;
  } else {
    const blocked = blockingFindings(lint).length > 0;
    const changeItems = changes
      .map(
        (change) =>
          `<li><span class="meta">${escapeHtml(change.path)}</span> ${escapeHtml(change.sentence)}</li>`,
      )
      .join("\n    ");

    stepForm = `${policyLintSection(lint)}
<section class="card stack" aria-labelledby="setup-review-heading">
  <h2 id="setup-review-heading">${escapeHtml(t("setup.step3.summaryHeading"))}</h2>
  <p class="meta">${escapeHtml(t("setup.step3.summaryLede"))}</p>
  <ul class="list-plain">
    ${changeItems}
  </ul>
</section>
<form method="post" action="${setupAction}" class="stack">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="trust_level" value="${escapeHtml(draft.trustLevel)}">
  <input type="hidden" name="expected_revision" value="${escapeHtml(String(expectedRevision))}">
  <input type="hidden" name="${escapeHtml(BEDTIME_WINDOW.startField)}" value="${escapeHtml(draft.bedtimeStart)}">
  <input type="hidden" name="${escapeHtml(BEDTIME_WINDOW.endField)}" value="${escapeHtml(draft.bedtimeEnd)}">
  ${hiddenAppInputs(draft.apps)}
  <div class="row policy-actions">
    <button type="submit" name="step" value="publish"${blocked ? " disabled" : ""}>${escapeHtml(t("setup.step3.publish"))}</button>
    <button type="submit" name="step" value="back-2" class="secondary">${escapeHtml(t("setup.back"))}</button>
    ${skipLink}
  </div>
</form>`;
  }

  return `
<h1>${escapeHtml(t("setup.title", { device: device.nickname }))}</h1>
${deviceNavigation(family, device, "limits")}
<p class="meta" role="status">${escapeHtml(stepProgress)} · <strong>${escapeHtml(stepHeading)}</strong></p>
${error ? badNotice(error) : ""}
${stepForm}`;
}
