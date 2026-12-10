// @ts-check
// Diary, capture, statistics, export and restore: what the phone recorded.

import { config } from "../env.js";
import { postPolicy } from "./policy.js";
import { embed, toVectorLiteral } from "../lib/embed.js";
import { buildManifest, exportFileName, toCsvFile, toJson } from "../lib/export.js";
import { deviceTimezone, parsePageParam, reportDates } from "../lib/format.js";
import {
  CONTROL_COOKIE_TTL_SECONDS,
  RESTORE_CODE_COOKIE,
  encodeRestoreCode,
  formErrorPath,
  restoreCodePath,
} from "../lib/portal-controls.js";
import {
  activityFeed,
  allEvents,
  createRestoreCode,
  deviceApps,
  deviceStats,
  latestRevision,
  logSensitiveRead,
  notificationDigest,
  searchEvents,
  usageTotalsByDate,
} from "../lib/queries.js";
import { describeQuery, parseQuery, zeroResultRecovery } from "../lib/search.js";
import { FLASH_KEYS, flashPath } from "../lib/ux-helpers.js";
import { diaryPage, errorPage, statsPage } from "../views.js";
import { deviceInFamily } from "./device.js";
import { formValue } from "./form-values.js";
import { familyLayout, html } from "./page-frame.js";
import { ensureCsrf } from "./session-cookie.js";
import { getCookie, setCookie } from "hono/cookie";

/** How many diary entries one page holds. */
export const DIARY_PAGE_SIZE = 25;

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

  // One list, one page number. While a search is running the page number belongs to
  // the results, because those are what the parent is reading; the entries below are
  // then the first window and grow no pager of their own, rather than answering a
  // page number nobody aimed at them.
  const entriesPage = searching ? 1 : page;
  const digestLimit = Math.min(entriesPage * DIARY_PAGE_SIZE + 1, DIARY_PAGE_MAX_ROWS);

  // The seven-day shape above the list. It is a separate read because the activity feed is
  // the last hundred events, not a week: grouping those by day would show a quiet Tuesday
  // whenever Monday was busy enough to fill the window. A failing stats RPC costs the strip
  // and not the diary, which is the record — so the page still renders.
  const [digest, activity, installed, weekStats] = await Promise.all([
    notificationDigest(client, device.id, digestLimit),
    activityFeed(client, device.id, 100),
    deviceApps(client, device.id),
    deviceStats(client, device.id, 7).catch(() => null),
  ]);
  // reportDates() walks back from today, and a chart is read left to right: the oldest day
  // is the leftmost bar, exactly as the screen-time chart reverses its own list.
  const week = weekStats
    ? [...reportDates(7, deviceTimezone(device))].reverse().map((date) => {
        const row = (weekStats.daily ?? []).find((day) => String(day.local_date) === date);
        return { date, events: Number(row?.events ?? 0) };
      })
    : [];
  const entries = digest.slice((entriesPage - 1) * DIARY_PAGE_SIZE, entriesPage * DIARY_PAGE_SIZE);

  const parsed = parseQuery(rawQuery, installed.filter((a) => !a.removed), deviceTimezone(device));

  /** @type {null | {q: string, results: any[], total: number, described: string, unknown: string[], mode: string, degraded: boolean, page: number, pageSize: number, filters: {token: string, label: string, q: string}[], recovery: {label: string, q: string}[]}} */
  let search = null;
  if (searching) {
    // Semantic search needs the query embedded, locally. If the model is not
    // answering, fall back to keywords and say so — a dead embedder must not look
    // like "nothing matched".
    const wantsSemantic = parsed.mode === "semantic" || parsed.mode === "hybrid";
    let embedding = null;
    let degraded = false;

    if (wantsSemantic) {
      const vector = await embed(parsed.terms.join(" ") || rawQuery);
      if (vector) embedding = toVectorLiteral(vector);
      else degraded = true;
    }

    const mode = wantsSemantic && embedding ? parsed.mode : parsed.mode === "semantic" ? "all" : parsed.mode;

    const found = await searchEvents(client, device.id, {
      query: parsed.terms.join(" ").trim() || null,
      package: parsed.package,
      type: parsed.type,
      channel: parsed.channel,
      hasText: parsed.hasText,
      negate: parsed.negate,
      mode,
      embedding,
      from: parsed.from,
      to: parsed.to,
      limit: DIARY_PAGE_SIZE,
      offset: (page - 1) * DIARY_PAGE_SIZE,
    });
    search = {
      q: rawQuery,
      results: found.results,
      total: found.total,
      described: describeQuery(parsed),
      unknown: parsed.unknown,
      mode: found.mode,
      degraded,
      page,
      pageSize: DIARY_PAGE_SIZE,
      // The filters the query is narrowed by, each with the tokens it was spelled with,
      // so the page can offer a chip that removes exactly one of them.
      filters: parsed.filters,
      // Offered only when nothing matched, and only by the view that knows where the
      // diary lives. A degraded semantic search already ran as words, so it is not
      // offered "search by words" as though that were a different answer.
      recovery: zeroResultRecovery(rawQuery, parsed, { degraded }),
    };
  }

  // The diary is a Class D read: the child's own words and apps, and the audit chain is
  // the family's answer to "who looked at this". It fails closed — a read that cannot be
  // recorded is exactly the read that must not happen quietly, so the content is not
  // served rather than served unlogged.
  try {
    await logSensitiveRead(client, {
      familyId: family.id,
      deviceId: device.id,
      category: "diary",
      rows: search ? search.results.length : entries.length,
    });
  } catch {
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

  return html(
    c,
    familyLayout(c, {
      title: `Diary · ${device.nickname}`,
      email: session.email,
      familyId: family.id,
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
        entriesHasNext: !searching && digest.length > entriesPage * DIARY_PAGE_SIZE,
        family,
        email: session.email,
        csrf,
      }),
    }),
  );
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
  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    return c.redirect(formErrorPath(back), 303);
  }

  const action = String(formValue(c, "action") ?? "");
  let result;

  // Once a signed revision exists, capture blocks are policy state. Reuse the policy
  // publisher so the signed body and its projection cannot drift; an unenrolled device
  // with no signed policy yet keeps the legacy direct-write path below.
  if ((action === "block" || action === "unblock") && await latestRevision(client, deviceId)) {
    return postPolicy(c);
  }

  if (action === "retention") {
    result = await client.rpc("rpc_set_retention_v1", {
      p_device: deviceId,
      p_days: Number(formValue(c, "days")),
    });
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
  const [stats, revision] = await Promise.all([
    deviceStats(client, device.id, days),
    latestRevision(client, device.id),
  ]);

  // The screen-time chart's series. `rpc_device_stats_v1` counts events; a day's foreground
  // minutes live in `usage_buckets`, one row per app, on the phone's own calendar day. The
  // dates come from reportDates() in the phone's zone for the same reason the reports page
  // uses them: `toISOString().slice(0, 10)` is the UTC date, and at 16:02 Pacific "today"
  // is already tomorrow. A date the phone never reported has no key here, which is how the
  // chart tells "no report" from "zero minutes" instead of drawing both as an empty day.
  const dates = reportDates(days, deviceTimezone(device));
  const totals = await usageTotalsByDate(client, device.id, dates);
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
  const rows = await allEvents(client, device.id);
  // toCsvFile carries the UTF-8 byte-order mark: the mark is part of the file, so it is
  // part of the hash the manifest publishes.
  const body = format === "csv" ? toCsvFile(rows) : toJson(rows);
  const manifest = buildManifest({ device, rows, format, body });

  // An export is the whole diary in one file, so the audit entry is written before a byte
  // of it leaves — a manifest request included, because the manifest describes the file.
  try {
    await logSensitiveRead(client, {
      familyId: family.id,
      deviceId: device.id,
      category: "export",
      rows: rows.length,
    });
  } catch {
    return c.json(
      {
        error: "AUDIT_UNAVAILABLE",
        message: "This export was not served because it could not be recorded in the audit log.",
      },
      503,
    );
  }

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
 * (`?restore=<code>`), which put a live credential in the Location header, in the
 * browser's address bar, and in the history of whatever device the parent used — and a
 * restore code is enough to take a phone's diary back. It now travels in a two-minute
 * `HttpOnly` cookie scoped to this one device's page, which expires it as it reads it:
 * a page reload shows nothing, and nothing is left in the database for later.
 */
export async function postDeviceRestoreCode(c) {
  const client = c.get("client");
  /** @type {any} */
  const family = c.get("family");

  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    // The restore form lives on the device page; the overview is where this used to go,
    // which said nothing at all.
    return c.redirect(formErrorPath(`/f/${family.id}/devices/${c.req.param("deviceId")}`), 303);
  }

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
    return c.redirect(`/f/${family.id}/devices/${device.id}`, 303);
  } catch (err) {
    return c.redirect(`/f/${family.id}/devices/${device.id}?error=${encodeURIComponent(String(err.message).slice(0, 80))}`, 303);
  }
}
