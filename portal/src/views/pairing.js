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
  const zeroTouch = `<p class="meta">${t("body.w11b.pairing.1")}<a href="/f/${escapeHtml(familyId)}/devices/provision-qr">${t("body.w11b.pairing.2")}</a> instead of typing.</p>`;

  if (!code) {
    return `${failure}<p>${firstPhone
      ? "No phone is reporting to this family yet. Get a code, then type it into the app on your child's phone."
      : "Get a code, then type it into the app on your child's phone. Each phone needs its own."}</p>
<form method="post" action="${action}">
  ${csrfField}
  <button type="submit">Get a pairing code</button>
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
  const how = qr
    ? `Point your child's phone camera at the square, or type it into the Phone Diary app,
      where it says "Pairing code from the parent".`
    : `Type it into the Phone Diary app, where it says "Pairing code from the parent".`;
  return `${failure}<div class="notice ok" role="status">
  <div class="pair">
    ${qr ? `<div class="pair-qr">${qr}</div>` : ""}
    <div class="pair-words">
      <p><strong aria-hidden="true">Pairing code: <span class="code">${escapeHtml(shown)}</span></strong><span class="sr-only">Pairing code: ${escapeHtml(spokenCode(code))}.</span></p>
      <p class="meta">${how}</p>
      <p class="meta">It works once and expires ${timeElement(expiresAt, timeUntil(expiresAt))}.</p>
      <form method="post" action="${action}" class="inline">
        ${csrfField}
        <button type="submit" class="secondary">Get a new code</button>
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
  <div class="row invite-link-row">
    <span id="invite-link-code"><code class="invite">${escapeHtml(link)}</code></span>
    <button type="button" class="secondary" data-copy-target="invite-link-code" data-copy-feedback="invite-copy-status" data-copy-done="${escapeHtml(t("invite.copied"))}" data-copy-fallback="${escapeHtml(t("invite.copyFallback"))}">${escapeHtml(t("invite.copy"))}</button>
  </div>
  <p class="meta" id="invite-copy-status" role="status" aria-live="polite" data-enhance-only hidden></p>
  <p class="meta">It works once and expires ${expires}.</p>
</section>`;
  }
  return `<details class="panel" id="invite">
  <summary>${t("body.w11b.pairing.6")}</summary>
  ${failure}
  <p>${t("body.w11b.pairing.7")}</p>
  <form method="post" action="/f/${escapeHtml(familyId)}/invite" class="stack">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <label class="block" for="invite-role"><span>${escapeHtml(t("invite.roleLabel"))}</span>
      <select id="invite-role" name="role">
        <option value="parent" selected>${escapeHtml(t("invite.roleParent"))}</option>
        <option value="viewer">${escapeHtml(t("invite.roleViewer"))}</option>
      </select>
    </label>
    <label class="block" for="invite-email"><span>${escapeHtml(t("invite.emailLabel"))}</span>
      <input id="invite-email" name="email" type="email" autocomplete="off" placeholder="${escapeHtml(t("invite.emailPlaceholder"))}">
    </label>
    <div>
      <button type="submit">${t("body.w11b.pairing.8")}</button>
    </div>
  </form>
</details>`;
}

/**
 * Active pending invites for a household, with one-click Revoke controls.
 *
 * Only non-accepted, non-revoked, unexpired invites are shown as active pending rows.
 * Never renders any bearer token or hash (none is returned by `rpc_list_invites_v1`).
 *
 * @param {{familyId: string, invites?: any[], csrf: string, now?: number}} opts
 */
export function pendingInvitesSection({ familyId, invites = [], csrf, now = Date.now() }) {
  const active = (Array.isArray(invites) ? invites : []).filter((inv) => {
    if (!inv || inv.revoked_at || inv.accepted_at) return false;
    const exp = Date.parse(String(inv.expires_at ?? ""));
    return !Number.isFinite(exp) || exp > now;
  });

  if (active.length === 0) {
    return `<section class="panel" id="pending-invites" aria-labelledby="pending-invites-heading">
  <h2 id="pending-invites-heading">${escapeHtml(t("invite.pendingHeading"))}</h2>
  <p class="meta">${escapeHtml(t("invite.pendingEmpty"))}</p>
</section>`;
  }

  const rows = active
    .map((inv) => {
      const email = String(inv.email ?? "").trim();
      const expiry = inv.expires_at
        ? timeElement(inv.expires_at, timeUntil(inv.expires_at))
        : "";
      return `<tr>
      <td data-label="${escapeHtml(t("invite.colRole"))}"><span class="pill">${escapeHtml(inv.role)}</span></td>
      <td data-label="${escapeHtml(t("invite.colEmail"))}">${email ? escapeHtml(email) : `<span class="meta">${escapeHtml(t("invite.anyEmail"))}</span>`}</td>
      <td data-label="${escapeHtml(t("invite.colExpires"))}">${expiry}</td>
      <td data-label="${escapeHtml(t("invite.colAction"))}">
        <form method="post" action="/f/${escapeHtml(familyId)}/household/invites/${escapeHtml(inv.id)}/revoke" class="row">
          <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
          <button type="submit" class="secondary">${escapeHtml(t("invite.revoke"))}</button>
        </form>
      </td>
    </tr>`;
    })
    .join("");

  return `<section class="panel" id="pending-invites" aria-labelledby="pending-invites-heading">
  <h2 id="pending-invites-heading">${escapeHtml(t("invite.pendingHeading"))}</h2>
  <table class="table-cards">
    <thead><tr><th scope="col">${escapeHtml(t("invite.colRole"))}</th><th scope="col">${escapeHtml(t("invite.colEmail"))}</th><th scope="col">${escapeHtml(t("invite.colExpires"))}</th><th scope="col">${escapeHtml(t("invite.colAction"))}</th></tr></thead>
    <tbody>${rows}</tbody>
  </table>
</section>`;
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
  <h2>Home</h2>
  <p class="lede">A phone counts as home when it is within ${escapeHtml(String(home.radius_m))} m
  of the place you set, ${timeElement(home.set_at)}.</p>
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
  <h2>Home</h2>
  <p>To answer "is your child home", the portal needs two things: a place you call home, and
  a location from the phone. Neither is here yet${notice ? ` — ${escapeHtml(notice)}` : ""}.</p>
  <p class="meta">${t("body.w11b.pairing.12")}</p>
</section>`;
  }
  return `<section class="panel" id="home">
  <h2>Home</h2>
  <p>Set home and this page will tell you whether the phone is there. This uses the last
  place the phone was seen — ${timeElement(newestFix.observed_at)}${
    newestFix.accuracy_m ? `, accurate to about ${escapeHtml(distanceWords(newestFix.accuracy_m))}` : ""
  }. If your child is not home right now, set this another time, from home.</p>
  <form method="post" action="/f/${escapeHtml(familyId)}/home">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <input type="hidden" name="source" value="last_seen">
    <label for="home-radius">${t("body.w11b.pairing.13")}</label>
    <select id="home-radius" name="radius_m">
      <option value="100">Within 100 m — a house</option>
      <option value="150" selected>${t("body.w11b.pairing.14")}</option>
      <option value="300">Within 300 m — a small block</option>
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
    return `<p class="meta"><strong>No home set.</strong> <a href="#home">${t("body.w11b.pairing.17")}</a>${t("body.w11b.pairing.18")}</p>`;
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

  if (answer.kind === "unknown") return `<p class="meta">Last seen ${seen}.</p>`;
  if (answer.kind === "cannot-tell") {
    const why = answer.reason === "coarse"
      ? "location is only approximate — to about a kilometre"
      : `the phone is accurate to about ${escapeHtml(distanceWords(answer.accuracy_m))} and the circle is ${escapeHtml(String(home.radius_m))} m`;
    return `<p class="meta"><strong>Can't tell</strong> whether your child is home: ${escapeHtml(why)}. Last seen ${seen}.</p>${stale}`;
  }
  return answer.kind === "home"
    ? `<p class="meta"><strong>At home</strong> · last seen ${seen}</p>${stale}`
    : `<p class="meta"><strong>${escapeHtml(distanceWords(answer.distance_m))} from home</strong> · last seen ${seen}</p>${stale}`;
}
