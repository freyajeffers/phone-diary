// @ts-check
// The phone page, its live fragment, and the Device Owner page.

import { breakGlassErrorKey, breakGlassScope } from "../lib/breakglass.js";
import { captureFromSignedRevision, captureReconciliation } from "../lib/capture-policy.js";
import { deviceTimezone, todayInLocalZone } from "../lib/format.js";
import {
  DEVICE_RECOVERY_CODE_COOKIE,
  RESTORE_CODE_COOKIE,
  decodeRecoveryCode,
  decodeRestoreCode,
  formErrorPath,
  recoveryCodeIsFresh,
  restoreCodeIsFresh,
  restoreCodePath,
} from "../lib/portal-controls.js";
import {
  breakglassStatus,
  capturePolicy,
  deriveBreakglassCode,
  deviceApps,
  deviceCapabilities,
  deviceUsage,
  getDevice,
  getPolicy,
  latestAcknowledgement,
  latestLocation,
  latestRevision,
  latestUsageDate,
  pendingTimeRequests,
  recentCommands,
  usageForDate,
} from "../lib/queries.js";
import { denialPage, isForbidden, isNotFound } from "../lib/access.js";
import { FLASH_KEYS } from "../lib/ux-helpers.js";
import {
  breakglassPage,
  deviceControlsPage,
  deviceLiveFragment,
  deviceOwnerPage,
  devicePage,
  deviceSettingsPage,
  errorPage,
  formErrorSentence,
  countdownScript,
  dangerConfirmationScript,
  liveRefreshScript,
  liveRefreshUrl,
  managedPhonePage,
} from "../views.js";
import { familyLayout, html } from "./page-frame.js";
import { formValue } from "./form-values.js";
import { ensureCsrf } from "./session-cookie.js";
import { deleteCookie, getCookie } from "hono/cookie";

// ---------------------------------------------------------------------------
// Device routes act only on a device that belongs to the family in the path.
// RLS would reject a foreign device anyway; this makes the answer a plain 404
// instead of an error page with a stack trace.
// ---------------------------------------------------------------------------
export async function deviceInFamily(client, family, deviceId) {
  const device = await getDevice(client, deviceId);
  return device && device.family_id === family.id ? device : null;
}

/**
 * The family's phones as the merge picker needs them: every live row, this one included.
 *
 * `listDevices` is the overview's list and hides revoked rows, but a parent folding a
 * duplicate in may be choosing the *revoked* one as the survivor - the real phone was
 * removed by mistake and the stale row is what is left. Tombstones are excluded by the
 * caller (they are not phones), and a row that is already a tombstone cannot be a
 * survivor at all.
 *
 * @param {any} client
 * @param {string} familyId
 */
export async function familyPhonesForMerge(client, familyId) {
  const { data, error } = await client
    .from("devices")
    .select("id, nickname, model, enrollment_state, tombstone_kind")
    .eq("family_id", familyId)
    .order("created_at", { ascending: true });
  if (error) throw new Error(error.message);
  return data ?? [];
}

export async function getDeviceManaged(c) {
  const session = c.get("session");
  const family = c.get("family");
  // The family in this path is what the page speaks for. A parent can belong to more than
  // one household, and row-level security then lets her read a phone in either — so
  // reading the device by id alone renders the other household's phone under this one's
  // name and navigation. The device has to be this family's, or it is not here.
  const device = await deviceInFamily(c.get("client"), family, c.req.param("deviceId"));
  if (!device) return html(c, familyLayout(c, { title: "Not found", email: session.email, body: errorPage({ message: "That device is not part of this family." }) }), 404);

  return html(
    c,
    familyLayout(c, {
      title: "Fully managed",
      email: session.email,
      familyId: family.id,
      current: "overview",
      body: managedPhonePage({ device, family, email: session.email }),
    }),
  );
}

export async function getDeviceLive(c) {
  /** @type {any} */
  const client = c.get("client");
  /** @type {any} */
  const family = c.get("family");
  const deviceId = c.req.param("deviceId");
  const device = await deviceInFamily(client, family, deviceId);
  if (!device) return c.notFound();

  const deviceZone = deviceTimezone(device);
  const todayHere = todayInLocalZone(undefined, deviceZone);
  /** @type {any[]} */
  let usageRows = [];
  let usageDate = todayHere;
  let usageStatus = "available";
  /** @type {any} */
  let usage = null;
  /** @type {any[]} */
  let commands = [];
  /** @type {any[]} */
  let installedApps = [];
  /** @type {any[]} */
  let capabilities = [];
  try {
    usageRows = await usageForDate(client, device.id, todayHere);
    if (usageRows.length === 0) {
      const lastDay = await latestUsageDate(client, device.id);
      if (lastDay && lastDay !== todayHere) {
        usageRows = await usageForDate(client, device.id, lastDay);
        usageDate = lastDay;
      }
    }
    usageStatus = usageRows.length === 0 ? "empty" : "available";
    usage = await deviceUsage(client, device.id);
    commands = await recentCommands(client, device.id);
    installedApps = await deviceApps(client, device.id);
    // The summary is replaced wholesale by this fragment, so it has to carry the same
    // facts as the page: a fifteen-second refresh that dropped the device-admin row
    // would turn a state the phone reported into a state it did not.
    capabilities = await deviceCapabilities(client, device.id);
  } catch (error) {
    console.error("portal: live device refresh failed:", String(error));
    c.header("Cache-Control", "no-store");
    return c.body("live data unavailable", 503);
  }

  c.header("content-type", "text/html; charset=utf-8");
  c.header("Cache-Control", "no-store");
  c.header("X-Content-Type-Options", "nosniff");
  return c.body(
    deviceLiveFragment({
      device,
      family,
      usageRows,
      usageDate,
      usageIsToday: usageDate === todayHere,
      usageStatus,
      usage,
      commands,
      installedApps,
      capabilities,
      refreshUrl: liveRefreshUrl(family.id, device.id),
    }),
  );
}

export async function getDevicePage(c) {
  try {
    return await getDevicePageUnsafe(c);
  } catch (error) {
    const family = c.get("family");
    const device = await deviceInFamily(c.get("client"), family, c.req.param("deviceId"));
    if (device && isForbidden(error)) {
      return denialPage(c, {
        reason: "overview",
        family,
        device,
        current: "overview",
        backHref: `/f/${family.id}`,
      });
    }
    if (!device || isNotFound(error)) return c.notFound();
    throw error;
  }
}

/** @param {any} c */
async function getDevicePageUnsafe(c) {
  const client = c.get("client");
  const session = c.get("session");
  /** @type {any} */
  const family = c.get("family");
  const csrf = ensureCsrf(c);

  const device = await getDevice(client, c.req.param("deviceId"));
  if (!device || device.family_id !== family.id) {
    return html(c, familyLayout(c, { title: "Not found", email: session.email, body: errorPage({}) }), 404);
  }

  // "Today" means today where the phone is, not where the server is. A phone that has
  // not synced since its midnight has nothing for today; show its last reported day and
  // say which day it is, rather than an empty table that reads as "nothing happened".
  const deviceZone = deviceTimezone(device);
  const todayHere = todayInLocalZone(undefined, deviceZone);
  let usageRows = await usageForDate(client, device.id, todayHere);
  let usageDate = todayHere;
  if (usageRows.length === 0) {
    const lastDay = await latestUsageDate(client, device.id);
    if (lastDay && lastDay !== todayHere) {
      usageRows = await usageForDate(client, device.id, lastDay);
      usageDate = lastDay;
    }
  }

  const [policy, revision, ack, collectionGapResult, installedApps, capabilities] =
    await Promise.all([
      getPolicy(client, device.id),
      latestRevision(client, device.id),
      latestAcknowledgement(client, device.id),
      client
        .rpc("device_collection_gaps", { p_device: device.id })
        .then((r) => ({ data: r.data ?? null, unavailable: Boolean(r.error) || r.data == null }))
        .catch(() => ({ data: null, unavailable: true })),
      deviceApps(client, device.id),
      deviceCapabilities(client, device.id),
    ]);

  let usageBasis;
  try {
    usageBasis = await deviceUsage(client, device.id);
  } catch (error) {
    // The device page opens with this phone's usage, and that RPC is owner/parent-only.
    // A viewer must get the plain 403 the diary gives, not a 500 carrying FORBIDDEN; a
    // device outside the family is a 404.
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
      return html(c, familyLayout(c, { title: "Not found", email: session.email, body: errorPage({ message: "That device is not part of this family." }) }), 404);
    }
    throw error;
  }

  // The marker and the script tag come from one value, so a page can never carry the
  // enhancement without opting in, or opt in without the script that honours it.
  const refreshUrl = liveRefreshUrl(family.id, device.id);

  return html(
    c,
    familyLayout(c, {
      title: device.nickname,
      email: session.email,
      familyId: family.id,
      current: "overview",
      scripts: liveRefreshScript(refreshUrl),
      body: devicePage({
        device,
        liveRefreshUrl: refreshUrl,
        policy,
        revision,
        error: formErrorSentence(c.req.query("error")),
        usageRows,
        usageDate,
        usageIsToday: usageDate === todayHere,
        usage: usageBasis,
        ack,
        collectionGaps: collectionGapResult.data,
        collectionGapsUnavailable: collectionGapResult.unavailable,
        installedApps,
        capabilities,
        required: collectionGapResult.data?.required ?? [],
        family,
        email: session.email,
        csrf,
        notice: c.req.query("notice") || (c.req.query("ok") === "command" ? FLASH_KEYS.commandSent : ""),
        flash:
          c.req.query("ok") === "sync-requested"
            ? "Sync requested. Waiting for the phone to check in; this page will update automatically."
            : "",
      }),
    }),
  );
}

/** @param {any} c */
export async function getDeviceControlsPage(c) {
  try {
    return await getDeviceControlsPageUnsafe(c);
  } catch (error) {
    const family = c.get("family");
    const device = await deviceInFamily(c.get("client"), family, c.req.param("deviceId"));
    if (device && isForbidden(error)) {
      return denialPage(c, {
        reason: "overview",
        family,
        device,
        current: "controls",
        backHref: `/f/${family.id}`,
      });
    }
    if (!device || isNotFound(error)) return c.notFound();
    throw error;
  }
}

/** @param {any} c */
async function getDeviceControlsPageUnsafe(c) {
  const client = c.get("client");
  const session = c.get("session");
  /** @type {any} */
  const family = c.get("family");
  const csrf = ensureCsrf(c);

  const device = await getDevice(client, c.req.param("deviceId"));
  if (!device || device.family_id !== family.id) {
    return html(c, familyLayout(c, { title: "Not found", email: session.email, body: errorPage({}) }), 404);
  }

  const [policy, revision, commands, ack, timeRequests, collectionGapResult, location] =
    await Promise.all([
      getPolicy(client, device.id),
      latestRevision(client, device.id),
      recentCommands(client, device.id),
      latestAcknowledgement(client, device.id),
      pendingTimeRequests(client, device.id),
      client
        .rpc("device_collection_gaps", { p_device: device.id })
        .then((r) => ({ data: r.data ?? null, unavailable: Boolean(r.error) || r.data == null }))
        .catch(() => ({ data: null, unavailable: true })),
      latestLocation(client, device.id),
    ]);

  const refreshUrl = liveRefreshUrl(family.id, device.id);

  return html(
    c,
    familyLayout(c, {
      title: `Controls & Safety · ${device.nickname}`,
      email: session.email,
      familyId: family.id,
      current: "overview",
      scripts: liveRefreshScript(refreshUrl),
      body: deviceControlsPage({
        device,
        liveRefreshUrl: refreshUrl,
        policy,
        revision,
        commands,
        ack,
        timeRequests,
        location,
        required: collectionGapResult.data?.required ?? [],
        family,
        csrf,
        error: formErrorSentence(c.req.query("error")),
        notice: c.req.query("notice") || (c.req.query("ok") === "command" ? FLASH_KEYS.commandSent : ""),
      }),
    }),
  );
}

/** @param {any} c */
export async function getDeviceSettingsPage(c) {
  try {
    return await getDeviceSettingsPageUnsafe(c);
  } catch (error) {
    const family = c.get("family");
    const device = await deviceInFamily(c.get("client"), family, c.req.param("deviceId"));
    if (device && isForbidden(error)) {
      return denialPage(c, {
        reason: "overview",
        family,
        device,
        current: "settings",
        backHref: `/f/${family.id}`,
      });
    }
    if (!device || isNotFound(error)) return c.notFound();
    throw error;
  }
}

/** @param {any} c */
async function getDeviceSettingsPageUnsafe(c) {
  const client = c.get("client");
  const session = c.get("session");
  /** @type {any} */
  const family = c.get("family");
  const csrf = ensureCsrf(c);

  const device = await getDevice(client, c.req.param("deviceId"));
  if (!device || device.family_id !== family.id) {
    return html(c, familyLayout(c, { title: "Not found", email: session.email, body: errorPage({}) }), 404);
  }

  // Issued by the POST into a two-minute cookie scoped to this device's path: read once,
  // then expired.
  const restoreCode = (() => {
    const raw = getCookie(c, RESTORE_CODE_COOKIE);
    if (!raw) return null;
    const path = restoreCodePath(family.id, device.id);
    if (path) deleteCookie(c, RESTORE_CODE_COOKIE, { path });
    const issued = decodeRestoreCode(raw);
    return restoreCodeIsFresh(issued) ? issued : null;
  })();

  const recoveryCode = (() => {
    const raw = getCookie(c, DEVICE_RECOVERY_CODE_COOKIE);
    if (!raw) return null;
    deleteCookie(c, DEVICE_RECOVERY_CODE_COOKIE, { path: `/f/${family.id}/devices/${device.id}` });
    const issued = decodeRecoveryCode(raw);
    return recoveryCodeIsFresh(issued) ? issued : null;
  })();
  const recoveryState = { status: String(c.req.query("state") ?? "") };
  const mergeTargets = await familyPhonesForMerge(client, family.id).catch(() => []);

  const [breakglass, revision, capture, installedApps] = await Promise.all([
    breakglassStatus(client, device.id).catch(() => null),
    latestRevision(client, device.id),
    capturePolicy(client, device.id),
    deviceApps(client, device.id),
  ]);

  const renderedCapture = captureFromSignedRevision(revision, capture);
  const reconcile = captureReconciliation(c.req.query());

  return html(
    c,
    familyLayout(c, {
      title: `Device & Danger Zone · ${device.nickname}`,
      email: session.email,
      familyId: family.id,
      current: "overview",
      scripts: countdownScript(recoveryCode) + dangerConfirmationScript(),
      body: deviceSettingsPage({
        device,
        family,
        csrf,
        restoreCode,
        recoveryCode,
        recoveryState,
        familyDevices: mergeTargets,
        capture: renderedCapture,
        reconcile,
        installedApps,
        breakglass,
        breakglassError: String(c.req.query("error") ?? "").startsWith("breakglass-")
          ? formErrorSentence(c.req.query("error"))
          : "",
        error: String(c.req.query("error") ?? "").startsWith("breakglass-")
          ? ""
          : formErrorSentence(c.req.query("error")),
        notice: c.req.query("notice") || (c.req.query("ok") === "command" ? FLASH_KEYS.commandSent : ""),
      }),
    }),
  );
}

// ---------------------------------------------------------------------------
// Diary: what was recorded
// ---------------------------------------------------------------------------
// The one operation that makes "time limits" more than a suggestion, and the place a parent
// finds out what it costs before doing it.
export async function getDeviceOwner(c) {
  const client = c.get("client");
  const session = c.get("session");
  const family = c.get("family");
  // Same rule as every other device route: the phone has to belong to the family in the
  // path, or this asks a parent to factory-reset a phone that is not hers to manage.
  const device = await deviceInFamily(client, family, c.req.param("deviceId"));
  if (!device) return c.notFound();

  return html(
    c,
    familyLayout(c, {
      title: `Managed phone · ${device.nickname}`,
      email: session.email,
      familyId: family.id,
      current: "overview",
      body: deviceOwnerPage({
        device,
        family,
        email: session.email,
        isOwner: String(device.info?.device_owner ?? "") === "true",
      }),
    }),
  );
}

// ---------------------------------------------------------------------------
// The offline parent code: derived here, spoken to the phone, checked there
// ---------------------------------------------------------------------------
// A parent asks for a code for one action; the server derives it from the sealed seed and
// appends the request to the audit chain; the phone verifies the digits with no network.
// Nothing on this path touches the phone directly, which is the point: the phone may be in
// aeroplane mode, and the code would still work.
//
// The result is rendered rather than redirected. A code in a query string is written to
// history, to logs, and to whatever the browser syncs, and it is a one-use credential for
// the length of its window.
export async function postDeviceBreakglass(c) {
  const client = c.get("client");
  const session = c.get("session");
  /** @type {any} */
  const family = c.get("family");
  const path = `/f/${family.id}/devices/${c.req.param("deviceId")}/settings`;

  const device = await deviceInFamily(client, family, c.req.param("deviceId"));
  if (!device) return c.notFound();

  const scope = String(formValue(c, "scope") ?? "");
  if (!breakGlassScope(scope)) {
    return c.redirect(formErrorPath(path, "breakglass-failed"), 303);
  }

  let issued;
  try {
    issued = await deriveBreakglassCode(client, device.id, scope);
  } catch (err) {
    return c.redirect(formErrorPath(path, breakGlassErrorKey(err)), 303);
  }

  // A one-use credential must not sit in a cache, a back-forward buffer, or a shared proxy.
  c.header("Cache-Control", "no-store");
  return html(
    c,
    familyLayout(c, {
      title: "Parent code",
      email: session.email,
      familyId: family.id,
      current: "overview",
      body: breakglassPage({
        device,
        family,
        csrf: ensureCsrf(c),
        scope: issued.scope,
        code: issued.code,
        digits: issued.digits,
        expiresAt: issued.expiresAt,
      }),
    }),
  );
}
