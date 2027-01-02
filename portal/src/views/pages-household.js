// @ts-check
// The household page: who is in it, what each child may use, and which screens are theirs.
//
// Two things were invisible in the product before this page. The adults a family shares a
// child with — an owner could invite a co-parent but could not see, name or change what
// that person may do — and the fact that a limit belongs to a *child*, not to a phone, so
// a phone and a tablet can be one budget and one "today".
//
// The page is drawn for every tier and editable only where the matrix allows: an owner
// manages adults, an owner or parent manages children and screens, a viewer reads the
// limit summary and nothing else. The controls are not hidden by CSS — a tier that cannot
// change a role is not sent a form that posts one, and the database refuses it anyway.

import { t, tp } from "../i18n/index.js";
import { duration, escapeHtml } from "../lib/format.js";
import { prettifyPackage } from "../lib/usage.js";
import { badNotice, noticeSentence } from "./copy.js";
import { timeElement } from "./primitives.js";

/** @typedef {"owner" | "parent" | "viewer"} HouseholdRole */

/**
 * @param {{family: any, role: HouseholdRole, members?: any[], children?: any[], devices?: any[], csrf: string, notice?: string, error?: string, flash?: string}} opts
 */
export function householdPage({
  family,
  role,
  members = [],
  children = [],
  devices = [],
  csrf,
  notice = "",
  error = "",
  flash = "",
}) {
  const canManageAdults = role === "owner";
  const canManageChildren = role === "owner" || role === "parent";
  const activeOwners = members.filter((m) => m.role === "owner" && m.status === "active");

  return `
<h1>${t("household.heading", { family: escapeHtml(family.name) })}</h1>
${noticeSentence(notice)}
${error ? badNotice(error) : ""}
${flash ? `<div class="notice ok" role="status">${escapeHtml(flash)}</div>` : ""}
<p class="lede">${t("household.lede", {
    adults: tp("household.adultsCount", members.length),
    children: tp("household.childrenCount", children.length),
    screens: tp("household.screensCount", devices.length),
  })}</p>
<p class="meta"><a href="/f/${family.id}">${t("body.w11b.pages-household.1")}</a></p>

<p class="meta">${t("household.rolesSummary", {
    owner: `<strong>${t("household.roleWord.owner")}</strong>`,
    parent: `<strong>${t("household.roleWord.parent")}</strong>`,
    viewer: `<strong>${t("household.roleWord.viewer")}</strong>`,
    role: `<strong>${escapeHtml(role)}</strong>`,
  })}</p>

${
    role === "owner" || role === "parent"
      ? `<p class="meta">${t("household.custodyKeysNote", {
          link: `<a href="/f/${family.id}/custody/keys">${t("household.custodyKeysLink")}</a>`,
        })}</p>`
      : ""
  }

${membersSection({ family, members, csrf, canManageAdults, activeOwners })}
${childrenSection({ family, children, devices, csrf, canManageChildren })}
`;
}

/**
 * @param {{family: any, members: any[], csrf: string, canManageAdults: boolean, activeOwners: any[]}} opts
 */
function membersSection({ family, members, csrf, canManageAdults, activeOwners }) {
  const rows = members
    .map((member) => {
      const onlyOwner =
        member.role === "owner" && member.status === "active" && activeOwners.length === 1;
      // timeElement() already emits the <time> element with an exact title.
      const expiry = member.expires_at
        ? timeElement(member.expires_at)
        : t("household.noEndDate");
      const controls =
        canManageAdults && member.status === "active"
          ? `<form method="post" action="/f/${family.id}/household/members/${member.user_id}/role" class="row">
      <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
      <label class="sr-only" for="role-${member.user_id}">${t("household.roleForLabel", { name: escapeHtml(member.display_name) })}</label>
      <select id="role-${member.user_id}" name="role">
        <option value="owner"${member.role === "owner" ? " selected" : ""}>${t("household.role.owner")}</option>
        <option value="parent"${member.role === "parent" ? " selected" : ""}>${t("household.role.parent")}</option>
        <option value="viewer"${member.role === "viewer" ? " selected" : ""}>${t("household.role.viewer")}</option>
      </select>
      <label class="sr-only" for="expires-${member.user_id}">${t("household.accessEndsForLabel", { name: escapeHtml(member.display_name) })}</label>
      <input id="expires-${member.user_id}" name="expires_at" type="date" value="${escapeHtml(dateValue(member.expires_at))}">
      <button type="submit"${onlyOwner ? ' disabled aria-describedby="last-owner-hint"' : ""}>${t("household.saveRoleButton")}</button>
    </form>
    ${
      member.is_self
        ? `<p class="meta">${t("household.selfLeavingHint", { link: `<a href="/sign-out">${t("household.accountPageLink")}</a>` })}</p>`
        : `<form method="post" action="/f/${family.id}/household/members/${member.user_id}/remove" class="row">
      <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
      <button type="submit"${onlyOwner ? ' disabled aria-describedby="last-owner-hint"' : ""}>${t("household.removeMemberButton", { name: escapeHtml(member.display_name) })}</button>
    </form>`
    }`
          : canManageAdults
            ? `<p class="meta">${t("household.noLongerMember")}</p>`
            : "";

      return `<tr>
      <td data-label="${escapeHtml(t("household.colAdult"))}">${escapeHtml(member.display_name)}${member.is_self ? ` <span class="pill">${t("household.youPill")}</span>` : ""}</td>
      <td data-label="${escapeHtml(t("household.colRole"))}"><span class="pill">${escapeHtml(member.role)}</span></td>
      <td data-label="${escapeHtml(t("household.colAccessEnds"))}">${expiry}</td>
      <td data-label="${escapeHtml(t("household.colChange"))}">${controls}</td>
    </tr>`;
    })
    .join("");

  return `<section class="panel" aria-labelledby="members-heading">
  <h2 id="members-heading">${t("body.w11b.pages-household.6")}</h2>
  ${
    canManageAdults
      ? `<p class="meta" id="last-owner-hint">${t("household.lastOwnerHint")}</p>`
      : `<p class="meta">${t("household.ownerOnlyHint")}</p>`
  }
  <table class="table-cards">
    <thead><tr><th scope="col">${t("household.colAdult")}</th><th scope="col">${t("household.colRole")}</th><th scope="col">${t("household.colAccessEnds")}</th><th scope="col">${t("household.colChange")}</th></tr></thead>
    <tbody>${rows}</tbody>
  </table>
</section>`;
}

/**
 * @param {{family: any, children: any[], devices: any[], csrf: string, canManageChildren: boolean}} opts
 */
function childrenSection({ family, children, devices, csrf, canManageChildren }) {
  if (children.length === 0) {
    return `<section class="panel" aria-labelledby="children-heading">
  <h2 id="children-heading">${t("household.childrenHeading")}</h2>
  <p class="meta">${t("body.w11b.pages-household.7")}</p>
  ${canManageChildren ? createChildForm({ family, csrf }) : ""}
</section>`;
  }

  const cards = children.map((child) => childCard({ family, child, devices, csrf, canManageChildren })).join("");

  return `<section class="panel" aria-labelledby="children-heading">
  <h2 id="children-heading">${t("household.childrenHeading")}</h2>
  <p class="meta">${t("body.w11b.pages-household.8")}</p>
  <div class="cards dashboard-grid">${cards}</div>
  ${canManageChildren ? createChildForm({ family, csrf }) : ""}
</section>`;
}

/**
 * @param {{family: any, child: any, devices: any[], csrf: string, canManageChildren: boolean}} opts
 */
function childCard({ family, child, devices, csrf, canManageChildren }) {
  const budget = Number(child.budget_seconds ?? 0);
  const used = Number(child.used_seconds ?? 0);
  const overshoot = Number(child.overshoot_seconds ?? 0);
  const apps = Array.isArray(child.apps) ? child.apps : [];
  const childDevices = Array.isArray(child.devices) ? child.devices : [];
  const assigned = new Set(childDevices.map((/** @type {any} */ d) => d.id));
  const elsewhere = devices.filter((/** @type {any} */ d) => !assigned.has(d.id));

  const figure =
    budget === 0
      ? `<p class="meta">${t("body.w11b.pages-household.9")}</p>`
      : `<p class="meta">${
          overshoot > 0
            ? t("household.childUsageOver", {
                used: escapeHtml(duration(used)),
                budget: escapeHtml(duration(budget)),
                over: `<strong>${t("household.pastSharedLimit", { overshoot: escapeHtml(duration(overshoot)) })}</strong>`,
              })
            : t("household.childUsage", {
                used: escapeHtml(duration(used)),
                budget: escapeHtml(duration(budget)),
              })
        }</p>`;

  const appRows = apps.length
    ? `<table class="table-cards">
    <thead><tr><th scope="col">${t("household.colApp")}</th><th scope="col">${t("household.colUsed")}</th><th scope="col">${t("household.colLimit")}</th></tr></thead>
    <tbody>${apps
      .map((/** @type {any} */ app) => {
        const over = Number(app.overshoot_seconds ?? 0) > 0;
        return `<tr>
        <td data-label="${escapeHtml(t("household.colApp"))}">${escapeHtml(prettifyPackage(app.package))}<br><span class="meta">${escapeHtml(app.package)}</span></td>
        <td data-label="${escapeHtml(t("household.colUsed"))}">${escapeHtml(duration(Number(app.used_seconds ?? 0)))}</td>
        <td data-label="${escapeHtml(t("household.colLimit"))}">${escapeHtml(duration(Number(app.budget_seconds ?? 0)))}${
          over ? ` <span class="pill warn">${t("household.overBy", { overshoot: escapeHtml(duration(Number(app.overshoot_seconds))) })}</span>` : ""
        }</td>
      </tr>`;
      })
      .join("")}</tbody></table>`
    : `<p class="meta">${t("body.w11b.pages-household.10")}</p>`;

  const screenRows = childDevices.length
    ? `<ul class="plain-list">${childDevices
        .map(
          (/** @type {any} */ device) => `<li>${escapeHtml(device.nickname)}${
            device.stale
              ? ` <span class="pill warn">${t("household.quietSince", { time: timeElement(device.last_seen_at, t("household.neverCheckedIn")) })}</span>`
              : ` <span class="meta">${t("household.checkedIn", { time: timeElement(device.last_seen_at, t("household.recently")) })}</span>`
          }</li>`,
        )
        .join("")}</ul>`
    : `<p class="meta">${t("body.w11b.pages-household.11")}</p>`;

  const splitNotice = child.split_brain
    ? `<div class="notice warn" role="status">
    <p>${t("household.splitBrainNotice", { lead: `<strong>${t("body.w11b.pages-household.12")}</strong>` })}</p>
  </div>`
    : "";

  const assign =
    canManageChildren && elsewhere.length
      ? `<form method="post" action="/f/${family.id}/household/children/${child.profile_id}/devices" class="row">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <label for="device-${child.profile_id}">${t("household.moveScreenLabel")}</label>
    <select id="device-${child.profile_id}" name="device_id">
      ${elsewhere
        .map((/** @type {any} */ device) => `<option value="${device.id}">${escapeHtml(device.nickname)}</option>`)
        .join("")}
    </select>
    <button type="submit">${t("household.moveButton")}</button>
  </form>`
      : "";

  const edit = canManageChildren
    ? `<details>
    <summary>${t("body.w11b.pages-household.14")}</summary>
    <form method="post" action="/f/${family.id}/household/children/${child.profile_id}" class="stack">
      <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
      <label class="block"><span>${t("household.nameLabel")}</span>
        <input name="name" value="${escapeHtml(child.name)}" maxlength="60" required></label>
      <label class="block"><span>${t("household.timezoneLabel")}</span>
        <input name="timezone" value="${escapeHtml(child.timezone)}" autocomplete="off"></label>
      <label class="block"><span>${t("body.w11b.pages-household.15")}</span>
        <input name="offline_grace_seconds" type="number" inputmode="numeric" min="0" max="900" step="30" value="${escapeHtml(child.offline_grace_margin_seconds)}"></label>
      <p class="meta">${t("body.w11b.pages-household.16")}</p>
      <button type="submit">${t("household.saveChildButton")}</button>
    </form>
  </details>`
    : "";

  return `<article class="card">
  <div class="card-head"><h3>${escapeHtml(child.name)}</h3><span class="pill">${escapeHtml(child.timezone)}</span></div>
  ${splitNotice}
  ${figure}
  ${appRows}
  <h4>${t("household.screensHeading")}</h4>
  ${screenRows}
  ${assign}
  ${edit}
</article>`;
}

/**
 * @param {{family: any, csrf: string}} opts
 */
function createChildForm({ family, csrf }) {
  return `<details>
  <summary>${t("household.addChildSummary")}</summary>
  <form method="post" action="/f/${family.id}/household/children" class="stack">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <label class="block"><span>${t("household.nameLabel")}</span>
      <input name="name" maxlength="60" required></label>
    <label class="block"><span>${t("household.timezoneOptionalLabel")}</span>
      <input name="timezone" autocomplete="off" placeholder="${escapeHtml(t("household.timezonePlaceholder"))}"></label>
    <p class="meta">${t("body.w11b.pages-household.17")}</p>
    <button type="submit">${t("household.addChildButton")}</button>
  </form>
</details>`;
}

/**
 * A `date` input holds `YYYY-MM-DD`; anything else (a full timestamp, a bad value) is not
 * something to re-render into one.
 *
 * @param {unknown} value
 * @returns {string}
 */
function dateValue(value) {
  const text = String(value ?? "");
  return /^\d{4}-\d{2}-\d{2}/.test(text) ? text.slice(0, 10) : "";
}
