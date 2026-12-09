// @ts-check
// The household: adults and their tiers, children, and which screen belongs to whom.
//
// Every mutation here is a POST that redirects. A page that renders the result of a write
// is a page a reload repeats, and a role change repeated is a second audit entry that
// says somebody did something twice.

import { config } from "../env.js";
import {
  assignDeviceProfile,
  createChildProfile,
  householdOverview,
  listDevices,
  removeMember,
  setMemberRole,
  updateChildProfile,
} from "../lib/queries.js";
import { formErrorPath } from "../lib/portal-controls.js";
import { householdPage } from "../views.js";
import { formValue } from "./form-values.js";
import { familyLayout, html } from "./page-frame.js";
import { ensureCsrf } from "./session-cookie.js";
import { getCookie } from "hono/cookie";

/**
 * @param {any} c
 * @returns {string}
 */
function householdPath(c) {
  return `/f/${c.get("family").id}/household`;
}

/**
 * The CSRF token, then the sentence on the page the form came from. One helper so every
 * POST here refuses the same way.
 *
 * @param {any} c
 * @returns {boolean}
 */
function csrfOk(c) {
  return formValue(c, "csrf") === getCookie(c, config.csrfCookie);
}

/**
 * Turn an RPC failure into the one word the page will look up.
 *
 * @param {any} error
 * @returns {string}
 */
function failureKey(error) {
  const code = String(error?.code ?? "");
  if (code.includes("PT409") && String(error?.message ?? "").includes("LAST_OWNER")) return "role-last-owner";
  if (code.includes("PT403")) return "role-forbidden";
  if (code.includes("PT400") || code.includes("PT404")) return "child-invalid";
  return "child-failed";
}

export async function getHousehold(c) {
  const client = c.get("client");
  const session = c.get("session");
  /** @type {any} */
  const family = c.get("family");

  const [overview, devices] = await Promise.all([
    householdOverview(client, family.id),
    listDevices(client, family.id),
  ]);

  return html(
    c,
    familyLayout(c, {
      title: `Household · ${family.name}`,
      email: session.email,
      familyId: family.id,
      current: "household",
      body: householdPage({
        family,
        role: /** @type {any} */ (overview.role),
        members: overview.members,
        children: overview.children,
        devices,
        csrf: ensureCsrf(c),
        notice: c.req.query("notice") ?? "",
        error:
          c.req.query("error") === "session"
            ? "That form expired, so nothing was changed. Try again."
            : "",
      }),
    }),
  );
}

export async function postMemberRole(c) {
  const client = c.get("client");
  const family = c.get("family");
  const back = householdPath(c);
  if (!csrfOk(c)) return c.redirect(formErrorPath(back), 303);

  const role = String(formValue(c, "role") ?? "").trim();
  const expires = String(formValue(c, "expires_at") ?? "").trim();

  // A date input is a day, and access should end at the end of it rather than at its
  // midnight — otherwise "until Friday" stops working on Thursday night.
  const expiresAt = expires.length === 10 ? `${expires}T23:59:59Z` : null;

  try {
    await setMemberRole(client, {
      familyId: family.id,
      userId: c.req.param("userId"),
      role,
      expiresAt,
    });
  } catch (error) {
    return c.redirect(`${back}?error=${failureKey(error)}`, 303);
  }
  return c.redirect(`${back}?notice=member-role-saved`, 303);
}

export async function postMemberRemove(c) {
  const client = c.get("client");
  const family = c.get("family");
  const back = householdPath(c);
  if (!csrfOk(c)) return c.redirect(formErrorPath(back), 303);

  try {
    await removeMember(client, { familyId: family.id, userId: c.req.param("userId") });
  } catch (error) {
    return c.redirect(`${back}?error=${failureKey(error)}`, 303);
  }
  return c.redirect(`${back}?notice=member-removed`, 303);
}

export async function postChildCreate(c) {
  const client = c.get("client");
  const family = c.get("family");
  const back = householdPath(c);
  if (!csrfOk(c)) return c.redirect(formErrorPath(back), 303);

  try {
    await createChildProfile(client, {
      familyId: family.id,
      name: String(formValue(c, "name") ?? ""),
      timezone: String(formValue(c, "timezone") ?? "").trim() || null,
    });
  } catch (error) {
    return c.redirect(`${back}?error=${failureKey(error)}`, 303);
  }
  return c.redirect(`${back}?notice=child-created`, 303);
}

export async function postChildUpdate(c) {
  const client = c.get("client");
  const family = c.get("family");
  const back = householdPath(c);
  if (!csrfOk(c)) return c.redirect(formErrorPath(back), 303);

  const grace = String(formValue(c, "offline_grace_seconds") ?? "").trim();
  try {
    await updateChildProfile(client, {
      profileId: c.req.param("profileId"),
      name: String(formValue(c, "name") ?? "").trim() || null,
      timezone: String(formValue(c, "timezone") ?? "").trim() || null,
      offlineGraceSeconds: grace === "" ? null : Number(grace),
    });
  } catch (error) {
    return c.redirect(`${back}?error=${failureKey(error)}`, 303);
  }
  return c.redirect(`${back}?notice=child-updated`, 303);
}

export async function postChildDevice(c) {
  const client = c.get("client");
  const family = c.get("family");
  const back = householdPath(c);
  if (!csrfOk(c)) return c.redirect(formErrorPath(back), 303);

  try {
    await assignDeviceProfile(client, {
      deviceId: String(formValue(c, "device_id") ?? ""),
      profileId: c.req.param("profileId"),
    });
  } catch (error) {
    return c.redirect(`${back}?error=${failureKey(error)}`, 303);
  }
  return c.redirect(`${back}?notice=device-assigned`, 303);
}
