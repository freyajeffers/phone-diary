// @ts-check
// Diary, capture, statistics, export and restore: what the phone recorded.

/** The resolved `?type=` filter, as the queries module understands it. */
/** @typedef {import("../lib/queries.js").TypeFilterSpec} TypeFilterSpec */

import { config } from "../env.js";
import { postPolicy } from "./policy.js";
import { embed, toVectorLiteral } from "../lib/embed.js";
import { buildManifest, exportFileName, toCsvFile, toJson } from "../lib/export.js";
import { deviceTimezone, parsePageParam, reportDates } from "../lib/format.js";
import {
  CONTROL_COOKIE_TTL_SECONDS,
  DEVICE_RECOVERY_CODE_COOKIE,
  RESTORE_CODE_COOKIE,
  encodeRecoveryCode,
  encodeRestoreCode,
  restoreCodePath,
} from "../lib/portal-controls.js";
import {
  activityFeed,
  createDeviceRecoveryCode,
  createRestoreCode,
  deviceApps,
  deviceStats,
  latestRevision,
  readDiary,
  readDiaryWindow,
  readExport,
  downloadScreenScreenshot,
  readScreenSnapshot,
  revokeDeviceRecoveryCode,
  searchEvents,
  smsMessages,
  smsThreads,
  usageTotalsByDate,
} from "../lib/queries.js";
import { describeQuery, parseQuery, resolveEventType, zeroResultRecovery } from "../lib/search.js";
import { denialJson, denialKind, denialPage, isForbidden, isNotFound, restoreErrorCode } from "../lib/access.js";
import { FLASH_KEYS, flashPath } from "../lib/ux-helpers.js";
import {
  applyCaptureBlocks,
  reconcileFailureRedirect,
  reconcileSuccessRedirect,
} from "../lib/capture-reconcile.js";
import { screenSnapshotFragment, screenSnapshotPage, snapshotModalScript } from "../lib/diary-view.js";
import { diaryPage, errorPage, statsPage, smsThreadsPage, smsMessagesPage } from "../views.js";
import { t } from "../i18n/index.js";
import { deviceInFamily } from "./device.js";
import { formValue } from "./form-values.js";
import { familyLayout, html } from "./page-frame.js";
import { ensureCsrf } from "./session-cookie.js";
import { setCookie } from "hono/cookie";

/** How many diary entries one page holds. */
export const DIARY_PAGE_SIZE = 25;

/** How many SMS threads one page holds. */
export const SMS_THREAD_PAGE_SIZE = 50;

/** How many SMS messages one page holds. */
export const SMS_PAGE_SIZE = 50;

/**
 * The most rows one diary render asks the digest for.
 *
 * `rpc_notification_digest_v1` takes a row count, not an offset, so page N is
 * "fetch N pages and drop the first N−1". That makes the page number a request
 * size, and a hand-edited `?page=100000` a request for two and a half million
 * rows.
 *
 * The ceiling is the RPC's own: it rejects `p_limit > 500`, so asking for more
 * turns a page into a 500. Five hundred rows is twenty pages of the twenty-five
 * this route renders; past that the page is simply empty and offers the way back.
 */
export const DIARY_PAGE_MAX_ROWS = 500;

/** @param {any} c */
export async function getDeviceScreenSnapshot(c) {
  const client = c.get("client");
  const session = c.get("session");
  const family = c.get("family");
  const familyId = c.req.param("familyId");
  const deviceId = c.req.param("deviceId");
  const eventId = c.req.param("eventId");
  const snapshotPath = `/f/${familyId}/devices/${deviceId}/diary/${eventId}/snapshot`;
  const backHref = `/f/${familyId}/devices/${deviceId}/diary`;

  if (!isUuid(familyId) || !isUuid(deviceId)) return c.json({ error: "INVALID_IDENTIFIER" }, 400);
  // Event links can outlive their retained snapshot. Treat malformed event ids the same
  // as any other stale snapshot link so callers get the ordinary 404 recovery page.
  if (!isUuid(eventId)) return snapshotNotFound(c, family, session, backHref);

  let device;
  try {
    device = await deviceInFamily(client, family, deviceId);
  } catch (error) {
    console.error("portal: screen snapshot device lookup failed:", String(error));
    return c.json({ error: "AUDIT_UNAVAILABLE" }, 503);
  }
  if (!device) return snapshotNotFound(c, family, session, backHref);

  let payload;
  try {
    // Ingest keys snapshots by (device_id, event_id); the RPC derives family and
    // observed_at from that pair, then enforces the parent's family membership.
    // Keep the device path parameter as the lookup key so the route matches the
    // exact target used by the device ingest RPC rather than a display-row field.
    payload = await readScreenSnapshot(client, deviceId, eventId);
  } catch (error) {
    const code = String(error?.code ?? "");
    const message = String(error?.message ?? "");
    if (code === "PT404" || code === "PT410" || message.includes("NOT_FOUND") || message.includes("EXPIRED")) {
      return snapshotNotFound(c, family, session, backHref);
    }
    console.error("portal: screen snapshot read failed:", String(error));
    return c.json({ error: "AUDIT_UNAVAILABLE" }, 503);
  }
  if (!payload) return snapshotNotFound(c, family, session, backHref);

  if (c.req.query("fragment") === "1") {
    // The overlay already owns the open dialog, its close button and its focus handling.
    // It asked for the content, so return the content: a <dialog> here would nest inside
    // the one on screen and the script would replace the shell with itself. The markup is
    // the same preview and the same recorded details as the full page, minus the back
    // link, and it carries no document shell.
    return c.html(screenSnapshotFragment({
      device,
      snapshot: payload,
      snapshotHref: snapshotPath,
      mode: c.req.query("mode"),
    }));
  }

  return html(
    c,
    familyLayout(c, {
      title: `${t("diary.snapshot.title")} · ${device.nickname}`,
      email: session.email,
      familyId: family.id,
      current: "diary",
      body: screenSnapshotPage({
        device,
        snapshot: payload,
        backHref,
        snapshotHref: snapshotPath,
        mode: c.req.query("mode"),
      }),
    }),
  );
}

/**
 * A missing or expired snapshot is an ordinary stale link, not an API error. Keep the
 * response inside the signed-in portal frame so the parent gets a useful way back and
 * the same copy is localized as the page that contained the link.
 *
 * @param {any} c
 * @param {any} family
 * @param {any} session
 * @param {string} backHref
 */
function snapshotNotFound(c, family, session, backHref) {
  return html(
    c,
    familyLayout(c, {
      title: t("diary.snapshot.title"),
      email: session.email,
      familyId: family.id,
      current: "diary",
      body: errorPage({
        heading: t("pageError.notFoundTitle"),
        message: t("diary.snapshot.notFound"),
        actionHref: backHref,
        actionLabel: t("diary.snapshot.back"),
      }),
    }),
    404,
  );
}

/** @param {unknown} value */
/** @param {any} c */
export async function getDeviceScreenSnapshotImage(c) {
  const client = c.get("client");
  const family = c.get("family");
  const familyId = c.req.param("familyId");
  const deviceId = c.req.param("deviceId");
  const eventId = c.req.param("eventId");

  if (!isUuid(familyId) || !isUuid(deviceId) || !isUuid(eventId)) {
    return c.json({ error: "NOT_FOUND" }, 404);
  }
  let device;
  try {
    device = await deviceInFamily(client, family, deviceId);
  } catch (error) {
    console.error("portal: screen screenshot device lookup failed:", String(error));
    return c.json({ error: "AUDIT_UNAVAILABLE" }, 503);
  }
  if (!device) return c.json({ error: "NOT_FOUND" }, 404);

  let payload;
  try {
    payload = await readScreenSnapshot(client, deviceId, eventId);
  } catch (error) {
    const code = String(error?.code ?? "");
    const message = String(error?.message ?? "");
    if (code === "PT404" || code === "PT410" || message.includes("NOT_FOUND") || message.includes("EXPIRED")) {
      return c.json({ error: "NOT_FOUND" }, 404);
    }
    console.error("portal: screen screenshot read failed:", String(error));
    return c.json({ error: "AUDIT_UNAVAILABLE" }, 503);
  }
  const objectPath = typeof payload?.screenshot_path === "string" ? payload.screenshot_path : "";
  const expectedPrefix = `${familyId.toLowerCase()}/${deviceId.toLowerCase()}/`;
  if (!objectPath.toLowerCase().startsWith(expectedPrefix) || !objectPath.endsWith(".webp")) {
    return c.json({ error: "NOT_FOUND" }, 404);
  }

  let asset;
  try {
    asset = await downloadScreenScreenshot(client, objectPath);
  } catch (error) {
    console.error("portal: screen screenshot download failed:", String(error));
    return c.json({ error: "AUDIT_UNAVAILABLE" }, 503);
  }
  if (!asset) return c.json({ error: "NOT_FOUND" }, 404);

  return new Response(asset.bytes, {
    status: 200,
    headers: {
      "Content-Type": asset.contentType,
      "Cache-Control": "private, no-store",
      "X-Content-Type-Options": "nosniff",
    },
  });
}

function isUuid(value) {
  return /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(String(value ?? ""));
}
/**
 * Compute UTC ISO [from, to) bounds for a `YYYY-MM-DD` calendar day in `timeZone`.
 * Returns `null` when `day` is empty or invalid.
 * @param {string} day
 * @param {string} timeZone
 */
function localMidnightUtcMs(year, month, day, timeZone) {
  const fmt = new Intl.DateTimeFormat("en-CA", {
    timeZone,
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit",
    hour12: false,
  });
  const targetUtc = Date.UTC(year, month - 1, day, 0, 0, 0);
  let guess = targetUtc;
  for (let i = 0; i < 3; i += 1) {
    const parts = fmt.formatToParts(new Date(guess));
    const map = Object.fromEntries(parts.map((part) => [part.type, part.value]));
    const observedAsUtc = Date.UTC(
      Number(map.year),
      Number(map.month) - 1,
      Number(map.day),
      Number(map.hour) % 24,
      Number(map.minute),
      Number(map.second),
    );
    const diff = observedAsUtc - targetUtc;
    if (diff === 0) break;
    guess -= diff;
  }
  return guess;
}

function localDayBounds(dayKey, timeZone) {
  const [y, m, d] = dayKey.split("-").map(Number);
  const zone = String(timeZone || "UTC").trim() || "UTC";
  try {
    const startMs = localMidnightUtcMs(y, m, d, zone);
    const endMs = localMidnightUtcMs(y, m, d + 1, zone);
    return { from: new Date(startMs).toISOString(), to: new Date(endMs).toISOString() };
  } catch {
    return {
      from: new Date(Date.UTC(y, m - 1, d, 0, 0, 0)).toISOString(),
      to: new Date(Date.UTC(y, m - 1, d + 1, 0, 0, 0)).toISOString(),
    };
  }
}

export async function getDeviceDiary(c) {
  const client = c.get("client");
  const session = c.get("session");
  const family = c.get("family");
  const csrf = ensureCsrf(c);

  const device = await deviceInFamily(client, family, c.req.param("deviceId"));
  if (!device) {
    return html(
      c,
      familyLayout(c, { title: "Not found", email: session.email, body: errorPage({ message: "That device is not part of this family." }) }),
      404,
    );
  }

  // The query is parsed here, not in SQL: "in:signal" needs the app list to become
  // a package name, and "yesterday" needs the device's timezone.
  const rawQuery = String(c.req.query("q") ?? "").trim();
  const page = parsePageParam(c.req.query("page"));
  const searching = rawQuery.length > 0;

  // `?type=` narrows everything the page reads. The word is resolved through the same
  // alias map the search box's `type:` clause uses, so "calls" means CALL_LOG in both
  // places. An absent, empty or unknown token resolves to null and the page is exactly
  // the unfiltered diary — an unknown word is the parent's spelling to fix, not a reason
  // to refuse the page.
  const typeFilter = resolveEventType(c.req.query("type"));

  // One list, one page number. While a search is running the page number belongs to
  // the results, because those are what the parent is reading; the entries below are
  // then the first window and grow no pager of their own, rather than answering a
  // page number nobody aimed at them.
  const entriesPage = searching ? 1 : page;
  const rawDay = String(c.req.query("day") ?? "").trim();
  const validDay = /^\d{4}-\d{2}-\d{2}$/.test(rawDay) ? rawDay : "";
  const dayBounds = validDay ? localDayBounds(validDay, deviceTimezone(device)) : null;
  const diaryOffset = (entriesPage - 1) * DIARY_PAGE_SIZE;
  const digestLimit = Math.min(DIARY_PAGE_SIZE + 1, DIARY_PAGE_MAX_ROWS);
  const windowOpts = {
    ...(dayBounds ?? {}),
    ...(diaryOffset > 0 ? { offset: diaryOffset } : {}),
  };

  // The diary first, and on its own. It is the Class D read and it records itself inside
  // `rpc_read_diary_v1` (KB-S0-1A3), so a page whose content could not be recorded must not
  // be composed at all — not even the strip above it, which would look like a diary that has
  // nothing in it. Everything below is ordinary household data and is read afterwards.
  let digest;
  try {
    digest = windowOpts.from || windowOpts.to || windowOpts.offset
      ? await readDiaryWindow(client, device.id, digestLimit, typeFilter, windowOpts)
      : await readDiary(client, device.id, digestLimit, typeFilter);
  } catch (error) {
    return diaryFailure(c, family, device, error, session);
  }

  // The seven-day shape above the list. It is a separate read because the activity feed is
  // paginated across live + archived records. A failing stats RPC costs the strip and not
  // the diary, which is the record — so the page still renders.
  const activityOffset = (entriesPage - 1) * 100;
  const activityOpts = {
    ...(dayBounds ?? {}),
    ...(activityOffset > 0 ? { offset: activityOffset } : {}),
  };
  const [activity, installed, weekStats] = await Promise.all([
    activityFeed(client, device.id, 100, typeFilter, activityOpts),
    deviceApps(client, device.id),
    deviceStats(client, device.id, 7).catch(() => null),
  ]);
  // reportDates() walks back from today, and a chart is read left to right: the oldest day
  // is the leftmost bar, exactly as the screen-time chart reverses its own list.
  const dailyByDate = new Map(
    (weekStats?.daily ?? []).map((day) => [String(day.local_date), Number(day?.events ?? 0)]),
  );
  const week = weekStats
    ? [...reportDates(7, deviceTimezone(device))].reverse().map((date) => ({
        date,
        events: dailyByDate.get(date) ?? 0,
      }))
    : [];
  const entries = digest.slice(0, DIARY_PAGE_SIZE);

  const parsed = parseQuery(rawQuery, installed.filter((a) => !a.removed), deviceTimezone(device));

  // A search reads the diary too, and its read is recorded inside the RPC as well. A
  // failure here is the same refusal as above: the results are not served unrecorded.
  let search = null;
  if (searching) {
    try {
      search = await searchDiary(client, device, { parsed, rawQuery, page, typeFilter, dayBounds });
    } catch (error) {
      return diaryFailure(c, family, device, error, session);
    }
  }

  return html(
    c,
    familyLayout(c, {
      title: `Diary · ${device.nickname}`,
      email: session.email,
      familyId: family.id,
      scripts: snapshotModalScript(),
      body: diaryPage({
        device,
        entries,
        activity,
        week,
        search,
        page,
        // The same zone the query was parsed in, so the badge cannot claim a different
        // clock from the one "yesterday" was measured against.
        timeZone: deviceTimezone(device),
        entriesHasNext: !searching && (digest.length > DIARY_PAGE_SIZE || activity.length >= 100),
        family,
        email: session.email,
        csrf,
        // The raw `?type=` value, spelled the way the parent spelled it: the view
        // resolves the word itself (through the same alias map) to mark the active
        // chip and draw the Clear-filter link, and an unknown word simply marks
        // nothing. The resolved filter above is for the database; this is for the
        // page's own links, and passing the resolved spec instead would lose the
        // spelling the chips need to agree with the URL.
        type: String(c.req.query("type") ?? ""),
        day: validDay,
      }),
    }),
  );
}

/**
 * The diary could not be read as a *recorded* read, so it is not served at all.
 *
 * Since KB-S0-1A3 the Class D RPCs write the READ_SENSITIVE_DATA entry and return the rows
 * in one transaction. A read that cannot be entered into the family's chain is exactly the
 * read that must not happen quietly, so the answer is a 503 with a sentence — never a diary,
 * and never an empty one that would read as "nothing was recorded".
 */
function diaryUnavailable(c, family, device, session) {
  return html(
    c,
    familyLayout(c, {
      title: "Diary unavailable",
      email: session.email,
      familyId: family.id,
      body: errorPage({
        heading: "This page cannot be shown right now",
        message:
          "The diary could not be written into the family's audit log, and the portal will not show it unrecorded. Try again in a moment.",
        actionHref: `/f/${family.id}/devices/${device.id}`,
        actionLabel: "Back to this phone",
      }),
    }),
    503,
  );
}

/**
 * The answer when a diary read fails: a refusal is a 403 with a plain sentence, a device
 * that is not in this family is a 404, and anything else is the 503 that says the page
 * could not be recorded. A viewer must not get a 503 that looks like an outage, and the
 * database's FORBIDDEN must not reach her as a body.
 *
 * @param {any} c
 * @param {any} family
 * @param {any} device
 * @param {any} error
 * @param {any} session
 */
function diaryFailure(c, family, device, error, session) {
  if (isForbidden(error)) return denialPage(c, { reason: "diary", family, device });
  if (isNotFound(error)) {
    return html(
      c,
      familyLayout(c, {
        title: "Not found",
        email: session.email,
        familyId: family.id,
        current: "diary",
        body: errorPage({ message: "That device is not part of this family." }),
      }),
      404,
    );
  }
  return diaryUnavailable(c, family, device, session);
}

/**
 * One page of search results, assembled the way the view wants them.
 *
 * Kept out of the handler so the handler reads as an order of reads rather than a screenful
 * of parsing: it throws on a failed (or unrecorded) search and the caller decides what that
 * means for the page.
 *
 * @param {any} client
 * @param {any} device
 * @param {{parsed: any, rawQuery: string, page: number, typeFilter?: TypeFilterSpec|null}} opts
 */
async function searchDiary(client, device, { parsed, rawQuery, page, typeFilter = null, dayBounds = null }) {
  // R7-05: search runs lexical and semantic together rather than asking the parent to pick
  // one. Semantic needs the query embedded locally; if the model is not answering, fall
  // back to keywords and say so — a dead embedder must not look like "nothing matched",
  // and a tampered vector table must never hide a row the lexical index still matches.
  const explicitMode = parsed.mode;
  const wantsSemantic =
    explicitMode === "all" || explicitMode === "semantic" || explicitMode === "hybrid";
  let embedding = null;
  let degraded = false;

  if (wantsSemantic) {
    const vector = await embed(parsed.terms.join(" ") || rawQuery);
    if (vector) embedding = toVectorLiteral(vector);
    else degraded = explicitMode === "semantic" || explicitMode === "hybrid";
  }

  // A default or semantic query becomes true hybrid; lexical-only modes (any, fuzzy) stay
  // lexical, and a missing embedder falls back to the words without failing the page.
  let mode = explicitMode;
  if (wantsSemantic) mode = embedding ? "hybrid" : "all";

  const found = await searchEvents(client, device.id, {
    query: parsed.terms.join(" ").trim() || null,
    package: parsed.package,
    type: parsed.type,
    types: parsed.types,
    hasSnapshot: parsed.hasSnapshot,
    channel: parsed.channel,
    hasText: parsed.hasText,
    negate: parsed.negate,
    mode,
    embedding,
    from: (() => {
      const a = parsed.from;
      const b = dayBounds?.from ? new Date(dayBounds.from) : null;
      if (a && b) return a.getTime() >= b.getTime() ? a : b;
      return a ?? b;
    })(),
    to: (() => {
      const a = parsed.to;
      const b = dayBounds?.to ? new Date(dayBounds.to) : null;
      if (a && b) return a.getTime() <= b.getTime() ? a : b;
      return a ?? b;
    })(),
    // The `?type=` parameter narrows the search the same way it narrows the lists
    // around it, so a filtered page never widens its own results.
    typeFilter,
    limit: DIARY_PAGE_SIZE,
    offset: (page - 1) * DIARY_PAGE_SIZE,
  });

  return {
    q: rawQuery,
    results: found.results,
    total: found.total,
    described: describeQuery(parsed),
    unknown: parsed.unknown,
    mode: found.mode,
    degraded,
    page,
    pageSize: DIARY_PAGE_SIZE,
    // The filters the query is narrowed by, each with the tokens it was spelled with, so the
    // page can offer a chip that removes exactly one of them.
    filters: parsed.filters,
    // Offered only when nothing matched, and only by the view that knows where the diary
    // lives. A degraded semantic search already ran as words, so it is not offered "search
    // by words" as though that were a different answer.
    recovery: zeroResultRecovery(rawQuery, parsed, { degraded }),
  };
}

// ---------------------------------------------------------------------------
// Retention and capture blocks
// ---------------------------------------------------------------------------
export async function postDeviceCapture(c) {
  const client = c.get("client");
  const family = c.get("family");
  const deviceId = c.req.param("deviceId");
  const back = `/f/${family.id}/devices/${deviceId}`;

  if (!(await deviceInFamily(client, family, deviceId))) {
    return c.redirect(back, 303);
  }

  const action = String(formValue(c, "action") ?? "");
  let result;

  // KB-S0-1A2 — supabase/migrations/20261209200000_s0_1a2_state_machines.sql — makes
  // rules.capture.blocked_apps of the newest signed revision authoritative and turns
  // app_capture_blocks into a projection: rpc_block_app_v1 / rpc_unblock_app_v1 refuse
  // once a signed policy disagrees, and rpc_apply_capture_blocks_v1 (re-defined with row
  // signatures in 20261221010000_signed_inventory_proof_binding.sql) is the only writer.
  // So a block or unblock here is a policy edit (postPolicy republishes the revision), not
  // a row write. A device with no signed policy yet keeps the legacy direct-write path.
  //
  // Once a signed revision exists, capture blocks are policy state. Reuse the policy
  // publisher so the signed body and its projection cannot drift; an unenrolled device
  // with no signed policy yet keeps the legacy direct-write path below.
  if ((action === "block" || action === "unblock") && await latestRevision(client, deviceId)) {
    return postPolicy(c);
  }

  if (action === "retention") {
    const rawSnapshotTtl = formValue(c, "snapshot_ttl_hours");
    const rawScreenshotTtl = formValue(c, "screenshot_ttl_hours");
    const rpcArgs = {
      p_device: deviceId,
      p_days: Number(formValue(c, "days")),
    };
    if (rawSnapshotTtl !== undefined && rawSnapshotTtl !== "") {
      rpcArgs.p_snapshot_ttl_hours = Number(rawSnapshotTtl);
    }
    if (rawScreenshotTtl !== undefined && rawScreenshotTtl !== "") {
      rpcArgs.p_screenshot_ttl_hours = Math.min(72, Math.max(1, Number(rawScreenshotTtl)));
    }
    result = await client.rpc("rpc_set_retention_v1", rpcArgs);
  } else if (action === "block") {
    result = await client.rpc("rpc_block_app_v1", {
      p_device: deviceId,
      p_package: String(formValue(c, "package") ?? ""),
    });
  } else if (action === "unblock") {
    result = await client.rpc("rpc_unblock_app_v1", {
      p_device: deviceId,
      p_package: String(formValue(c, "package") ?? ""),
    });
  } else {
    return c.redirect(back, 303);
  }

  if (result?.error) {
    // Back to the phone's page with its own sentence. A capture toggle used to answer a
    // refused RPC with a 400 page: the parent lost the page, the controls, and any way
    // to tell which of the three toggles had failed.
    console.error("portal: capture settings RPC failed:", result.error.message);
    return c.redirect(flashPath(back, { error: FLASH_KEYS.captureFailed }), 303);
  }

  return c.redirect(flashPath(back, { notice: FLASH_KEYS.captureSaved }), 303);
}

// ---------------------------------------------------------------------------
// Statistics and export
// ---------------------------------------------------------------------------

/**
 * Re-run the projection reconcile without republishing.
 *
 * The retry a failed reconcile offers. The signed policy is already live; this only
 * pushes it into `app_capture_blocks`, so a failure here cannot undo a block the phone
 * is already obeying, and a success cannot change what the phone may record.
 *
 * @param {any} c
 */
export async function postCaptureReconcile(c) {
  const client = c.get("client");
  const family = c.get("family");
  const deviceId = c.req.param("deviceId");
  const back = `/f/${family.id}/devices/${deviceId}`;

  if (!(await deviceInFamily(client, family, deviceId))) return c.redirect(back, 303);

  const applied = await applyCaptureBlocks(client, deviceId);
  return c.redirect(
    applied.ok ? reconcileSuccessRedirect(back, applied.data) : reconcileFailureRedirect(back),
    303,
  );
}

export async function getDeviceStats(c) {
  const client = c.get("client");
  const session = c.get("session");
  const family = c.get("family");

  const device = await deviceInFamily(client, family, c.req.param("deviceId"));
  if (!device) {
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

  const days = Math.min(Math.max(Number(c.req.query("days") ?? 7) || 7, 1), 90);
  // The charts compare against what the parent allowed, so the page reads the policy it
  // published: the revision, not the acknowledgement — a phone that has not picked the
  // policy up yet is still held to the limits the parent set, and the page says so on the
  // device's own page.
  let stats;
  let revision;
  try {
    [stats, revision] = await Promise.all([
      deviceStats(client, device.id, days),
      latestRevision(client, device.id),
    ]);
  } catch (error) {
    // The stats RPC is owner/parent-only, so a viewer gets the same plain 403 as the diary
    // rather than a 500 whose body is FORBIDDEN. A real failure stays a 503 page.
    if (isForbidden(error)) return denialPage(c, { reason: "stats", family, device, current: "stats" });
    if (isNotFound(error)) {
      return html(
        c,
        familyLayout(c, { title: "Not found", email: session.email, body: errorPage({ message: "That device is not part of this family." }) }),
        404,
      );
    }
    console.error("portal: device stats unavailable:", String(error));
    return html(
      c,
      familyLayout(c, {
        title: "Stats unavailable",
        email: session.email,
        familyId: family.id,
        current: "stats",
        body: errorPage({
          heading: "This page cannot be shown right now",
          message: "The phone's usage statistics could not be read. Try again in a moment.",
          actionHref: `/f/${family.id}/devices/${device.id}`,
          actionLabel: "Back to this phone",
        }),
      }),
      503,
    );
  }

  // The screen-time chart's series. `rpc_device_stats_v1` counts events; a day's foreground
  // minutes live in `usage_buckets`, one row per app, on the phone's own calendar day. The
  // dates come from reportDates() in the phone's zone for the same reason the reports page
  // uses them: `toISOString().slice(0, 10)` is the UTC date, and at 16:02 Pacific "today"
  // is already tomorrow. A date the phone never reported has no key here, which is how the
  // chart tells "no report" from "zero minutes" instead of drawing both as an empty day.
  const dates = reportDates(days, deviceTimezone(device));
  let totals;
  try {
    totals = await usageTotalsByDate(client, device.id, dates);
  } catch (error) {
    // A usage read is a household read, not a Class D one, but a failure must not surface
    // as a bare 500: the page is a set of charts and one missing column is still a page.
    console.error("portal: usage totals unavailable:", String(error));
    totals = {};
  }
  const screenTime = [...dates].reverse().map((date) => ({
    date,
    seconds: Object.hasOwn(totals, date) ? totals[date] : null,
    reported: Object.hasOwn(totals, date),
  }));

  return html(
    c,
    familyLayout(c, {
      title: `Stats · ${device.nickname}`,
      email: session.email,
      familyId: family.id,
      current: "stats",
      body: statsPage({ device, stats, family, email: session.email, days, screenTime, revision }),
    }),
  );
}

/**
 * The whole diary as a file, with a manifest.
 *
 * Authorisation is the family check, which is the same rule the diary page uses:
 * whoever may read the diary on screen may take a copy of it. The child's own copy
 * comes from the device (it holds its own session); this route is the parent's.
 */
export async function getDeviceExport(c) {
  const client = c.get("client");
  const family = c.get("family");

  const device = await deviceInFamily(client, family, c.req.param("deviceId"));
  if (!device) {
    return c.json({ error: "NOT_FOUND" }, 404);
  }

  const format = c.req.query("format") === "csv" ? "csv" : "json";

  // One call that records the read and returns every row in the same transaction. The entry
  // is therefore written before a byte leaves — a manifest request included, because the
  // manifest describes the file — and there is no page loop that could fail after the first
  // page and leave the export taken but unrecorded.
  let rows;
  try {
    rows = await readExport(client, device.id);
  } catch (error) {
    // The export is Class D and owner/parent-only: a viewer gets a 403 with the reason in
    // the body, not a 503 that looks like a broken export. A missing device is a 404; any
    // other failure is the audit-unavailable answer, which is true — the read was not served.
    if (isForbidden(error)) return denialJson(c, "export");
    if (isNotFound(error)) return c.json({ error: "NOT_FOUND" }, 404);
    return c.json(
      {
        error: "AUDIT_UNAVAILABLE",
        message: "This export was not served because it could not be recorded in the audit log.",
      },
      503,
    );
  }

  // toCsvFile carries the UTF-8 byte-order mark: the mark is part of the file, so it is
  // part of the hash the manifest publishes.
  const body = format === "csv" ? toCsvFile(rows) : toJson(rows);
  const manifest = buildManifest({ device, rows, format, body });

  // A manifest-only request is how a parent checks a file they already have.
  if (c.req.query("manifest") === "1") {
    return c.json(manifest);
  }

  // The body is served byte-for-byte as hashed: no envelope, no comment header.
  // A manifest that does not describe the file a parent actually holds is a
  // decoration, and `sha256sum` would disagree with the header.
  const payload = body;

  c.header("content-type", format === "csv" ? "text/csv; charset=utf-8" : "application/json; charset=utf-8");
  c.header("content-disposition", `attachment; filename="${exportFileName(device, format)}"`);
  c.header("x-manifest-rows", String(manifest.rows));
  c.header("x-manifest-sha256", manifest.sha256);
  c.header("cache-control", "no-store");

  return c.body(payload);
}

// ---------------------------------------------------------------------------
// Commands
// ---------------------------------------------------------------------------
/**
 * A restore code is short-lived and shown once. It used to be returned in the redirect
 * (`?code=<value>`), which put a live credential in the Location header, in the
 * browser's address bar, and in the history of whatever device the parent used — and a
 * restore code is enough to take a phone's diary back. It now travels in a two-minute
 * `HttpOnly` cookie scoped to this one device's page, which expires it as it reads it:
 * a page reload shows nothing, and nothing is left in the database for later.
 */
export async function postDeviceRestoreCode(c) {
  const client = c.get("client");
  /** @type {any} */
  const family = c.get("family");

  const device = await deviceInFamily(client, family, c.req.param("deviceId"));
  if (!device) return c.notFound();

  const path = restoreCodePath(family.id, device.id);
  if (!path) return c.notFound();

  try {
    const issued = await createRestoreCode(client, family.id, device.id);
    setCookie(c, RESTORE_CODE_COOKIE, encodeRestoreCode(issued), {
      httpOnly: true,
      sameSite: "Lax",
      path,
      secure: config.secureCookies,
      maxAge: CONTROL_COOKIE_TTL_SECONDS,
    });
    return c.redirect(`/f/${family.id}/devices/${device.id}#device-restore-code`, 303);
  } catch (err) {
    // A viewer's refusal must not leave the database's word in the redirect: the parent
    // comes back to the phone's page with a sentence that says what happened and that
    // nothing was issued. The code, not the error text, is the only part of the failure
    // that travels — an error message is not a contract and may hold a value.
    return c.redirect(`/f/${family.id}/devices/${device.id}?error=${restoreErrorCode(err)}`, 303);
  }
}

/**
 * The stable `?state=` key for a refused issuance, from the RPC's own error.
 *
 * The database's message never travels: a redirect is kept in history and in any
 * Referer, and a refusal is not a sentence. The SQLSTATE is what decides which of the
 * documented states this was.
 *
 * @param {any} error
 * @returns {string}
 */
export function recoveryErrorState(error) {
  const code = String(error?.code ?? "");
  const message = String(error?.message ?? "");
  if (code === "PT403" || message.includes("FORBIDDEN")) return "refused";
  if (code === "PT404" || message.includes("NOT_FOUND")) return "refused";
  if (code === "PT409" || message.includes("CONFLICT_STATE")) return "refused";
  if (code === "PT401" || message.includes("UNAUTHENTICATED")) return "session";
  return "failed";
}

/**
 * Issue, reuse or supersede the one live recovery code for one existing device.
 *
 * The target is posted as a device id chosen from the list the page drew, and it is
 * looked up in this family before the RPC sees it: a posted id that is not a phone of
 * this household is a 404, not a request the database has to refuse. Nothing here
 * writes, deletes or replaces a device row, a policy or an acknowledgement.
 *
 * @param {any} c
 */
export async function postDeviceRecoveryCode(c) {
  const client = c.get("client");
  /** @type {any} */
  const family = c.get("family");
  const device = await deviceInFamily(client, family, c.req.param("deviceId"));
  if (!device) return c.notFound();

  // The selection is the target. No target field means the older single-device form was
  // posted, which is this page's own device; a target naming another phone is accepted
  // only if it is this family's, because the chooser is drawn from this family's list.
  const targetId = String(formValue(c, "target") ?? "").trim();
  const target = targetId
    ? targetId === device.id
      ? device
      : await deviceInFamily(client, family, targetId)
    : device;
  if (!target) {
    return c.redirect(`/f/${family.id}/devices/${device.id}?state=refused#device-recovery-code`, 303);
  }

  const replace = String(formValue(c, "replace") ?? "") === "1";
  try {
    const issued = await createDeviceRecoveryCode(client, family.id, target.id, replace);
    setCookie(c, DEVICE_RECOVERY_CODE_COOKIE, encodeRecoveryCode(issued), {
      httpOnly: true,
      sameSite: "Lax",
      path: `/f/${family.id}/devices/${device.id}`,
      secure: config.secureCookies,
      maxAge: CONTROL_COOKIE_TTL_SECONDS,
    });
    return c.redirect(
      `/f/${family.id}/devices/${device.id}${replace ? "?notice=recovery-superseded" : ""}#device-recovery-code`,
      303,
    );
  } catch (error) {
    return c.redirect(
      `/f/${family.id}/devices/${device.id}?state=${recoveryErrorState(error)}#device-recovery-code`,
      303,
    );
  }
}

/**
 * Retire every live recovery code for one device, without minting a replacement.
 *
 * The confirmation is a posted field, not a browser dialog the server cannot see: the
 * form that reaches here is the one drawn behind "Revoke this code", and a POST without
 * it is refused the same way an expired CSRF token is.
 *
 * @param {any} c
 */
export async function postDeviceRecoveryRevoke(c) {
  const client = c.get("client");
  /** @type {any} */
  const family = c.get("family");
  const device = await deviceInFamily(client, family, c.req.param("deviceId"));
  if (!device) return c.notFound();
  if (String(formValue(c, "confirm") ?? "") !== "revoke") {
    return c.redirect(`/f/${family.id}/devices/${device.id}?error=session#device-recovery-code`, 303);
  }
  try {
    await revokeDeviceRecoveryCode(client, family.id, device.id, "parent-revoked");
    return c.redirect(`/f/${family.id}/devices/${device.id}?notice=recovery-revoked#device-recovery-code`, 303);
  } catch (error) {
    return c.redirect(
      `/f/${family.id}/devices/${device.id}?state=${recoveryErrorState(error)}#device-recovery-code`,
      303,
    );
  }
}

/**
 * SMS conversations, and one conversation's messages.
 *
 * The diary feed only groups notifications, so a phone that collected texts had them and
 * nowhere to show them. This is the surface: a list of threads, each opening the messages
 * behind it, both read through the audited owner/parent RPCs. A viewer gets the same 403
 * as the diary rather than an empty thread list, because an empty list would read as
 * "no one ever texted her".
 *
 * @param {any} c
 */
export async function getDeviceSms(c) {
  const client = c.get("client");
  const session = c.get("session");
  const family = c.get("family");
  const deviceId = c.req.param("deviceId");
  const device = await deviceInFamily(client, family, deviceId);
  if (!device) {
    return html(
      c,
      familyLayout(c, { title: "Not found", email: session.email, body: errorPage({ message: "That device is not part of this family." }) }),
      404,
    );
  }

  const smsPath = `/f/${family.id}/devices/${device.id}/sms`;
  const peer = String(c.req.query("peer") ?? "").trim();
  const page = Math.max(1, Number(c.req.query("page") ?? 1) || 1);
  const offset = (page - 1) * SMS_PAGE_SIZE;

  try {
    if (peer) {
      // One row more than the page shows decides whether a newer page exists; the reader
      // has no total, so this is the only honest way to know.
      const rows = await smsMessages(client, device.id, peer, SMS_PAGE_SIZE + 1, offset);
      const hasNext = rows.length > SMS_PAGE_SIZE;
      return html(
        c,
        familyLayout(c, {
          title: `SMS · ${device.nickname}`,
          email: session.email,
          familyId: family.id,
          current: "sms",
          body: smsMessagesPage({
            device,
            family,
            peer,
            rows: rows.slice(0, SMS_PAGE_SIZE),
            page,
            hasNext,
            nextHref: `${smsPath}?peer=${encodeURIComponent(peer)}&page=${page + 1}`,
            backHref: smsPath,
          }),
        }),
      );
    }

    const threads = await smsThreads(client, device.id, SMS_THREAD_PAGE_SIZE + 1, offset);
    const hasNext = threads.length > SMS_THREAD_PAGE_SIZE;
    return html(
      c,
      familyLayout(c, {
        title: `SMS · ${device.nickname}`,
        email: session.email,
        familyId: family.id,
        current: "sms",
        body: smsThreadsPage({
          device,
          family,
          rows: threads.slice(0, SMS_THREAD_PAGE_SIZE),
          page,
          hasNext,
          nextHref: `${smsPath}?page=${page + 1}`,
        }),
      }),
    );
  } catch (error) {
    if (isForbidden(error)) return denialPage(c, { reason: "sms", family, device, current: "sms" });
    if (isNotFound(error)) {
      return html(
        c,
        familyLayout(c, { title: "Not found", email: session.email, body: errorPage({ message: "That device is not part of this family." }) }),
        404,
      );
    }
    console.error("portal: SMS read failed:", String(error));
    return html(
      c,
      familyLayout(c, {
        title: "SMS unavailable",
        email: session.email,
        familyId: family.id,
        current: "sms",
        body: errorPage({
          heading: "This page cannot be shown right now",
          message: "The SMS records could not be read. Try again in a moment.",
          actionHref: `/f/${family.id}/devices/${device.id}`,
          actionLabel: "Back to this phone",
        }),
      }),
      503,
    );
  }
}
