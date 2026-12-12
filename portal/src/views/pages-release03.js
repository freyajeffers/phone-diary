// @ts-check
// Release 0.3 on the family surface: the pause that reaches every phone, the consented
// capture a parent asks for, and the ladder a child climbs toward being left alone.
//
// The page is written for the parent who is worried, not the one who is curious. Two rules
// follow from that and are visible in the markup:
//
//   * Every control says what the phone will do, and every state says what happened. "A
//     request is waiting" and "the child said no" are different sentences on purpose,
//     because one of them deserves an answer and the other does not.
//   * Nothing is drawn that the server would refuse. A graduated phone has no ask button and
//     a viewer has no buttons at all — an absent control cannot fail, and a disabled one that
//     only ever produces an error teaches a parent to distrust the page.

import { escapeHtml, isoDateTime, timeUntil } from "../lib/format.js";
import { MEDIA_KINDS, PAUSE_CHOICES, canControlRelease, mediaStateLabel, missingSignoffs } from "../lib/release03.js";
import { TRUST_LEVELS, trustLevel } from "../lib/trust-presets.js";

/**
 * The sign-off banner. It names what is missing, because "not available yet" is a sentence
 * that sends an operator to read a plan, and this one sends them to a specific review.
 *
 * @param {{legal?: boolean, storage?: boolean}} gate
 */
function gateNotice(gate) {
  const missing = missingSignoffs(gate);
  if (missing.length === 0) return "";
  return `<div class="notice warn" role="status">
  <p><strong>These controls are switched off until two approvals are on file.</strong></p>
  <p class="meta">Still missing: ${missing.map((item) => escapeHtml(item)).join("; ")}. Nothing here captures
  anything or pauses a phone while they are missing — the database refuses the request, and this page
  says so rather than showing a button that cannot work.</p>
</div>`;
}

/**
 * The pause, as one form. The lengths are chips because a pause is a small decision made
 * quickly, and the reason is optional because requiring one would teach a parent to type
 * "x".
 *
 * @param {{family: any, csrf: string, pause: any, canControl: boolean, now?: number,
 *          moreHref?: string, enabled?: boolean}} opts
 */
export function familyPauseBar({ family, csrf, pause, canControl, now = Date.now(), moreHref = "", enabled = true }) {
  const live = pause && pause.expires_at && Date.parse(pause.expires_at) > now;
  const heading = `<h2 id="family-pause-heading">Pause every phone</h2>`;
  // One link, drawn in every branch, so the way to the rest of Release 0.3 does not depend
  // on whether a pause happens to be running.
  const more = moreHref
    ? `<p class="meta"><a href="${escapeHtml(moreHref)}">Ask for a photo, set a trust level, or hand the phone back</a></p>`
    : "";

  if (!enabled) {
    return `<section class="card" aria-labelledby="family-pause-heading">
  ${heading}
  <p class="meta">Family pause is switched off until the Release 0.3 approvals are on file. No
  form is shown, because a form the database would refuse is worse than none.</p>
  ${more}
</section>`;
  }

  if (live) {
    return `<section class="card" aria-labelledby="family-pause-heading">
  ${heading}
  <div class="notice">
    <p><strong>Paused.</strong> All ${pause.device_count === 1 ? "managed phone is" : `${escapeHtml(String(pause.device_count))} managed phones are`}
    paused until <time datetime="${escapeHtml(isoDateTime(pause.expires_at))}">${escapeHtml(timeUntil(pause.expires_at, now))}</time>.</p>
    ${pause.reason ? `<p class="meta">Reason: ${escapeHtml(pause.reason)}</p>` : ""}
    <p class="meta">Each phone ends the pause on its own clock, so a phone that loses the network is
    still free when the time you chose runs out.</p>
  </div>
  ${canControl
      ? `<form method="post" action="/f/${escapeHtml(family.id)}/pause/end">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <button type="submit">End the pause now</button>
  </form>`
      : ""}
  ${more}
</section>`;
  }

  if (!canControl) {
    return `<section class="card" aria-labelledby="family-pause-heading">
  ${heading}
  <p class="meta">No phone is paused. Only an owner or a parent can pause the family's phones.</p>
  ${more}
</section>`;
  }

  return `<section class="card" aria-labelledby="family-pause-heading">
  ${heading}
  <p class="meta">One pause, every managed phone, in one step. Each phone ends it on its own clock.</p>
  <form method="post" action="/f/${escapeHtml(family.id)}/pause" class="stack">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <fieldset class="chips" id="pause-length">
      <legend>How long</legend>
      ${PAUSE_CHOICES.map(
        (choice) => `<label class="chip"><input type="radio" name="minutes" value="${choice.minutes}"${
          choice.minutes === 30 ? " checked" : ""
        }><span>${escapeHtml(choice.label)}</span></label>`,
      ).join("\n      ")}
    </fieldset>
    <label for="pause-reason">Why (optional)</label>
    <input id="pause-reason" name="reason" maxlength="160" autocomplete="off">
    <button type="submit">Pause every phone</button>
  </form>
  ${more}
</section>`;
}

/**
 * One phone's ask: what can be requested, what is waiting, and what was captured. The
 * artifact links go through the portal so the read is audited before a URL exists.
 *
 * @param {{family: any, device: any, csrf: string, enabled: boolean, canControl: boolean, now: number}} opts
 */
function deviceMediaCard({ family, device, csrf, enabled, canControl, now = Date.now() }) {
  const headingId = `media-${escapeHtml(device.id)}`;
  const kindId = `media-kind-${escapeHtml(device.id)}`;
  const pending = Array.isArray(device.requests)
    ? device.requests.find((/** @type {any} */ r) => r.state === "pending")
    : null;
  const artifacts = Array.isArray(device.artifacts) ? device.artifacts : [];

  const pendingNotice = pending
    ? `<div class="notice warn"><p><strong>One ask is waiting.</strong> It lapses ${escapeHtml(timeUntil(pending.expires_at, now))}.</p>
  <p class="meta">If the phone does not answer in time, the request expires. Silence never counts as a yes.</p></div>`
    : "";

  const askForm =
    enabled && canControl && !device.graduated && !pending
      ? `<form method="post" action="/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}/media" class="stack">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <label for="${kindId}">What to ask for</label>
    <select id="${kindId}" name="kind">
      ${MEDIA_KINDS.map((kind) => `<option value="${escapeHtml(kind.id)}">${escapeHtml(kind.label)} — ${escapeHtml(kind.sentence)}</option>`).join("\n      ")}
    </select>
    <button type="submit">Ask this phone</button>
    <p class="meta">The phone shows your ask and the child taps to allow it. Nothing is captured if
    the phone is asleep, if they say no, or if five minutes pass.</p>
  </form>`
      : "";

  const artifactsList =
    artifacts.length > 0
      ? `<h3>Captured</h3>
  <ul class="list-plain">${artifacts
    .map(
      (/** @type {any} */ artifact) => `<li><a href="/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}/media/${escapeHtml(artifact.id)}/playback">${
        escapeHtml(mediaKindLabel(artifact.kind))
      } · ${escapeHtml(captureLength(artifact.duration_seconds))}</a>
    <span class="meta">deleted automatically ${escapeHtml(timeUntil(artifact.expires_at, now))}</span></li>`,
    )
    .join("\n    ")}</ul>
  <p class="meta">A playback link lives sixty seconds and is recorded in the family's audit trail the
  moment it is made.</p>`
      : "";

  const graduated = device.graduated
    ? `<p class="meta">This phone has graduated. It is not asked for media and it is not paused.</p>`
    : "";

  return `<article class="panel" aria-labelledby="${headingId}">
  <h3 id="${headingId}">${escapeHtml(device.nickname)}</h3>
  <p class="meta">${escapeHtml(levelSentence(device.trust_level))}</p>
  ${graduated}
  ${pendingNotice}
  ${askForm}
  ${artifactsList}
</article>`;
}

/** @param {string} id */
function mediaKindLabel(id) {
  return MEDIA_KINDS.find((kind) => kind.id === id)?.label ?? "Capture";
}

/**
 * A capture is at most thirty seconds, so this is always a number of seconds. The
 * accessible-duration formatter rounds to whole minutes and would render a twelve-second
 * clip as "0 minutes".
 *
 * @param {unknown} seconds
 */
function captureLength(seconds) {
  const value = Number(seconds);
  if (!Number.isFinite(value) || value <= 0) return "1 second";
  const rounded = Math.round(value * 10) / 10;
  return `${rounded} ${rounded === 1 ? "second" : "seconds"}`;
}

/** @param {string | null} level */
function levelSentence(level) {
  const found = level ? trustLevel(level) : null;
  return found ? `Trust level: ${found.name}.` : "No trust level is recorded yet.";
}

/**
 * The ladder. It is a radio list rather than four separate buttons because a level is a
 * choice, and four buttons beside one another read as four actions.
 *
 * @param {{family: any, device: any, csrf: string, canControl: boolean, now: number}} opts
 */
function trustCard({ family, device, csrf, canControl, now = Date.now() }) {
  const headingId = `trust-${escapeHtml(device.id)}`;
  const current = trustLevel(device.trust_level);
  const last = Array.isArray(device.history) ? device.history[0] : null;

  const currentLine = current
    ? `<p class="meta">Now: <strong>${escapeHtml(current.name)}</strong>.${
        last ? ` Recorded <time datetime="${escapeHtml(isoDateTime(last.recorded_at))}">${escapeHtml(isoDateTime(last.recorded_at).slice(0, 10))}</time>.` : ""
      }</p>`
    : `<p class="meta">No level is recorded for this phone yet.</p>`;

  const history =
    Array.isArray(device.history) && device.history.length > 0
      ? `<details><summary>Every change</summary>
    <ul class="list-plain">${device.history
      .map(
        (/** @type {any} */ row) => `<li><span class="meta">${escapeHtml(isoDateTime(row.recorded_at).slice(0, 10))}</span>
      ${escapeHtml(row.from_level ?? "no level")} → ${escapeHtml(row.to_level)}</li>`,
      )
      .join("\n      ")}</ul></details>`
      : "";

  if (device.graduated || !canControl) {
    return `<article class="panel" aria-labelledby="${headingId}">
  <h3 id="${headingId}">${escapeHtml(device.nickname)}</h3>
  ${currentLine}
  ${device.graduated
      ? `<p class="meta">Graduation is final. The archive below is the record of what this phone was asked to do.</p>`
      : `<p class="meta">Only an owner or a parent can change this.</p>`}
  ${history}
</article>`;
  }

  return `<article class="panel" aria-labelledby="${headingId}">
  <h3 id="${headingId}">${escapeHtml(device.nickname)}</h3>
  ${currentLine}
  <form method="post" action="/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}/trust-level" class="stack">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <fieldset class="chips" id="${headingId}-levels">
      <legend>Move this phone to</legend>
      ${TRUST_LEVELS.map(
        (level) => `<label class="chip"><input type="radio" name="level" value="${escapeHtml(level.id)}"${
          level.id === device.trust_level ? " checked" : ""
        }><span>${escapeHtml(level.name)}</span></label>`,
      ).join("\n      ")}
    </fieldset>
    <p class="meta">Graduated ends the ladder: no more asks, no more family pauses, and the archive
    below is the record. It cannot be undone from this page.</p>
    <button type="submit" class="secondary">Record this level</button>
  </form>
  ${history}
</article>`;
}

/**
 * The page.
 *
 * @param {{family: any, email: string, csrf: string, role: string, gate: any, pause: any,
 *          devices: any[], notice?: string, error?: string, now?: number}} opts
 */
export function release03Page({
  family,
  email,
  csrf,
  role,
  gate,
  pause,
  devices,
  notice = "",
  error = "",
  now = Date.now(),
}) {
  const canControl = canControlRelease(role);
  const enabled = gate?.enabled === true;
  const list = Array.isArray(devices) ? devices : [];

  const mediaSection = `<section class="card" aria-labelledby="media-heading">
  <h2 id="media-heading">Ask for a photo, a screen or a recording</h2>
  <p class="meta">A capture happens only when the child agrees on the phone, with a visible
  notification and the operating system's own recording indicator. It is at most thirty seconds,
  it is stored privately for seventy-two hours and then deleted, and the phone deletes its own copy
  as soon as the upload finishes. A request with no answer in five minutes expires; silence never
  counts as a yes.</p>
</section>`;

  return `<h1>Pause and autonomy</h1>
<p class="lede">${escapeHtml(family.name)} · ${list.length === 1 ? "1 phone" : `${list.length} phones`} ·
this page is visible to the child as well.</p>
${error ? `<div class="notice bad" role="alert"><p>${escapeHtml(error)}</p></div>` : ""}
${notice ? `<div class="notice" role="status"><p>${escapeHtml(notice)}</p></div>` : ""}
${gateNotice(gate ?? {})}
${familyPauseBar({ family, csrf, pause, canControl, enabled, now })}
${mediaSection}
<div class="cards">${list
    .map((device) => deviceMediaCard({ family, device, csrf, enabled, canControl, now }))
    .join("\n  ")}</div>
<section class="card" aria-labelledby="trust-heading">
  <h2 id="trust-heading">How much each phone is managed</h2>
  <p class="meta">The ladder is a promise about growing up: guided → balanced → autonomous →
  graduated. A level is recorded here and shown to the child, so "when did this change" has an
  answer.</p>
</section>
<div class="cards">${list.map((device) => trustCard({ family, device, csrf, canControl, now })).join("\n  ")}</div>
<section class="card" aria-labelledby="graduation-heading">
  <h2 id="graduation-heading">The archive a graduation hands over</h2>
  <p class="meta">The policy history, the consent receipts and the unenrollment report, with a
  manifest that hashes each one. It is built from what this portal already holds; downloading it
  deletes nothing.</p>
  <ul class="list-plain">${list
    .map(
      (device) => `<li><a href="/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}/graduation">${
        escapeHtml(device.nickname)
      } — graduation manifest (JSON)</a></li>`,
    )
    .join("\n    ")}</ul>
  <p class="meta">Removing Device Owner is a separate step on the phone. This page never gives a
  phone back on the family's behalf.</p>
  <p class="sr-only">Signed in as ${escapeHtml(email)}.</p>
</section>`;
}
