// @ts-check
// The family chooser and the family overview.

import { publicBaseUrl } from "../auth.js";
import { familyChooserPage } from "../lib/family-chooser.js";
import {
  INVITE_CREATED_COOKIE,
  decodeInviteCreated,
  inviteCreatedPath,
  inviteLink,
} from "../lib/portal-controls.js";
import {
  deviceApps,
  deviceCapabilities,
  deviceUsage,
  familyDeletionStatus,
  latestGuardEvent,
  listDevices,
  listFamilies,
  pendingTimeRequests,
  releaseOverview,
  usageForDate,
} from "../lib/queries.js";
import { topApps } from "../lib/usage.js";
import { clientFor } from "../session.js";
import { formErrorSentence, layout, noFamilyPage, overviewPage, errorPage } from "../views.js";
import { denialPage, isForbidden, isNotFound } from "../lib/access.js";
import { homePicture } from "./family-actions.js";
import { familyLayout, html } from "./page-frame.js";
import { ensureCsrf, loadSession, signInRedirect } from "./session-cookie.js";
import { deleteCookie, getCookie } from "hono/cookie";

// ---------------------------------------------------------------------------
// Root: pick a family
// ---------------------------------------------------------------------------
export async function getHome(c) {
  const session = await loadSession(c);
  if (!session) return signInRedirect(c);

  const client = clientFor(session);
  const families = await listFamilies(client);

  if (families.length === 0) return c.redirect("/start", 303);
  if (families.length === 1) return c.redirect(`/f/${families[0].id}`, 303);

  return html(
    c,
    layout({
      title: "Families",
      email: session.email,
      body:
        families.length > 1
          ? familyChooserPage(families)
          : noFamilyPage({ families, email: session.email }),
    }),
  );
}

// ---------------------------------------------------------------------------
// Overview
// ---------------------------------------------------------------------------

/**
 * Fetches all per-device overview data concurrently.
 *
 * Independent device-scoped reads (`pendingTimeRequests`, `latestGuardEvent`,
 * `deviceApps`, `deviceCapabilities`, and `deviceUsage`) run in parallel, and
 * `usageForDate` starts immediately once `deviceUsage` returns a `local_day`.
 * Errors from `deviceUsage` (and `usageForDate`) are returned on the result
 * object instead of rejecting `Promise.all` so `getFamilyPage` can enforce
 * deterministic 403/404 handling in `devices` order.
 *
 * @param {any} client
 * @param {any} device
 */
async function fetchDeviceOverview(client, device) {
  const [asks, guardEvent, labels, caps, usageResult] = await Promise.all([
    // A child who asked for more time is waiting on this page too: the same pending rows
    // the Requests page lists, collected per device because the query is device-scoped.
    // The overview is where a parent looks first, so the ask cannot be one click away.
    pendingTimeRequests(client, device.id).then((rows) =>
      rows.map((a) => ({ ...a, device_id: device.id })),
    ),
    // When each phone last said its limit switch was turned off. The banner can then give a
    // time instead of only a state — "not enforced" is today, "switched off 2h ago" is a fact.
    latestGuardEvent(client, device.id),
    // "org.lineageos.jelly" is not an app name a parent can recognise, and the ask list
    // needs the same labels the "most used" line just resolved.
    deviceApps(client, device.id)
      .then((apps) => Object.fromEntries(apps.map((a) => [a.package_name, a.label])))
      .catch(() => ({})),
    // "Alert the parent" means the overview, not one page deeper: a limit that is not
    // being enforced is the one thing a parent must not have to go looking for.
    deviceCapabilities(client, device.id),
    // One RPC per device, each carrying its own basis. Summing buckets here would let the
    // page print a figure it cannot justify — the defect this replaced.
    (async () => {
      let forDevice;
      try {
        forDevice = await deviceUsage(client, device.id);
      } catch (error) {
        return { error, forDevice: null, rows: [], rowsError: null };
      }
      // Asked for the same day the headline figure is about, so the two lines cannot
      // disagree; summed buckets here would be the defect that figure replaced.
      try {
        const rows = forDevice.local_day
          ? await usageForDate(client, device.id, forDevice.local_day)
          : [];
        return { error: null, forDevice, rows, rowsError: null };
      } catch (rowsError) {
        return { error: null, forDevice, rows: [], rowsError };
      }
    })(),
  ]);

  return { device, asks, guardEvent, labels, caps, usageResult };
}

export async function getFamilyPage(c) {
  const client = c.get("client");
  const session = c.get("session");
  /** @type {any} */
  const family = c.get("family");
  const csrf = ensureCsrf(c);

  // Only an owner is offered the way to end the family, and only an owner may read the
  // status RPC. A parent's page changes in one way while a deletion is in flight: the
  // banner the middleware already draws says the family is closing. `familyGuard` already
  // loaded the membership role onto `family.role`.
  const role = family.role;
  const isOwner = role === "owner";
  // A parent who is not the owner sees the notice while a deletion is pending — they are
  // the second signature it may be waiting for — and never the form that starts one.
  const isParent = isOwner || role === "parent";

  // Wave 1 (in route): independent family-level reads.
  // - Every member can read the deletion notice (W12-02G): a child whose family is
  //   scheduled for deletion sees the same 72-hour cooling-off banner, without the receipt code.
  // - The pause bar is drawn from the same RPC the autonomy page reads, so the two
  //   surfaces can never disagree about whether the family is paused or whether
  //   Release 0.3 is switched on. A failure here is not fatal: the overview keeps
  //   working without the bar rather than losing the page to one optional card.
  const [deletion, devices, release] = await Promise.all([
    familyDeletionStatus(client, family.id).catch(() => null),
    /** @type {Promise<any[]>} */ (listDevices(client, family.id)),
    releaseOverview(client, family.id).catch(() => null),
  ]);

  // Wave 2+3 (in route): all per-device reads in parallel across devices, overlapped with
  // `homePicture` for owners and parents (never invoked for viewers, so a viewer request
  // never triggers an unnecessary audited location RPC).
  const [deviceResults, homeData] = await Promise.all([
    Promise.all(devices.map((device) => fetchDeviceOverview(client, device))),
    isParent ? homePicture(client, family.id) : Promise.resolve({}),
  ]);

  // Preserve deterministic error handling in `devices` order before assembling results or
  // consuming one-time cookies.
  for (const { device, usageResult } of deviceResults) {
    if (usageResult.error) {
      const error = usageResult.error;
      // A viewer's usage read is refused by the database with FORBIDDEN. The page is
      // about these phones' usage, so the answer is a 403 that says so — not a 500 with
      // the database's word in it, and not an overview full of zeros that reads as "no
      // usage". A missing device would be a 404; the family guard already opened this
      // household, so a refusal is the only thing that can come back here.
      if (isForbidden(error)) {
        return denialPage(c, {
          reason: "overview",
          family,
          device,
          current: "overview",
          backHref: `/f/${family.id}`,
        });
      }
      if (isNotFound(error)) {
        return html(
          c,
          familyLayout(c, { title: "Not found", email: session.email, body: errorPage({ message: "That device is not part of this family." }) }),
          404,
        );
      }
      throw error;
    }
    if (usageResult.rowsError) {
      throw usageResult.rowsError;
    }
  }

  const asks = deviceResults.flatMap((r) => r.asks);
  const guardByDevice = Object.fromEntries(deviceResults.map((r) => [r.device.id, r.guardEvent]));
  /** @type {Map<string, string>} */
  const appLabels = new Map();
  /** @type {Record<string, any>} */
  const usage = {};
  /** @type {Record<string, Array<{package: string, label: string, seconds: number}>>} */
  const topByDevice = {};
  const guardOff = [];

  for (const { device, labels, caps, usageResult } of deviceResults) {
    usage[device.id] = usageResult.forDevice;
    for (const [pkg, label] of Object.entries(labels)) appLabels.set(pkg, label);
    topByDevice[device.id] = topApps(usageResult.rows, { labels });

    const accessibility = caps.find((cap) => cap.capability === "accessibility");
    // Two sources, because either can lag. The capability row is written on sync and
    // said "granted" for minutes after the service was disabled; the transition event
    // is written the moment the watchdog notices. A parent should learn about a
    // switch that is off from whichever noticed first.
    const reportedOff = accessibility && accessibility.state !== "granted";
    const eventOff = guardByDevice[device.id]?.event_type === "GUARD_DISABLED";
    if (reportedOff || eventOff) {
      guardOff.push({ id: device.id, nickname: device.nickname, checkedAt: accessibility?.checked_at });
    }
  }

  return html(
    c,
    familyLayout(c, {
      title: family.name,
      email: session.email,
      familyId: family.id,
      current: "overview",
      body: overviewPage({
        devices, usage, topByDevice, family, email: session.email, csrf,
        asks, appLabels,
        familyState: family.deletion_state ?? "active",
        isOwner,
        isParent,
        deletion,
        release,
        guardByDevice,
        guardOff,
        // A code issued by the POST arrives once, via a cookie, and is cleared as it is read.
        ...(() => {
          const issued = getCookie(c, "pd_pair_code");
          if (!issued) return { pairingCode: "", pairingExpiresAt: "" };
          const [code, expiresAt] = issued.split("|");
          deleteCookie(c, "pd_pair_code", { path: "/" });
          return { pairingCode: code ?? "", pairingExpiresAt: expiresAt ?? "" };
        })(),
        // An invite link is a bearer credential: the POST parks the token in a one-time
        // cookie scoped to this family's page, this page reads it once and expires it, and
        // the bar never sees it. Rebuilt from the current public base rather than stored as
        // a URL, so a portal that moved cannot hand out a link to where it used to be.
        ...(() => {
          const raw = getCookie(c, INVITE_CREATED_COOKIE);
          if (!raw) return { inviteLink: "", inviteExpiresAt: "" };
          const path = inviteCreatedPath(family.id);
          if (path) deleteCookie(c, INVITE_CREATED_COOKIE, { path });
          const issued = decodeInviteCreated(raw);
          if (!issued) return { inviteLink: "", inviteExpiresAt: "" };
          return {
            inviteLink: inviteLink(publicBaseUrl(c.req.raw), issued.token),
            inviteExpiresAt: issued.expiresAt,
          };
        })(),
        notice: c.req.query("notice") ?? "",
        error: formErrorSentence(c.req.query("error")),
        ...homeData,
      }),
    }),
  );
}
