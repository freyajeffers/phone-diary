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

import { t, tp } from "../i18n/index.js";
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
  <p><strong>${t("body.pages-release03.1")}</strong></p>
  <p class="meta">${t("release03.gate.missing", { items: missing.map((item) => escapeHtml(item)).join("; ") })}</p>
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
  const heading = `<h2 id="family-pause-heading">${t("release03.pause.heading")}</h2>`;
  // One link, drawn in every branch, so the way to the rest of Release 0.3 does not depend
  // on whether a pause happens to be running.
  const more = moreHref
    ? `<p class="meta"><a href="${escapeHtml(moreHref)}">${t("body.pages-release03.2")}</a></p>`
    : "";

  if (!enabled) {
    return `<section class="card" aria-labelledby="family-pause-heading">
  ${heading}
  <p class="meta">${t("body.pages-release03.3")}</p>
  ${more}
</section>`;
  }

  if (live) {
    return `<section class="card" aria-labelledby="family-pause-heading">
  ${heading}
  <div class="notice">
    <p>${tp("release03.pause.liveSummary", pause.device_count, {
      lead: `<strong>${t("release03.pause.pausedLead")}</strong>`,
      count: escapeHtml(String(pause.device_count)),
      time: `<time datetime="${escapeHtml(isoDateTime(pause.expires_at))}">${escapeHtml(timeUntil(pause.expires_at, now))}</time>`,
    })}</p>
    ${pause.reason ? `<p class="meta">${t("release03.pause.reasonLine", { reason: escapeHtml(pause.reason) })}</p>` : ""}
    <p class="meta">${t("body.pages-release03.4")}</p>
  </div>
  ${canControl
      ? `<form method="post" action="/f/${escapeHtml(family.id)}/pause/end">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <button type="submit">${t("release03.pause.endButton")}</button>
  </form>`
      : ""}
  ${more}
</section>`;
  }

  if (!canControl) {
    return `<section class="card" aria-labelledby="family-pause-heading">
  ${heading}
  <p class="meta">${t("body.pages-release03.5")}</p>
  ${more}
</section>`;
  }

  return `<section class="card" aria-labelledby="family-pause-heading">
  ${heading}
  <p class="meta">${t("body.pages-release03.6")}</p>
  <form method="post" action="/f/${escapeHtml(family.id)}/pause" class="stack">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <fieldset class="chips" id="pause-length">
      <legend>${t("release03.pause.howLong")}</legend>
      ${PAUSE_CHOICES.map(
        (choice) => `<label class="chip"><input type="radio" name="minutes" value="${choice.minutes}"${
          choice.minutes === 30 ? " checked" : ""
        }><span>${escapeHtml(choice.label)}</span></label>`,
      ).join("\n      ")}
    </fieldset>
    <label for="pause-reason">${t("release03.pause.whyOptional")}</label>
    <input id="pause-reason" name="reason" maxlength="160" autocomplete="off">
    <button type="submit">${t("release03.pause.heading")}</button>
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
    ? `<div class="notice warn"><p>${t("release03.media.pendingNotice", {
        lead: `<strong>${t("release03.media.pendingLead")}</strong>`,
        until: escapeHtml(timeUntil(pending.expires_at, now)),
      })}</p>
  <p class="meta">${t("body.pages-release03.7")}</p></div>`
    : "";

  const askForm =
    enabled && canControl && !device.graduated && !pending
      ? `<form method="post" action="/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}/media" class="stack">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <label for="${kindId}">${t("release03.media.whatToAsk")}</label>
    <select id="${kindId}" name="kind">
      ${MEDIA_KINDS.map((kind) => `<option value="${escapeHtml(kind.id)}">${escapeHtml(kind.label)} — ${escapeHtml(kind.sentence)}</option>`).join("\n      ")}
    </select>
    <button type="submit">${t("release03.media.askButton")}</button>
    <p class="meta">${t("body.pages-release03.8")}</p>
  </form>`
      : "";

  const artifactsList =
    artifacts.length > 0
      ? `<h3>${t("release03.media.capturedHeading")}</h3>
  <ul class="list-plain">${artifacts
    .map(
      (/** @type {any} */ artifact) => `<li><a href="/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}/media/${escapeHtml(artifact.id)}/playback">${
        escapeHtml(mediaKindLabel(artifact.kind))
      } · ${escapeHtml(captureLength(artifact.duration_seconds))}</a>
    <span class="meta">${t("release03.media.deletedAutomatically", { until: escapeHtml(timeUntil(artifact.expires_at, now)) })}</span></li>`,
    )
    .join("\n    ")}</ul>
  <p class="meta">${t("body.pages-release03.9")}</p>`
      : "";

  const graduated = device.graduated
    ? `<p class="meta">${t("body.pages-release03.10")}</p>`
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
  return MEDIA_KINDS.find((kind) => kind.id === id)?.label ?? t("release03.media.captureFallback");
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
  if (!Number.isFinite(value) || value <= 0) return tp("release03.media.seconds", 1, { count: "1" });
  const rounded = Math.round(value * 10) / 10;
  return tp("release03.media.seconds", rounded, { count: String(rounded) });
}

/** @param {string | null} level */
function levelSentence(level) {
  const found = level ? trustLevel(level) : null;
  return found ? t("release03.trust.levelLine", { name: found.name }) : t("release03.trust.noLevelYet");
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
    ? `<p class="meta">${
        last
          ? t("release03.trust.nowWithDate", {
              name: `<strong>${escapeHtml(current.name)}</strong>`,
              time: `<time datetime="${escapeHtml(isoDateTime(last.recorded_at))}">${escapeHtml(isoDateTime(last.recorded_at).slice(0, 10))}</time>`,
            })
          : t("release03.trust.nowOnly", { name: `<strong>${escapeHtml(current.name)}</strong>` })
      }</p>`
    : `<p class="meta">${t("body.pages-release03.11")}</p>`;

  const history =
    Array.isArray(device.history) && device.history.length > 0
      ? `<details><summary>${t("release03.trust.everyChange")}</summary>
    <ul class="list-plain">${device.history
      .map(
        (/** @type {any} */ row) => `<li><span class="meta">${escapeHtml(isoDateTime(row.recorded_at).slice(0, 10))}</span>
      ${escapeHtml(row.from_level ?? t("release03.trust.noLevel"))} → ${escapeHtml(row.to_level)}</li>`,
      )
      .join("\n      ")}</ul></details>`
      : "";

  if (device.graduated || !canControl) {
    return `<article class="panel" aria-labelledby="${headingId}">
  <h3 id="${headingId}">${escapeHtml(device.nickname)}</h3>
  ${currentLine}
  ${device.graduated
      ? `<p class="meta">${t("body.pages-release03.12")}</p>`
      : `<p class="meta">${t("body.pages-release03.13")}</p>`}
  ${history}
</article>`;
  }

  return `<article class="panel" aria-labelledby="${headingId}">
  <h3 id="${headingId}">${escapeHtml(device.nickname)}</h3>
  ${currentLine}
  <form method="post" action="/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}/trust-level" class="stack">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <fieldset class="chips" id="${headingId}-levels">
      <legend>${t("release03.trust.moveToLegend")}</legend>
      ${TRUST_LEVELS.map(
        (level) => `<label class="chip"><input type="radio" name="level" value="${escapeHtml(level.id)}"${
          level.id === device.trust_level ? " checked" : ""
        }><span>${escapeHtml(level.name)}</span></label>`,
      ).join("\n      ")}
    </fieldset>
    <p class="meta">${t("body.pages-release03.14")}</p>
    <button type="submit" class="secondary">${t("release03.trust.recordButton")}</button>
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
  <h2 id="media-heading">${t("body.pages-release03.15")}</h2>
  <p class="meta">${t("body.w11b.pages-release03.1")}</p>
</section>`;

  return `<h1>${t("release03.page.heading")}</h1>
<p class="lede">${t("release03.page.lede", {
    family: escapeHtml(family.name),
    phones: tp("release03.page.phoneCount", list.length),
  })}</p>
${error ? `<div class="notice bad" role="alert"><p>${escapeHtml(error)}</p></div>` : ""}
${notice ? `<div class="notice" role="status"><p>${escapeHtml(notice)}</p></div>` : ""}
${gateNotice(gate ?? {})}
${familyPauseBar({ family, csrf, pause, canControl, enabled, now })}
${mediaSection}
<div class="cards">${list
    .map((device) => deviceMediaCard({ family, device, csrf, enabled, canControl, now }))
    .join("\n  ")}</div>
<section class="card" aria-labelledby="trust-heading">
  <h2 id="trust-heading">${t("body.pages-release03.16")}</h2>
  <p class="meta">${t("body.w11b.pages-release03.2")}</p>
</section>
<div class="cards">${list.map((device) => trustCard({ family, device, csrf, canControl, now })).join("\n  ")}</div>
<section class="card" aria-labelledby="graduation-heading">
  <h2 id="graduation-heading">${t("body.pages-release03.17")}</h2>
  <p class="meta">${t("body.w11b.pages-release03.3")}</p>
  <ul class="list-plain">${list
    .map(
      (device) => `<li><a href="/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}/graduation">${t("release03.graduation.manifestLink", {
        device: escapeHtml(device.nickname),
      })}</a></li>`,
    )
    .join("\n    ")}</ul>
  <p class="meta">${t("body.w11b.pages-release03.4")}</p>
  <p class="sr-only">${t("release03.page.signedInAs", { email: escapeHtml(email) })}</p>
</section>`;
}
