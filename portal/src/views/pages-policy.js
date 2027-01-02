// @ts-check
// The tabbed Policy Hub: App budgets, Schedules, Safety rules, and Data & device.

import { t } from "../i18n/index.js";
import { escapeHtml } from "../lib/format.js";
import {
  APP_BUDGET_EXACT,
  APP_BUDGET_PRESETS,
  appBudgetPreset,
  managedDevicePolicyDefaults,
  normalizePolicyTab,
} from "../lib/policy-editor.js";
import { lintPolicyChange } from "../lib/policy-linter.js";
import { prettifyPackage } from "../lib/usage.js";
import { noticeSentence } from "./copy.js";
import { fieldKey } from "./device-summary.js";
import { deviceNavigation } from "./frame.js";
import { policyLintSection } from "./policy-lint.js";
import { trustLevelSection } from "./trust-presets.js";
import {
  draftValue,
  fieldAria,
  fieldErrorHtml,
  fieldProblem,
  inForceSentence,
  policyBody,
} from "./policy-fields.js";
import {
  captureFieldsHtml,
  collectionBoxesHtml,
  deviceOwnerHardeningFieldsHtml,
  locationFieldsHtml,
  safetyFieldsHtml,
  scheduleFieldsHtml,
} from "./policy-forms.js";

/**
 * Compact four-item summary strip shown above the tab bar across all Policy Hub tabs,
 * letting a parent verify what is currently enforced on the phone before editing.
 *
 * @param {any} body
 */
function policySummaryStrip(body) {
  const apps = Array.isArray(body?.rules?.apps) ? body.rules.apps : [];
  const limitedCount = apps.filter((a) => a?.package && Number.isFinite(Number(a.daily_budget_seconds))).length;
  const managed = managedDevicePolicyDefaults(body);

  const appsLabel = limitedCount === 0 ? "None set" : `${limitedCount} limited`;
  const bedtimeLabel = managed.bedtime_start && managed.bedtime_end
    ? `${managed.bedtime_start}–${managed.bedtime_end}`
    : "Off";
  const focusLabel = managed.focus_enabled
    ? managed.focus_start && managed.focus_end
      ? `${managed.focus_start}–${managed.focus_end}`
      : "On"
    : "Off";
  const safetyLabel = managed.enabled && managed.quarantine_enabled
    ? "New apps held"
    : managed.browser_enabled && (managed.browser_safe_search || managed.browser_youtube_restricted)
      ? "Browser filtered"
      : managed.ice_contact
        ? "Emergency contact set"
        : "Off";

  return `<dl class="policy-summary" aria-label="Active policy summary">
  <div class="policy-summary-item"><dt>App budgets:</dt><dd>${escapeHtml(appsLabel)}</dd></div>
  <div class="policy-summary-item"><dt>Bedtime:</dt><dd>${escapeHtml(bedtimeLabel)}</dd></div>
  <div class="policy-summary-item"><dt>Focus:</dt><dd>${escapeHtml(focusLabel)}</dd></div>
  <div class="policy-summary-item"><dt>Safety:</dt><dd>${escapeHtml(safetyLabel)}</dd></div>
</dl>`;
}

/**
 * Accessible server-rendered horizontal tab bar for the four Policy Hub sections.
 *
 * @param {{id: string}} family
 * @param {{id: string}} device
 * @param {"apps" | "schedules" | "safety" | "collection"} activeTab
 */
function policyTabBar(family, device, activeTab) {
  const base = `/f/${family.id}/devices/${device.id}/policy`;
  /** @type {ReadonlyArray<[string, "apps" | "schedules" | "safety" | "collection", string]>} */
  const tabs = [
    ["App budgets", "apps", base],
    ["Schedules", "schedules", `${base}?tab=schedules`],
    ["Safety rules", "safety", `${base}?tab=safety`],
    ["Data & device", "collection", `${base}?tab=collection`],
  ];
  return `<nav class="policy-tabs" aria-label="Policy sections">
  ${tabs
    .map(
      ([label, id, href]) =>
        `<a href="${href}"${activeTab === id ? ' aria-current="page"' : ""}>${escapeHtml(label)}</a>`,
    )
    .join("\n  ")}
</nav>`;
}

/**
 * The unified Policy Hub page. Renders the shared header, active rules summary strip,
 * horizontal tab bar, and the active tab panel (`apps`, `schedules`, `safety`, or `collection`).
 *
 * `draftBody` and `draft` are a refused publish: the document as the form built it, and
 * the body it posted. Both are optional — a GET renders from the revision alone.
 *
 * @param {{device: any, policy: any, revision: any, family: any, email: string, csrf: string, tab?: string, installedApps?: any[], usageOnlyApps?: any[], ack?: any, error?: string, retryHref?: string, flash?: string, notice?: string, q?: string, draftBody?: any, draft?: any, problems?: ReadonlyArray<any>, preset?: any}} opts
 */
export function policyPage({
  device,
  policy,
  revision,
  family,
  email,
  csrf,
  tab = "apps",
  installedApps = [],
  usageOnlyApps = [],
  error = "",
  flash = "",
  notice = "",
  ack = null,
  q = "",
  retryHref = "",
  draftBody = null,
  draft = null,
  problems = [],
  preset = null,
}) {
  const activeTab = normalizePolicyTab(tab);
  const storedBody = policyBody(revision);
  const body = draftBody ?? storedBody;
  const exceptions = Array.isArray(body?.rules?.exceptions) && body.rules.exceptions.length
    ? body.rules.exceptions
    : [{ kind: "emergency_calling" }];
  const expectedRevision = String(revision?.revision ?? policy?.current_revision ?? 0);
  const retryText = activeTab === "collection" ? t("body.w11b.pages-policy.6") : t("body.w11b.pages-policy.2");

  const header = `
<h1>Policy · ${escapeHtml(device.nickname)}</h1>
${deviceNavigation(family, device, "policy")}
${inForceSentence(policy, revision, ack)}
${policySummaryStrip(storedBody)}
${policyTabBar(family, device, activeTab)}
${flash ? `<div class="notice ok" role="status">${escapeHtml(flash)}</div>` : ""}
${noticeSentence(notice)}
${error ? `<div class="notice bad" role="alert">${escapeHtml(error)}${retryHref ? ` <a href="${escapeHtml(retryHref)}">${retryText}</a>` : ""}</div>` : ""}`;

  if (activeTab === "schedules") {
    return `${header}
<form method="post" action="/f/${family.id}/devices/${device.id}/policy" class="stack policy-hub-form">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="mode" value="editor">
  <input type="hidden" name="section" value="schedules">
  <input type="hidden" name="expected_revision" value="${escapeHtml(expectedRevision)}">
  <input type="hidden" name="exceptions" value="${escapeHtml(JSON.stringify(exceptions))}">
  ${scheduleFieldsHtml(body, { draft, problems })}
  <div class="row policy-actions">
    <button type="submit">Publish schedules</button>
    <a href="/f/${family.id}/devices/${device.id}">Cancel</a>
    <span class="meta policy-actions-hint">${t("policy.hub.otherTabsSchedules")}</span>
  </div>
</form>`;
  }

  if (activeTab === "safety") {
    return `${header}
<form method="post" action="/f/${family.id}/devices/${device.id}/policy" class="stack policy-hub-form">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="mode" value="editor">
  <input type="hidden" name="section" value="safety">
  <input type="hidden" name="expected_revision" value="${escapeHtml(expectedRevision)}">
  <input type="hidden" name="exceptions" value="${escapeHtml(JSON.stringify(exceptions))}">
  ${safetyFieldsHtml(body, { installedApps, draft, problems })}
  <div class="row policy-actions">
    <button type="submit">Publish safety rules</button>
    <a href="/f/${family.id}/devices/${device.id}">Cancel</a>
    <span class="meta policy-actions-hint">${t("policy.hub.otherTabsSafety")}</span>
  </div>
</form>`;
  }

  if (activeTab === "collection") {
    const lint = lintPolicyChange(body, storedBody);
    return `${header}
<p class="lede">${t("body.w11b.pages-policy.7")}</p>

${preset ? `<div class="notice" role="status"><p>A trust level is previewed below and in the editor. Nothing has been published yet — press Publish to make it real.</p></div>` : ""}

${trustLevelSection({
      familyId: family.id,
      deviceId: device.id,
      csrf,
      currentLevel: String(body?.rules?.trust_level ?? ""),
      preview: preset,
    })}

${policyLintSection(lint)}

<form method="post" action="/f/${family.id}/devices/${device.id}/policy" class="stack">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="mode" value="editor">
  <input type="hidden" name="section" value="collection">
  <input type="hidden" name="expected_revision" value="${escapeHtml(expectedRevision)}">
  <input type="hidden" name="exceptions" value="${escapeHtml(JSON.stringify(exceptions))}">

  <fieldset class="stack">
    <legend>${t("body.w11b.pages-policy.8")}</legend>
    <p class="meta">${t("body.w11b.pages-policy.9")}</p>
    <div class="stack">${captureFieldsHtml(body, { draft, problems })}</div>
  </fieldset>

  <fieldset class="stack">
    <legend>${t("body.w11b.pages-policy.10")}</legend>
    <p class="meta">${t("body.w11b.pages-policy.11")}</p>
    <div class="stack">${collectionBoxesHtml(body)}</div>
  </fieldset>

  <fieldset class="stack">
    <legend>Location</legend>
    <p class="meta">${t("body.w11b.pages-policy.12")}</p>
    ${locationFieldsHtml(body, { draft, problems })}
  </fieldset>

  ${deviceOwnerHardeningFieldsHtml(body, device, family, { draft, problems })}

  <details>
    <summary class="meta">${t("body.w11b.pages-policy.13")}</summary>
    <p class="meta" id="raw-body-hint">${t("body.w11b.pages-policy.14")}</p>
    <label class="block"><span class="meta">Policy document</span>
      <textarea name="raw_body" spellcheck="false" aria-describedby="raw-body-hint" placeholder="Leave blank to use the fields above">${escapeHtml(draftValue(draft, "raw_body") ?? "")}</textarea>
    </label>
    <p class="meta">Current document:</p>
    <pre class="meta pre">${escapeHtml(JSON.stringify(body, null, 2))}</pre>
  </details>

  <div class="row policy-actions">
    <button type="submit">Publish</button>
    <a href="/f/${family.id}/devices/${device.id}/policy">Back to app budgets</a>
  </div>
</form>`;
  }

  // Default tab: App budgets (`section="apps"`).
  const apps = Array.isArray(body?.rules?.apps) ? body.rules.apps : [];
  const budgets = new Map(
    apps.map((a) => [a.package, Math.round(Number(a.daily_budget_seconds ?? 0) / 60)]),
  );
  const key = fieldKey;
  const listed = new Set(installedApps.map((a) => a?.package));
  const usageOnly = usageOnlyApps
    .filter((pkg) => pkg && !listed.has(pkg))
    .map((pkg) => ({ package: pkg, label: prettifyPackage(pkg), usedOnly: true }));
  const present = [...installedApps.filter((a) => !a.removed), ...usageOnly];

  // Search without JavaScript: the CSP forbids inline script, and a 40-app list needs
  // a filter more than it needs an instant one.
  const needle = String(q ?? "").trim().toLowerCase();
  const matches = (a) =>
    needle.length === 0 ||
    String(a.label ?? "").toLowerCase().includes(needle) ||
    String(a.package ?? "").toLowerCase().includes(needle);
  const found = present.filter(matches);
  const ordinary = found.filter((a) => !a.is_system);
  const system = found.filter((a) => a.is_system);

  const known = new Set(present.map((a) => a.package));
  const offPhone = apps.filter((a) => a.package && !known.has(a.package));

  /** @type {any[]} */
  const limited = apps.filter((a) => a?.package && Number.isFinite(Number(a.daily_budget_seconds)));
  const limitedMinutes = limited.reduce((total, a) => total + Math.round(Number(a.daily_budget_seconds) / 60), 0);
  const limitsCount = limited.length === 0
    ? ""
    : `<p class="meta" id="limits-count" role="status">${limited.length === 1 ? "1 app limit" : `${limited.length} app limits`} set: ${limitedMinutes === 1 ? "1 minute" : `${limitedMinutes} minutes`} a day${limited.length === 1 ? "" : " in total"}.</p>`;

  const row = (a) => {
    const k = key(a.package);
    const posted = draftValue(draft, `minutes_${k}`);
    const stored = budgets.get(a.package) ?? null;
    const chosen = draft
      ? posted === null
        ? "unlimited"
        : [APP_BUDGET_EXACT, ...APP_BUDGET_PRESETS.map((presetItem) => presetItem.value)].includes(posted)
          ? posted
          : appBudgetPreset(Number(posted))
      : appBudgetPreset(stored);
    const exactShown = draft
      ? draftValue(draft, `minutes_exact_${k}`) ?? (chosen === APP_BUDGET_EXACT && posted !== APP_BUDGET_EXACT ? posted ?? "" : "")
      : chosen === APP_BUDGET_EXACT ? String(stored ?? "") : "";
    const ticked = draft ? Boolean(draft.get(`pick_${k}`)) : budgets.has(a.package);
    const problem = fieldProblem(problems, `minutes_${k}`);
    const name = a.label || a.package;
    const chips = APP_BUDGET_PRESETS.map(
      (presetItem) => `<label class="chip"><input type="radio" name="minutes_${k}" value="${presetItem.value}"${chosen === presetItem.value ? " checked" : ""}><span>${escapeHtml(presetItem.label)}</span></label>`,
    ).join("");
    return `<tr id="app-${escapeHtml(k)}">
      <td data-label="Include"><label class="check"><input type="checkbox" name="pick_${k}" ${ticked ? "checked" : ""}>
        <span>${escapeHtml(name)}</span></label></td>
      <td data-label="App" class="meta">${escapeHtml(a.package)}${a.quarantined ? `<br><span class="pill warn">Waiting for approval</span> <button type="submit" name="approve" value="${escapeHtml(a.package)}" class="link">Approve</button>` : ""}${a.usedOnly ? `<br><span class="pill warn" title="The phone reports which apps are installed; this one appears only in its usage totals, which happens when the phone cannot see it as installed. It can still be limited.">used, not listed</span>` : ""}</td>
      <td data-label="Minutes per day"><fieldset class="chips" aria-label="Minutes a day for ${escapeHtml(name)}"${fieldAria(problem, `minutes_${k}`, ["daily-limits-hint"])}>
        <div class="chips-row">${chips}<label class="chip"><input type="radio" name="minutes_${k}" value="${APP_BUDGET_EXACT}"${chosen === APP_BUDGET_EXACT ? " checked" : ""}><span>Exact</span></label>
          <label class="chip-exact"><span class="sr-only">Exact minutes a day for ${escapeHtml(name)}</span>
            <input name="minutes_exact_${k}" type="number" inputmode="numeric" min="0" max="1440" step="5" value="${escapeHtml(exactShown)}" aria-describedby="daily-limits-hint"></label>
        </div>
      </fieldset>${fieldErrorHtml(problem, `minutes_${k}`)}</td>
    </tr>`;
  };

  /** @param {string} rows */
  const table = (rows) => `<table class="table-cards">
    <thead><tr><th scope="col">Include</th><th scope="col">App</th><th scope="col">Minutes per day</th></tr></thead>
    <tbody>${rows}</tbody>
  </table>`;

  const appSearch = present.length
    ? `<form method="get" action="/f/${family.id}/devices/${device.id}/policy" class="row">
  <label for="q">Find an app</label>
  <input id="q" name="q" value="${escapeHtml(q)}" placeholder="name or package" autocomplete="off">
  <button type="submit">Search</button>
  ${needle ? `<a href="/f/${family.id}/devices/${device.id}/policy">Clear</a>` : ""}
</form>
${needle && found.length === 0 ? `<div class="notice warn">Nothing on this phone matches “${escapeHtml(q)}”.</div>` : ""}
${offPhone.length ? `<div class="notice warn">Already limited, but this phone has not reported them: ${offPhone
        .map((a) => `<strong>${escapeHtml(a.package)}</strong>`)
        .join(", ")}. Those limits are kept.</div>` : ""}`
    : `<h2>Apps on this phone</h2>
  <p class="meta">${t("body.w11b.pages-policy.1")}</p>`;

  const appTables = present.length
    ? `${ordinary.length ? table(ordinary.map(row).join("")) : ""}
${system.length ? `<details><summary class="meta">System apps (${system.length})</summary>${table(system.map(row).join(""))}</details>` : ""}`
    : "";

  return `${header}
${limitsCount}
<p class="lede">${t("body.w11b.pages-policy.3")}</p>

${appSearch}

<form method="post" action="/f/${family.id}/devices/${device.id}/policy" class="stack policy-hub-form">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="mode" value="editor">
  <input type="hidden" name="section" value="apps">
  <!-- The revision this form was drawn from. Without it the publish re-read "current" and
       the RPC's optimistic lock could never fire, so a co-parent's edit was overwritten. -->
  <input type="hidden" name="expected_revision" value="${escapeHtml(expectedRevision)}">
  <input type="hidden" name="exceptions" value="${escapeHtml(JSON.stringify(exceptions))}">
  <fieldset class="stack">
    <legend>Daily limits</legend>
    <p class="meta field-hint" id="daily-limits-hint">${t("body.w11b.pages-policy.4")}</p>
    ${appTables}
  </fieldset>
  <div class="row policy-actions">
    <button type="submit">Publish these limits</button>
    <a href="/f/${family.id}/devices/${device.id}">Cancel</a>
    <span class="meta policy-actions-hint">${t("policy.hub.otherTabsApps")}</span>
  </div>
</form>

<p class="meta">${t("body.w11b.pages-policy.5")}</p>`;
}

/**
 * Alias for the Data & device tab (`?tab=collection`), keeping `/policy/advanced` and
 * direct callers working cleanly.
 *
 * @param {{device: any, policy: any, revision: any, family: any, email: string, csrf: string, ack?: any, flash?: string, notice?: string, error?: string, retryHref?: string, draftBody?: any, draft?: any, problems?: ReadonlyArray<any>, preset?: any}} opts
 */
export function advancedPolicyPage(opts) {
  return policyPage({ ...opts, tab: "collection" });
}
