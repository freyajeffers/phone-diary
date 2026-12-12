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
<h1>Household · ${escapeHtml(family.name)}</h1>
${noticeSentence(notice)}
${error ? badNotice(error) : ""}
${flash ? `<div class="notice ok" role="status">${escapeHtml(flash)}</div>` : ""}
<p class="lede">${members.length === 1 ? "One adult" : `${members.length} adults`} · ${
    children.length === 1 ? "1 child" : `${children.length} children`
  } · ${devices.length === 1 ? "1 screen" : `${devices.length} screens`}.</p>
<p class="meta"><a href="/f/${family.id}">Back to household overview</a></p>

<p class="meta">What each tier may do: an <strong>owner</strong> manages adults, the household
and its phones; a <strong>parent</strong> sets limits and reads the diary; a
<strong>viewer</strong> sees the time-limit summary only. You are signed in as
<strong>${escapeHtml(role)}</strong>.</p>

${
    role === "owner" || role === "parent"
      ? `<p class="meta"><a href="/f/${family.id}/custody/keys">Custody keys</a> — the two
         parents' keys that a policy, an offboarding, a reset or a deletion has to carry once
         this household is in split custody.</p>`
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
        : "No end date";
      const controls =
        canManageAdults && member.status === "active"
          ? `<form method="post" action="/f/${family.id}/household/members/${member.user_id}/role" class="row">
      <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
      <label class="sr-only" for="role-${member.user_id}">Role for ${escapeHtml(member.display_name)}</label>
      <select id="role-${member.user_id}" name="role">
        <option value="owner"${member.role === "owner" ? " selected" : ""}>Owner</option>
        <option value="parent"${member.role === "parent" ? " selected" : ""}>Parent</option>
        <option value="viewer"${member.role === "viewer" ? " selected" : ""}>Viewer</option>
      </select>
      <label class="sr-only" for="expires-${member.user_id}">Access ends (optional) for ${escapeHtml(member.display_name)}</label>
      <input id="expires-${member.user_id}" name="expires_at" type="date" value="${escapeHtml(dateValue(member.expires_at))}">
      <button type="submit"${onlyOwner ? ' disabled aria-describedby="last-owner-hint"' : ""}>Save role</button>
    </form>
    ${
      member.is_self
        ? `<p class="meta">That is you. Leaving is on the <a href="/sign-out">account page</a>.</p>`
        : `<form method="post" action="/f/${family.id}/household/members/${member.user_id}/remove" class="row">
      <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
      <button type="submit"${onlyOwner ? ' disabled aria-describedby="last-owner-hint"' : ""}>Remove ${escapeHtml(member.display_name)}</button>
    </form>`
    }`
          : canManageAdults
            ? `<p class="meta">No longer a member.</p>`
            : "";

      return `<tr>
      <td data-label="Adult">${escapeHtml(member.display_name)}${member.is_self ? ` <span class="pill">you</span>` : ""}</td>
      <td data-label="Role"><span class="pill">${escapeHtml(member.role)}</span></td>
      <td data-label="Access ends">${expiry}</td>
      <td data-label="Change">${controls}</td>
    </tr>`;
    })
    .join("");

  return `<section class="panel" aria-labelledby="members-heading">
  <h2 id="members-heading">Adults in this household</h2>
  ${
    canManageAdults
      ? `<p class="meta" id="last-owner-hint">A family always keeps one owner, so the last
  one cannot be demoted or removed. Give somebody else the owner role first.</p>`
      : `<p class="meta">Only an owner can change these. Roles are enforced by the database,
  not by this page.</p>`
  }
  <table class="table-cards">
    <thead><tr><th scope="col">Adult</th><th scope="col">Role</th><th scope="col">Access ends</th><th scope="col">Change</th></tr></thead>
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
  <h2 id="children-heading">Children</h2>
  <p class="meta">No child is set up yet. Pairing a phone creates one named after the phone.</p>
  ${canManageChildren ? createChildForm({ family, csrf }) : ""}
</section>`;
  }

  const cards = children.map((child) => childCard({ family, child, devices, csrf, canManageChildren })).join("");

  return `<section class="panel" aria-labelledby="children-heading">
  <h2 id="children-heading">Children</h2>
  <p class="meta">A limit belongs to the child, not the phone. Two screens filed under one
  child share one budget and one "today", so 30 minutes of chat is 30 minutes across both.</p>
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
      ? `<p class="meta">Nothing is limited today, so there is no shared budget to spend.</p>`
      : `<p class="meta">${escapeHtml(duration(used))} of ${escapeHtml(duration(budget))} used today${
          overshoot > 0 ? ` · <strong>${escapeHtml(duration(overshoot))} past the shared limit</strong>` : ""
        }.</p>`;

  const appRows = apps.length
    ? `<table class="table-cards">
    <thead><tr><th scope="col">App</th><th scope="col">Used</th><th scope="col">Limit</th></tr></thead>
    <tbody>${apps
      .map((/** @type {any} */ app) => {
        const over = Number(app.overshoot_seconds ?? 0) > 0;
        return `<tr>
        <td data-label="App">${escapeHtml(prettifyPackage(app.package))}<br><span class="meta">${escapeHtml(app.package)}</span></td>
        <td data-label="Used">${escapeHtml(duration(Number(app.used_seconds ?? 0)))}</td>
        <td data-label="Limit">${escapeHtml(duration(Number(app.budget_seconds ?? 0)))}${
          over ? ` <span class="pill warn">over by ${escapeHtml(duration(Number(app.overshoot_seconds)))}</span>` : ""
        }</td>
      </tr>`;
      })
      .join("")}</tbody></table>`
    : `<p class="meta">No app on this child's screens has a limit yet.</p>`;

  const screenRows = childDevices.length
    ? `<ul class="plain-list">${childDevices
        .map(
          (/** @type {any} */ device) => `<li>${escapeHtml(device.nickname)}${
            device.stale
              ? ` <span class="pill warn">quiet since ${escapeHtml(timeElement(device.last_seen_at, "before this device ever checked in"))}</span>`
              : ` <span class="meta">checked in ${escapeHtml(timeElement(device.last_seen_at, "recently"))}</span>`
          }</li>`,
        )
        .join("")}</ul>`
    : `<p class="meta">No screen is filed under this child yet.</p>`;

  const splitNotice = child.split_brain
    ? `<div class="notice warn" role="status">
    <p><strong>One of these screens has been quiet for a while.</strong> It keeps counting
    on its own until it reconnects, so this figure may be lower than what the household
    actually spent. The difference is counted as overshoot when it checks in.</p>
  </div>`
    : "";

  const assign =
    canManageChildren && elsewhere.length
      ? `<form method="post" action="/f/${family.id}/household/children/${child.profile_id}/devices" class="row">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <label for="device-${child.profile_id}">Move a screen here</label>
    <select id="device-${child.profile_id}" name="device_id">
      ${elsewhere
        .map((/** @type {any} */ device) => `<option value="${device.id}">${escapeHtml(device.nickname)}</option>`)
        .join("")}
    </select>
    <button type="submit">Move</button>
  </form>`
      : "";

  const edit = canManageChildren
    ? `<details>
    <summary>Change this child's settings</summary>
    <form method="post" action="/f/${family.id}/household/children/${child.profile_id}" class="stack">
      <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
      <label class="block"><span>Name</span>
        <input name="name" value="${escapeHtml(child.name)}" maxlength="60" required></label>
      <label class="block"><span>Timezone</span>
        <input name="timezone" value="${escapeHtml(child.timezone)}" autocomplete="off"></label>
      <label class="block"><span>Offline grace margin, in seconds</span>
        <input name="offline_grace_seconds" type="number" inputmode="numeric" min="0" max="900" step="30" value="${escapeHtml(child.offline_grace_margin_seconds)}"></label>
      <p class="meta">How long a screen may keep enforcing on its own after its last check-in.
      Past nine hundred seconds its own count is a guess, so the limit allows no more.</p>
      <button type="submit">Save child</button>
    </form>
  </details>`
    : "";

  return `<article class="card">
  <div class="card-head"><h3>${escapeHtml(child.name)}</h3><span class="pill">${escapeHtml(child.timezone)}</span></div>
  ${splitNotice}
  ${figure}
  ${appRows}
  <h4>Screens</h4>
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
  <summary>Add a child</summary>
  <form method="post" action="/f/${family.id}/household/children" class="stack">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <label class="block"><span>Name</span>
      <input name="name" maxlength="60" required></label>
    <label class="block"><span>Timezone (optional)</span>
      <input name="timezone" autocomplete="off" placeholder="Same as the household"></label>
    <p class="meta">A second child has their own budget and their own "today". Leaving the
    timezone blank uses the household's.</p>
    <button type="submit">Add child</button>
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
