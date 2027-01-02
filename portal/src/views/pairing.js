// @ts-check
// Pairing, invites, and the home-address card.

import { t } from "../i18n/index.js";
import { escapeHtml, timeUntil } from "../lib/format.js";
import { pairingQrSvg, spokenCode } from "../lib/qr-svg.js";
import { badNotice } from "./copy.js";
import { distanceWords, timeElement } from "./primitives.js";

/**
 * "Set up your child's phone": the code, or the way to ask for one.
 *
 * This is the body of the first screen a parent meets when the family has no phone
 * reporting to it — the exact moment the product used to leave them with "Open the app on
 * the child's phone and enter a pairing code" and no code.
 *
 * This is a body rather than a panel of its own. It used to render `<div class="panel">`
 * and the overview wrapped it in `<details class="panel">`, so a parent with a paired phone
 * saw two borders for one section, two names for it ("Add another phone" and "Set up your
 * child's phone"), and — the sentence that made this a defect rather than untidiness —
 * "No phone is reporting to this family yet" printed directly above a card listing that
 * phone. `firstPhone` is that fact, passed by the page that knows it.
 *
 * With a code in hand the same eight characters are shown three ways: grouped the way they
 * are typed, spelled out for the ear (the visible code is `aria-hidden`, so a screen reader
 * hears "B 8 C 4 B A C 2" once rather than a word that sounds like "bate"), and as a square
 * a camera reads. The expiry is a `<time datetime>`, not a phrase, and asking again is a
 * form in the panel: a lapsed code used to be replaced only by reloading the page and
 * hoping the one-time cookie handed the button back.
 *
 * @param {{csrf: string, familyId: string, code?: string, expiresAt?: string,
 *   error?: string, firstPhone?: boolean}} opts
 */
export function pairingPanel({
  csrf,
  familyId,
  code = "",
  expiresAt = "",
  error = "",
  firstPhone = true,
}) {
  const failure = error ? badNotice(error) : "";
  const action = `/f/${escapeHtml(familyId)}/pairing-code`;
  const csrfField = `<input type="hidden" name="csrf" value="${escapeHtml(csrf)}">`;

  // The other way to set up a phone: a Device Owner phone is provisioned from a factory
  // reset, where a typed code is the hardest thing to do, so the link is offered before
  // the code rather than buried on a settings page.
  const zeroTouch = `<p class="meta">${t("pairing.zeroTouchLine", {
    link: `<a href="/f/${escapeHtml(familyId)}/devices/provision-qr">${t("pairing.zeroTouchLink")}</a>`,
  })}</p>`;

  if (!code) {
    return `${failure}<p>${firstPhone ? t("pairing.noPhoneFirst") : t("pairing.noPhoneAnother")}</p>
<form method="post" action="${action}">
  ${csrfField}
  <button type="submit">${t("pairing.getCodeButton")}</button>
</form>
${zeroTouch}`;
  }

  // Grouped the way it will be typed. The server ignores separators
  // (normalise_pairing_code), so this is cosmetic — but "7NTA9PM2" in one run is a
  // transcription error waiting to happen for someone reading it in drugstore glasses.
  const shown = code.length === 8 ? `${code.slice(0, 4)}-${code.slice(4)}` : code;
  // The same eight characters as a picture. A camera does in one press what reading a
  // code aloud does in eight, so the square and the letters sit beside each other and
  // say the same thing; the letters stay, because a phone with a cracked lens or a
  // parent on the other end of a phone call cannot use a photograph.
  const qr = pairingQrSvg(code);
  const how = qr ? t("pairing.howWithQr") : t("pairing.howWithoutQr");
  return `${failure}<div class="notice ok" role="status">
  <div class="pair">
    ${qr ? `<div class="pair-qr">${qr}</div>` : ""}
    <div class="pair-words">
      <p><strong aria-hidden="true">${t("pairing.codeLabel", { code: `<span class="code">${escapeHtml(shown)}</span>` })}</strong><span class="sr-only">${t("pairing.codeSpoken", { code: escapeHtml(spokenCode(code)) })}</span></p>
      <p class="meta">${how}</p>
      <p class="meta">${t("pairing.worksOnceExpires", { expires: timeElement(expiresAt, timeUntil(expiresAt)) })}</p>
      <form method="post" action="${action}" class="inline">
        ${csrfField}
        <button type="submit" class="secondary">${t("pairing.getNewCodeButton")}</button>
      </form>
      <p class="meta">${t("body.w11b.pairing.3")}</p>
      ${zeroTouch}
    </div>
  </div>
</div>`;
}

/**
 * "Add the other parent." The invite RPC has always existed; without this the join half
 * of the first screen had nothing to join.
 *
 * Two states, one name. A link in hand is a panel with a heading, because what is on
 * screen is the invitation itself; before that the form sits behind a disclosure, because
 * a family with one parent should not be asked to invite someone on every visit. The
 * expiry is a `<time datetime>` in both, so a reader that can use a timestamp is given one
 * rather than a phrase.
 *
 * @param {{csrf: string, familyId: string, link?: string, expiresAt?: string, error?: string}} opts
 */
export function invitePanel({ csrf, familyId, link = "", expiresAt = "", error = "" }) {
  const failure = error ? badNotice(error) : "";
  const expires = timeElement(expiresAt, timeUntil(expiresAt));
  if (link) {
    return `<section class="panel" id="invite">
  <h2>${t("body.w11b.pairing.4")}</h2>
  ${failure}
  <p>${t("body.w11b.pairing.5")}</p>
  <p><code class="invite">${escapeHtml(link)}</code></p>
  <p class="meta">${t("pairing.worksOnceExpires", { expires })}</p>
</section>`;
  }
  return `<details class="panel" id="invite">
  <summary>${t("body.w11b.pairing.6")}</summary>
  ${failure}
  <p>${t("body.w11b.pairing.7")}</p>
  <form method="post" action="/f/${escapeHtml(familyId)}/invite">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <button type="submit">${t("body.w11b.pairing.8")}</button>
  </form>
</details>`;
}

/**
 * "Is she home?" — the persona's first question, answerable only once a parent has said
 * where home is. The product never infers it, so before that the panel asks, and the
 * point it offers is a place the phone actually reported, named with its age.
 *
 * Withdrawing it is a `<details class="confirm">` rather than a button under the sentence:
 * this is the one control on the page that deletes the only point the family ever
 * declared, and it sat a scroll-thumb's width from the text saying home was set. The
 * confirmation says what goes and what stays, because "forget" sounds larger than it is —
 * the location samples the phone reported are untouched.
 *
 * @param {{csrf: string, familyId: string, home: any, newestFix: any, notice?: string}} opts
 */
export function homePanel({ csrf, familyId, home, newestFix, notice = "" }) {
  if (home) {
    return `<section class="panel" id="home">
  <h2>${t("pairing.homeHeading")}</h2>
  <p class="lede">${t("pairing.homeRadiusLede", { radius: escapeHtml(String(home.radius_m)), setAt: timeElement(home.set_at) })}</p>
  <details class="confirm">
  <summary>${t("body.w11b.pairing.9")}</summary>
  <p class="meta">${t("body.w11b.pairing.10")}</p>
  <form method="post" action="/f/${escapeHtml(familyId)}/home/clear">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <button type="submit" class="secondary">${t("body.w11b.pairing.11")}</button>
  </form>
  </details>
</section>`;
  }
  if (!newestFix) {
    return `<section class="panel" id="home">
  <h2>${t("pairing.homeHeading")}</h2>
  <p>${notice
    ? t("pairing.homeNeedsBothWithNotice", { notice: escapeHtml(notice) })
    : t("pairing.homeNeedsBoth")}</p>
  <p class="meta">${t("body.w11b.pairing.12")}</p>
</section>`;
  }
  return `<section class="panel" id="home">
  <h2>${t("pairing.homeHeading")}</h2>
  <p>${newestFix.accuracy_m
    ? t("pairing.homeSetIntroWithAccuracy", {
        when: timeElement(newestFix.observed_at),
        accuracy: escapeHtml(distanceWords(newestFix.accuracy_m)),
      })
    : t("pairing.homeSetIntro", { when: timeElement(newestFix.observed_at) })}</p>
  <form method="post" action="/f/${escapeHtml(familyId)}/home">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <input type="hidden" name="source" value="last_seen">
    <label for="home-radius">${t("body.w11b.pairing.13")}</label>
    <select id="home-radius" name="radius_m">
      <option value="100">${t("pairing.radius100")}</option>
      <option value="150" selected>${t("body.w11b.pairing.14")}</option>
      <option value="300">${t("pairing.radius300")}</option>
      <option value="1000">${t("body.w11b.pairing.15")}</option>
    </select>
    <button type="submit">${t("body.w11b.pairing.16")}</button>
  </form>
</section>`;
}

/**
 * Decides what the last position actually supports. Pure, so the awkward cases can be
 * tested without a database or a page.
 *
 * The rule this replaces was `distance <= radius + accuracy`, which was wrong in two
 * directions: a coarsened fix (a ~1 km grid, reporting a correspondingly huge accuracy)
 * made the slack swallow the radius so *everything* read "At home", and an accuracy wider
 * than the circle was treated as evidence of being inside it rather than of not knowing.
 *
 * @param {{distance_m: number|null, accuracy_m: number|null, radius_m: number,
 *          precision?: string|null, observed_at?: string|null,
 *          sample_age_seconds?: number|null}} input
 * @returns {{kind: "unknown"|"cannot-tell"|"home"|"away", reason?: string,
 *            distance_m?: number, accuracy_m?: number}}
 */
export function homeAnswer(input) {
  const radius = Number(input?.radius_m);
  const distance = input?.distance_m === null || input?.distance_m === undefined
    ? null : Number(input.distance_m);
  const accuracy = input?.accuracy_m === null || input?.accuracy_m === undefined
    ? null : Number(input.accuracy_m);
  const precision = input?.precision ?? null;

  if (distance === null || Number.isNaN(distance) || !Number.isFinite(radius)) {
    return { kind: "unknown" };
  }
  // A coarsened position cannot place a phone inside a circle measured in metres.
  if (precision !== null && precision !== "exact") {
    return { kind: "cannot-tell", reason: "coarse", distance_m: distance, accuracy_m: accuracy };
  }
  // Inside the circle but outside the accuracy is not a finding.
  if (accuracy !== null && Number.isFinite(accuracy) && accuracy > radius) {
    return { kind: "cannot-tell", reason: "imprecise", distance_m: distance, accuracy_m: accuracy };
  }
  if (distance <= radius) {
    return { kind: "home", distance_m: distance, accuracy_m: accuracy };
  }
  return { kind: "away", distance_m: distance, accuracy_m: accuracy };
}

/** One sentence per phone, answering the question the card is for. */
export function homeLine(status, home) {
  // Silence was the worst answer available. Without a home the card said nothing at all
  // about where the child is — the one question this product exists to answer — and the
  // control that fixes it sat unmentioned at the bottom of the same page.
  if (!home) {
    return `<p class="meta">${t("pairing.noHomeSet", {
      title: `<strong>${t("pairing.noHomeSetTitle")}</strong>`,
      link: `<a href="#home">${t("pairing.chooseHomeLink")}</a>`,
    })}</p>`;
  }
  if (!status) return `<p class="meta">${t("body.w11b.pairing.19")}</p>`;
  if (status.observed_at === null || status.observed_at === undefined) {
    return `<p class="meta">${t("body.w11b.pairing.20")}</p>`;
  }
  // `<time datetime>` rather than a phrase: every "last seen" on the page is the same kind
  // of fact, and a reader that can use a timestamp should get one.
  const seen = timeElement(status.observed_at);
  const answer = homeAnswer({ ...status, radius_m: home.radius_m });

  // A position from hours ago is a fact about then. Saying so once, plainly, is the
  // difference between a diary and a claim of live tracking.
  const ageSeconds = Number(status.sample_age_seconds ?? 0);
  const stale = ageSeconds > 2 * 60 * 60
    ? `<p class="meta">${t("body.w11b.pairing.21")}</p>`
    : "";

  if (answer.kind === "unknown") return `<p class="meta">${t("pairing.lastSeen", { seen })}</p>`;
  if (answer.kind === "cannot-tell") {
    const why = answer.reason === "coarse"
      ? t("pairing.cannotTellCoarse")
      : t("pairing.cannotTellImprecise", {
          accuracy: escapeHtml(distanceWords(answer.accuracy_m)),
          radius: escapeHtml(String(home.radius_m)),
        });
    return `<p class="meta">${t("pairing.cannotTellLine", {
      lead: `<strong>${t("pairing.cannotTellLead")}</strong>`,
      why,
      seen,
    })}</p>${stale}`;
  }
  return answer.kind === "home"
    ? `<p class="meta">${t("pairing.atHomeLine", { lead: `<strong>${t("pairing.atHomeLead")}</strong>`, seen })}</p>${stale}`
    : `<p class="meta">${t("pairing.awayLine", { lead: `<strong>${t("pairing.awayLead", { distance: escapeHtml(distanceWords(answer.distance_m)) })}</strong>`, seen })}</p>${stale}`;
}
