// @ts-check
// The school-calendar page: paste a district .ics, see what it means, remove it.
//
// The calendar is not a second data store. It is a date-range list inside the signed
// policy, so the page's job is to show the parent the list that will be signed and to
// let them import or remove it. Nothing here talks to a calendar provider.

import { escapeHtml } from "../lib/format.js";
import { describeException, schoolDaysRemoved, storedCalendar } from "../lib/icsParser.js";
import { noticeSentence } from "./copy.js";
import { deviceNavigation } from "./frame.js";

/** @type {Record<string, string>} */
const KIND_LABELS = Object.freeze({
  no_school: "No school",
  early_release: "Early release",
  summer_break: "Summer break",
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

  const summary = calendar
    ? `<p class="meta" id="calendar-summary">${exceptions.length === 0
      ? "The imported calendar has no closures in it."
      : `${exceptions.length} exception${exceptions.length === 1 ? "" : "s"} imported${dismissed > 0 ? `, covering ${dismissed} school day${dismissed === 1 ? "" : "s"}` : ""}.`}${calendar.imported_at ? ` Imported ${escapeHtml(calendar.imported_at.slice(0, 10))}.` : ""}</p>`
    : "";

  const dismissal = calendar?.early_release_end
    ? `Early-release days end at ${escapeHtml(calendar.early_release_end)} unless a day in the calendar names its own time.`
    : "No default early-release time is set. An all-day \"Early Release\" entry shortens nothing until a time is chosen here.";

  const rows = exceptions
    .map((exception) => {
      const label = KIND_LABELS[exception.kind] ?? "School closed";
      const when = exception.start === exception.end
        ? escapeHtml(exception.start)
        : `${escapeHtml(exception.start)} – ${escapeHtml(exception.end)}`;
      const detail = exception.kind === "early_release"
        ? escapeHtml(exception.end_time ? `Ends ${exception.end_time}` : `No dismissal time${calendar?.early_release_end ? `; uses ${calendar.early_release_end}` : ""}`)
        : "No school";
      return `<tr><td>${when}</td><td>${escapeHtml(label)}</td><td>${detail}</td><td>${escapeHtml(exception.summary || "—")}</td></tr>`;
    })
    .join("");

  const table = exceptions.length === 0
    ? ""
    : `<table class="table">
  <caption class="meta">What the signed policy already carries</caption>
  <thead><tr><th scope="col">Dates</th><th scope="col">Kind</th><th scope="col">School day</th><th scope="col">Calendar entry</th></tr></thead>
  <tbody>${rows}</tbody>
</table>`;

  const problemList = problems.length > 0
    ? `<div class="notice bad" role="alert"><p>${escapeHtml(error || "That calendar could not be imported.")}</p><ul>${problems.map((problem) => `<li>${escapeHtml(problem)}</li>`).join("")}</ul></div>`
    : error
      ? `<div class="notice bad" role="alert">${escapeHtml(error)}</div>`
      : "";

  return `
<h1>School calendar · ${escapeHtml(device.nickname)}</h1>
${deviceNavigation(family, device, "calendar")}
${flash ? `<div class="notice ok" role="status">${escapeHtml(flash)}</div>` : ""}
${noticeSentence(notice)}
${problemList}
<p class="lede">A district calendar tells the phone which days are not school days, so Focus
Mode does not interrupt a holiday. The dates are stored inside the signed policy the phone
already holds: nothing is fetched from a calendar service, and no account is connected.</p>

${summary}
${table}

<form method="post" action="${base}/calendar" class="stack">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="action" value="import">

  <fieldset class="stack">
    <legend>Import a calendar</legend>
    <p class="meta" id="ics-hint">Open the .ics file your school sends in a text editor and
    paste all of it here. At most 128 KB and 400 exceptions; an event that does not name a
    school closure is ignored.</p>
    <label class="block"><span class="meta">Calendar (.ics) contents</span>
      <textarea name="ics" spellcheck="false" rows="10" required aria-describedby="ics-hint">${escapeHtml(draftIcs)}</textarea>
    </label>
    <label class="block"><span class="meta">Early-release dismissal time (optional)</span>
      <input type="time" name="early_release_end" value="${escapeHtml(draftEarlyEnd || calendar?.early_release_end || "")}" aria-describedby="dismissal-hint">
    </label>
    <p class="meta" id="dismissal-hint">${dismissal}</p>
    ${managementReady
      ? ""
      : `<p class="meta" id="calendar-needs-managed">This phone has no managed-device block yet, so a calendar has nothing to sign into. <a href="${base}/policy/advanced">Turn on managed-device controls</a> first.</p>`}
  </fieldset>

  <div class="row">
    <button type="submit" ${managementReady ? "" : "disabled aria-describedby=\"calendar-needs-managed\""}>Import calendar</button>
    <a href="${base}/policy/advanced">Back to advanced collection</a>
  </div>
</form>

${calendar
  ? `<form method="post" action="${base}/calendar" class="stack">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="action" value="clear">
  <div class="row">
    <button type="submit">Remove the imported calendar</button>
  </div>
  <p class="meta">The phone keeps the dates it already holds until it picks up the next
  revision; removing the calendar publishes one.</p>
</form>`
  : ""}

${managementReady
  ? `<form method="post" action="${base}/commands" class="stack">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="kind" value="day_override">

  <fieldset class="stack">
    <legend>Today is not a school day</legend>
    <p class="meta" id="day-override-hint">For a snow day or a sick day the district did not
    publish. The phone stops school Focus Mode for its own date and starts again tomorrow;
    nothing about the weekly schedule changes, and the calendar is left alone.</p>
    <div class="row">
      <button type="submit" name="day" value="snow_day" aria-describedby="day-override-hint">Snow day today</button>
      <button type="submit" name="day" value="sick_day" aria-describedby="day-override-hint">Sick day today</button>
    </div>
  </fieldset>
</form>`
  : ""}

<p class="meta">An early-release time named inside the calendar wins over the default above.
The phone applies its own precedence: a one-tap snow or sick day first, then this calendar,
then the profile for where the phone is, then the ordinary weekly schedule. Emergency
calling is never affected.</p>`;
}
