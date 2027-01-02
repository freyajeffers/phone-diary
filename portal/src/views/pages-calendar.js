// @ts-check
// The school-calendar page: paste a district .ics, see what it means, remove it.
//
// The calendar is not a second data store. It is a date-range list inside the signed
// policy, so the page's job is to show the parent the list that will be signed and to
// let them import or remove it. Nothing here talks to a calendar provider.

import { t, tp } from "../i18n/index.js";
import { escapeHtml } from "../lib/format.js";
import { describeException, schoolDaysRemoved, storedCalendar } from "../lib/icsParser.js";
import { noticeSentence } from "./copy.js";
import { deviceNavigation } from "./frame.js";

/** @type {Record<string, string>} */
const KIND_LABEL_KEYS = Object.freeze({
  no_school: "calendar.kind.noSchool",
  early_release: "calendar.kind.earlyRelease",
  summer_break: "calendar.kind.summerBreak",
});

/**
 * @param {{device: any, family: any, revision?: any, email: string, csrf: string,
 *   flash?: string, notice?: string, error?: string, problems?: string[],
 *   draftIcs?: string, draftEarlyEnd?: string}} opts
 */
export function schoolCalendarPage({
  device,
  family,
  revision,
  email,
  csrf,
  flash = "",
  notice = "",
  error = "",
  problems = [],
  draftIcs = "",
  draftEarlyEnd = "",
}) {
  const body = revision?.body ?? null;
  const owner = body?.device_owner ?? body?.rules?.device_owner ?? null;
  const calendar = storedCalendar(owner?.calendar);
  const exceptions = calendar?.exceptions ?? [];
  const base = `/f/${family.id}/devices/${device.id}`;
  const managementReady = Boolean(owner);
  const dismissed = schoolDaysRemoved(calendar);

  const summaryCore = !calendar
    ? ""
    : exceptions.length === 0
      ? t("calendar.summary.empty")
      : dismissed > 0
        ? tp("calendar.summary.withDays", exceptions.length, { days: tp("calendar.schoolDays", dismissed) })
        : tp("calendar.summary.onlyExceptions", exceptions.length);
  const summary = calendar
    ? `<p class="meta" id="calendar-summary">${calendar.imported_at ? t("calendar.summary.withDate", { summary: summaryCore, date: escapeHtml(calendar.imported_at.slice(0, 10)) }) : summaryCore}</p>`
    : "";

  const dismissal = calendar?.early_release_end
    ? t("calendar.dismissalSet", { time: escapeHtml(calendar.early_release_end) })
    : t("calendar.dismissalUnset");

  const rows = exceptions
    .map((exception) => {
      const labelKey = KIND_LABEL_KEYS[exception.kind];
      const label = labelKey ? t(labelKey) : t("calendar.kind.default");
      const when = exception.start === exception.end
        ? escapeHtml(exception.start)
        : `${escapeHtml(exception.start)} – ${escapeHtml(exception.end)}`;
      const detail = exception.kind === "early_release"
        ? escapeHtml(
            exception.end_time
              ? t("calendar.detail.endsAt", { time: exception.end_time })
              : calendar?.early_release_end
                ? t("calendar.detail.noTimeUsesDefault", { time: calendar.early_release_end })
                : t("calendar.detail.noTime"),
          )
        : t("calendar.kind.noSchool");
      return `<tr><td>${when}</td><td>${escapeHtml(label)}</td><td>${detail}</td><td>${escapeHtml(exception.summary || "—")}</td></tr>`;
    })
    .join("");

  const table = exceptions.length === 0
    ? ""
    : `<table class="table">
  <caption class="meta">${t("body.w11b.pages-calendar.1")}</caption>
  <thead><tr><th scope="col">${t("calendar.colDates")}</th><th scope="col">${t("calendar.colKind")}</th><th scope="col">${t("calendar.colSchoolDay")}</th><th scope="col">${t("calendar.colEntry")}</th></tr></thead>
  <tbody>${rows}</tbody>
</table>`;

  const problemList = problems.length > 0
    ? `<div class="notice bad" role="alert"><p>${escapeHtml(error || t("calendar.importFailed"))}</p><ul>${problems.map((problem) => `<li>${escapeHtml(problem)}</li>`).join("")}</ul></div>`
    : error
      ? `<div class="notice bad" role="alert">${escapeHtml(error)}</div>`
      : "";

  return `
<h1>${t("calendar.heading", { name: escapeHtml(device.nickname) })}</h1>
${deviceNavigation(family, device, "calendar")}
${flash ? `<div class="notice ok" role="status">${escapeHtml(flash)}</div>` : ""}
${noticeSentence(notice)}
${problemList}
<p class="lede">${t("body.w11b.pages-calendar.2")}</p>

${summary}
${table}

<form method="post" action="${base}/calendar" class="stack">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="action" value="import">

  <fieldset class="stack">
    <legend>${t("calendar.importLegend")}</legend>
    <p class="meta" id="ics-hint">${t("body.w11b.pages-calendar.3")}</p>
    <label class="block"><span class="meta">${t("calendar.icsLabel")}</span>
      <textarea name="ics" spellcheck="false" rows="10" required aria-describedby="ics-hint">${escapeHtml(draftIcs)}</textarea>
    </label>
    <label class="block"><span class="meta">${t("body.w11b.pages-calendar.4")}</span>
      <input type="time" name="early_release_end" value="${escapeHtml(draftEarlyEnd || calendar?.early_release_end || "")}" aria-describedby="dismissal-hint">
    </label>
    <p class="meta" id="dismissal-hint">${dismissal}</p>
    ${managementReady
      ? ""
      : `<p class="meta" id="calendar-needs-managed">${t("calendar.needsManaged", { link: `<a href="${base}/policy/advanced">${t("calendar.turnOnManagedLink")}</a>` })}</p>`}
  </fieldset>

  <div class="row">
    <button type="submit" ${managementReady ? "" : "disabled aria-describedby=\"calendar-needs-managed\""}>${t("calendar.importButton")}</button>
    <a href="${base}/policy/advanced">${t("body.w11b.pages-calendar.5")}</a>
  </div>
</form>

${calendar
  ? `<form method="post" action="${base}/calendar" class="stack">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="action" value="clear">
  <div class="row">
    <button type="submit">${t("calendar.removeButton")}</button>
  </div>
  <p class="meta">${t("calendar.removeHint")}</p>
</form>`
  : ""}

${managementReady
  ? `<form method="post" action="${base}/commands" class="stack">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="kind" value="day_override">

  <fieldset class="stack">
    <legend>${t("calendar.dayOverrideLegend")}</legend>
    <p class="meta" id="day-override-hint">${t("calendar.dayOverrideHint")}</p>
    <div class="row">
      <button type="submit" name="day" value="snow_day" aria-describedby="day-override-hint">${t("calendar.snowDayButton")}</button>
      <button type="submit" name="day" value="sick_day" aria-describedby="day-override-hint">${t("calendar.sickDayButton")}</button>
    </div>
  </fieldset>
</form>`
  : ""}

<p class="meta">${t("body.w11b.pages-calendar.6")}</p>`;
}
