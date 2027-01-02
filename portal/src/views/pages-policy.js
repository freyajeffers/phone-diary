// @ts-check
// The policy editor and its advanced half.

import { t } from "../i18n/index.js";
import { escapeHtml } from "../lib/format.js";
import { APP_BUDGET_EXACT, APP_BUDGET_PRESETS, appBudgetPreset } from "../lib/policy-editor.js";
import { lintPolicyChange } from "../lib/policy-linter.js";
import { prettifyPackage } from "../lib/usage.js";
import { noticeSentence } from "./copy.js";
import { fieldKey } from "./device-summary.js";
import { deviceNavigation } from "./frame.js";
import { policyLintSection } from "./policy-lint.js";
import { starterTemplatesSection, trustLevelSection } from "./trust-presets.js";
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
  deviceOwnerFieldsHtml,
  locationFieldsHtml,
} from "./policy-forms.js";

/**
 * The page a parent actually uses: which apps, how many minutes, and publish.
 *
 * `draftBody` and `draft` are a refused publish: the document as the form built it, and
 * the body it posted. Both are optional — a GET renders from the revision alone — but
 * without them a refused app limit re-renders as the *old* limit, with a sentence about
 * the new one somewhere above it.
 *
 * @param {{device: any, policy: any, revision: any, family: any, email: string, csrf: string, installedApps?: any[], usageOnlyApps?: any[], ack?: any, error?: string, retryHref?: string, flash?: string, notice?: string, q?: string, draftBody?: any, draft?: any, problems?: ReadonlyArray<any>, starterPreview?: any}} opts
 */
export function policyPage({
  device,
  policy,
  revision,
  family,
  email,
  csrf,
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
  starterPreview = null,
}) {
  const activeBody = policyBody(revision);
  const activeApps = Array.isArray(activeBody?.rules?.apps) ? activeBody.rules.apps : [];
  const body = draftBody ?? activeBody;
  const apps = Array.isArray(body?.rules?.apps) ? body.rules.apps : [];
  const exceptions = Array.isArray(body?.rules?.exceptions) && body.rules.exceptions.length
    ? body.rules.exceptions
    : [{ kind: "emergency_calling" }];

  const budgets = new Map(
    apps.map((a) => [a.package, Math.round(Number(a.daily_budget_seconds ?? 0) / 60)]),
  );
  const key = fieldKey;
  // Apps the phone recorded time in but never listed. Without them the page has no row
  // (and no anchor) for the app a parent came to limit, which is what a deep link from
  // the family card exposed.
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

  // Limits for apps the phone has not reported (installed later, or removed) are kept
  // rather than dropped: they cannot be ticked, so silently discarding them would look
  // like the limit stopped existing.
  const known = new Set(present.map((a) => a.package));
  const offPhone = apps.filter((a) => a.package && !known.has(a.package));

  // What the phone is limited to, before the list. A parent opening this page to check
  // "did my limit save?" should not have to add up rows to find out, and the answer is
  // also the one thing the page could not previously say at all. Read from the draft
  // document when a publish was refused, so the count is of the numbers on screen.
  // "Nothing set" is left to `inForceSentence`, which already says it in the page's own
  // words; a second sentence saying it would be noise.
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
    // A draft is the form as it was posted, so its preset word is what she chose and its
    // Exact box is what she typed. Without one, the document's stored minutes are the
    // state — and an app with no rule is Unlimited rather than a default hour, because a
    // page that showed "1h" for an app with no limit would be arguing with the policy.
    const chosen = draft
      ? posted === null
        ? "unlimited"
        : [APP_BUDGET_EXACT, ...APP_BUDGET_PRESETS.map((preset) => preset.value)].includes(posted)
          ? posted
          : appBudgetPreset(Number(posted))
      : appBudgetPreset(stored);
    const exactShown = draft
      ? draftValue(draft, `minutes_exact_${k}`) ?? (chosen === APP_BUDGET_EXACT && posted !== APP_BUDGET_EXACT ? posted ?? "" : "")
      : chosen === APP_BUDGET_EXACT ? String(stored ?? "") : "";
    // A posted form says which boxes were ticked by which boxes it carried; with no
    // draft, the document's own budget list is the answer.
    const ticked = draft ? Boolean(draft.get(`pick_${k}`)) : budgets.has(a.package);
    const problem = fieldProblem(problems, `minutes_${k}`);
    const name = a.label || a.package;
    const chips = APP_BUDGET_PRESETS.map(
      (preset) => `<label class="chip"><input type="radio" name="minutes_${k}" value="${preset.value}"${chosen === preset.value ? " checked" : ""}><span>${escapeHtml(preset.label)}</span></label>`,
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

  // The search form and the tables are separate: a GET form may not be nested inside
  // the POST form below. Only the tables move into it.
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

  // These rows must be inside the publish form. They were rendered beside it, so their
  // checkboxes had `form === null`: ticking an app and pressing "Publish these limits"
  // submitted no limits at all, and the server answered "Nothing changed" no matter how
  // many times a parent tried. An e2e that posts the fields directly cannot see this.
  const appTables = present.length
    ? `${ordinary.length ? table(ordinary.map(row).join("")) : ""}
${system.length ? `<details><summary class="meta">System apps (${system.length})</summary>${table(system.map(row).join(""))}</details>` : ""}`
    : "";

  const hasExistingLimits = starterPreview ? activeApps.length > 0 : apps.length > 0;
  const starterPanel = starterTemplatesSection({
    familyId: family.id,
    deviceId: device.id,
    csrf,
    currentLevel: String(activeBody?.rules?.trust_level ?? ""),
    collapsed: hasExistingLimits,
    preview: starterPreview,
  });

  const draftTrustLevel = String(
    draftValue(draft, "trust_level") ?? starterPreview?.level?.id ?? body?.rules?.trust_level ?? "",
  ).trim();
  const activeStarterId = String(
    draftValue(draft, "starter_template") ?? starterPreview?.template?.id ?? "",
  ).trim();
  const isManagedPhone =
    String(device?.info?.device_owner ?? "") === "true" ||
    Boolean(body?.device_owner && typeof body.device_owner === "object");
  const starterBedtimeStart =
    draftValue(draft, "device_owner_bedtime_start") ??
    starterPreview?.bedtime?.start ??
    body?.device_owner?.bedtime?.start ??
    "";
  const starterBedtimeEnd =
    draftValue(draft, "device_owner_bedtime_end") ??
    starterPreview?.bedtime?.end ??
    body?.device_owner?.bedtime?.end ??
    "";
  const starterBedtimeChecked = draft
    ? Boolean(draft.get("starter_bedtime_enabled"))
    : Boolean(starterBedtimeStart && starterBedtimeEnd);
  const bedtimeStartProblem = fieldProblem(problems, "device_owner_bedtime_start");
  const bedtimeEndProblem = fieldProblem(problems, "device_owner_bedtime_end");
  const starterBedtimeFields =
    activeStarterId && isManagedPhone
      ? `<fieldset class="stack">
    <legend>Starter bedtime</legend>
    <p class="meta field-hint" id="starter-bedtime-hint">${t("body.trust-presets.starter.bedtimeHint")}</p>
    <label class="check">
      <input type="checkbox" name="starter_bedtime_enabled" value="on"${starterBedtimeChecked ? " checked" : ""}>
      <span>${t("body.trust-presets.starter.bedtimeCheck")}</span>
    </label>
    <div class="row">
      <label class="block" for="device_owner_bedtime_start"><span class="meta">${t("body.w11b.policy-forms.29")}</span>
        <input id="device_owner_bedtime_start" name="device_owner_bedtime_start" type="time" value="${escapeHtml(starterBedtimeStart)}"${fieldAria(bedtimeStartProblem, "device_owner_bedtime_start", ["starter-bedtime-hint"])}>
        ${fieldErrorHtml(bedtimeStartProblem, "device_owner_bedtime_start")}
      </label>
      <label class="block" for="device_owner_bedtime_end"><span class="meta">${t("body.w11b.policy-forms.30")}</span>
        <input id="device_owner_bedtime_end" name="device_owner_bedtime_end" type="time" value="${escapeHtml(starterBedtimeEnd)}"${fieldAria(bedtimeEndProblem, "device_owner_bedtime_end", ["starter-bedtime-hint"])}>
        ${fieldErrorHtml(bedtimeEndProblem, "device_owner_bedtime_end")}
      </label>
    </div>
  </fieldset>`
      : "";

  return `
<h1>Limits · ${escapeHtml(device.nickname)}</h1>
${deviceNavigation(family, device, "limits")}
${inForceSentence(policy, revision, ack)}
${limitsCount}
${flash ? `<div class="notice ok" role="status">${escapeHtml(flash)}</div>` : ""}
${noticeSentence(notice)}
${error ? `<div class="notice bad" role="alert">${escapeHtml(error)}${retryHref ? ` <a href="${escapeHtml(retryHref)}">${t("body.w11b.pages-policy.2")}</a>` : ""}</div>` : ""}
<p class="lede">${t("body.w11b.pages-policy.3")}</p>

${starterPanel}

${appSearch}

<form method="post" action="/f/${family.id}/devices/${device.id}/policy" class="stack">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="mode" value="editor">
  <input type="hidden" name="section" value="limits">
  <!-- The revision this form was drawn from. Without it the publish re-read "current" and
       the RPC's optimistic lock could never fire, so a co-parent's edit was overwritten. -->
  <input type="hidden" name="expected_revision" value="${escapeHtml(String(revision?.revision ?? policy?.current_revision ?? 0))}">
  <input type="hidden" name="exceptions" value="${escapeHtml(JSON.stringify(exceptions))}">
  ${draftTrustLevel ? `<input type="hidden" name="trust_level" value="${escapeHtml(draftTrustLevel)}">` : ""}
  ${activeStarterId ? `<input type="hidden" name="starter_template" value="${escapeHtml(activeStarterId)}">` : ""}
  <fieldset class="stack">
    <legend>Daily limits</legend>
    <p class="meta field-hint" id="daily-limits-hint">${t("body.w11b.pages-policy.4")}</p>
    ${appTables}
  </fieldset>
  ${starterBedtimeFields}
  <div class="row policy-actions">
    <button type="submit">Publish these limits</button>
    <a href="/f/${family.id}/devices/${device.id}/policy/advanced">Advanced settings</a>
    <a href="/f/${family.id}/devices/${device.id}">Cancel</a>
  </div>
</form>

<p class="meta">${t("body.w11b.pages-policy.5")}</p>`;
}

/**
 * Everything that tunes collection rather than limits. A parent should not arrive here
 * by accident; an engineer should not have to scroll past limits to reach it.
 *
 * `draftBody`/`draft`/`problems` are a refused publish from this page: the document the
 * form built (so the device-owner block shows what she chose), the posted body (so the
 * one number that was refused keeps the text she typed), and the sentences to put
 * beside their fields. On a GET all three are absent and the revision is the source.
 *
 * @param {{device: any, policy: any, revision: any, family: any, email: string, csrf: string, ack?: any, flash?: string, notice?: string, error?: string, retryHref?: string, draftBody?: any, draft?: any, problems?: ReadonlyArray<any>, preset?: any}} opts
 */
export function advancedPolicyPage({
  device, policy, revision, family, email, csrf, ack = null, flash = "", notice = "", error = "",
  retryHref = "", draftBody = null, draft = null, problems = [], preset = null,
}) {
  const body = draftBody ?? policyBody(revision);
  const exceptions = Array.isArray(body?.rules?.exceptions) && body.rules.exceptions.length
    ? body.rules.exceptions
    : [{ kind: "emergency_calling" }];
  // The panel is computed against the document in force, so a block that is already live
  // is reported as such rather than pretending this publish created it.
  const lint = lintPolicyChange(body, policyBody(revision));

  return `
<h1>Advanced collection · ${escapeHtml(device.nickname)}</h1>
${deviceNavigation(family, device, "advanced")}
${inForceSentence(policy, revision, ack)}
${flash ? `<div class="notice ok" role="status">${escapeHtml(flash)}</div>` : ""}
${noticeSentence(notice)}
${error ? `<div class="notice bad" role="alert">${escapeHtml(error)}${retryHref ? ` <a href="${escapeHtml(retryHref)}">${t("body.w11b.pages-policy.6")}</a>` : ""}</div>` : ""}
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
  <input type="hidden" name="section" value="advanced">
  <input type="hidden" name="expected_revision" value="${escapeHtml(String(revision?.revision ?? policy?.current_revision ?? 0))}">
  <input type="hidden" name="exceptions" value="${escapeHtml(JSON.stringify(exceptions))}">
  ${body?.rules?.trust_level ? `<input type="hidden" name="trust_level" value="${escapeHtml(String(body.rules.trust_level))}">` : ""}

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

  ${deviceOwnerFieldsHtml(body, device, family, { draft, problems })}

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
    <a href="/f/${family.id}/devices/${device.id}/policy">Back to limits</a>
  </div>
</form>`;
}
