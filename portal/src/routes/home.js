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
  familyOverview,
  listFamilies,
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
export async function getFamilyPage(c) {
  const client = c.get("client");
  const session = c.get("session");
  /** @type {any} */
  const family = c.get("family");
  const csrf = ensureCsrf(c);

  // Only an owner is offered the way to end the family, and only an owner may read the
  // status RPC. A parent's page changes in one way while a deletion is in flight: the
  // banner the middleware already draws says the family is closing.
  // Reuse the membership role that `familyGuard` already fetched and attached to `family`.
  const role = family.role ?? "";
  const isOwner = role === "owner";
  // A parent who is not the owner sees the notice while a deletion is pending — they are
  // the second signature it may be waiting for — and never the form that starts one.
  const isParent = isOwner || role === "parent";

  // Collapse all non-location household and per-device reads into one composite RPC,
  // while keeping Class D location reads (`homePicture`) isolated and running in parallel
  // for owner/parent roles so a failed location audit write never breaks the overview.
  let overview;
  let picture;
  try {
    [overview, picture] = await Promise.all([
      familyOverview(client, family.id),
      isParent
        ? homePicture(client, family.id)
        : Promise.resolve({ home: null, homeStatus: { devices: [] }, newestFix: null }),
    ]);
  } catch (error) {
    // A viewer's usage read is refused by the database with FORBIDDEN when devices exist.
    // The page is about these phones' usage, so the answer is a 403 that says so — not a
    // 500 with the database's word in it, and not an overview full of zeros that reads as
    // "no usage".
    if (isForbidden(error)) {
      return denialPage(c, {
        reason: "overview",
        family,
        device: null,
        current: "overview",
        backHref: `/f/${family.id}`,
      });
    }
    if (isNotFound(error)) {
      return html(
        c,
        familyLayout(c, {
          title: "Not found",
          email: session.email,
          body: errorPage({ message: "That device is not part of this family." }),
        }),
        404,
      );
    }
    throw error;
  }

  const deletion = overview.deletion ?? null;
  const release = overview.release ?? null;
  /** @type {any[]} */
  const devices = overview.devices ?? [];

  // A child who asked for more time is waiting on this page too: the same pending rows
  // the Requests page lists, collected per device in the composite overview.
  const asks = devices.flatMap((d) =>
    (d.pending_time_requests ?? []).map((a) => ({ ...a, device_id: d.id })),
  );

  // When each phone last said its limit switch was turned off. The banner can then give a
  // time instead of only a state — "not enforced" is today, "switched off 2h ago" is a fact.
  const guardByDevice = Object.fromEntries(
    devices.map((d) => [d.id, d.latest_guard_event ?? null]),
  );

  /** @type {Map<string, string>} */
  const appLabels = new Map();

  // Each device carries its own usage basis computed by rpc_device_usage_v1 inside
  // rpc_family_overview_v1, alongside usage_rows for that same local_day and apps with
  // KNOWN_PACKAGES overrides applied by familyOverview.
  /** @type {Record<string, any>} */
  const usage = {};
  /** @type {Record<string, Array<{package: string, label: string, seconds: number}>>} */
  const topByDevice = {};
  for (const device of devices) {
    const forDevice = device.usage ?? { seconds: 0, basis: "today" };
    usage[device.id] = forDevice;

    const labels = Object.fromEntries(
      (device.apps ?? [])
        .filter((a) => a.package ?? a.package_name)
        .map((a) => [a.package ?? a.package_name, a.label]),
    );
    // "org.lineageos.jelly" is not an app name a parent can recognise, and the ask list
    // needs the same labels the "most used" line just resolved.
    for (const [pkg, label] of Object.entries(labels)) appLabels.set(pkg, label);
    const rows = forDevice.local_day ? (device.usage_rows ?? []) : [];
    topByDevice[device.id] = topApps(rows, { labels });
  }

  // "Alert the parent" means the overview, not one page deeper: a limit that is not
  // being enforced is the one thing a parent must not have to go looking for.
  const guardOff = [];
  for (const d of devices) {
    const caps = d.capabilities ?? [];
    const accessibility = caps.find((cap) => cap.capability === "accessibility");
    // Two sources, because either can lag. The capability row is written on sync and
    // said "granted" for minutes after the service was disabled; the transition event
    // is written the moment the watchdog notices. A parent should learn about a
    // switch that is off from whichever noticed first.
    const reportedOff = accessibility && accessibility.state !== "granted";
    const eventOff = guardByDevice[d.id]?.event_type === "GUARD_DISABLED";
    if (reportedOff || eventOff) {
      guardOff.push({ id: d.id, nickname: d.nickname, checkedAt: accessibility?.checked_at });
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
        // The pause bar is drawn from the same RPC the autonomy page reads, so the two
        // surfaces can never disagree about whether the family is paused or whether
        // Release 0.3 is switched on.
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
        ...picture,
      }),
    }),
  );
}
