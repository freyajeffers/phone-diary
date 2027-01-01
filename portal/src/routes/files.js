// @ts-check
// File inventory: the files a phone has reported, read through the audited RPC.
//
// This is the JSON half of the File Explorer (KB-FS-03). The route is a thin,
// honest reader: the database's `rpc_file_inventory_v1` is both the authorization
// boundary (owner/parent only, family derived from the device) and the audit
// boundary (one READ_SENSITIVE_DATA entry per call), so nothing here re-implements
// either. What it does own is the traversal: resolving the device inside the family
// in the path, clamping the page window to what the RPC accepts, and turning the
// database's refusals into the portal's own answers.

import { denialJson, isForbidden, isNotFound } from "../lib/access.js";
import { fileInventory } from "../lib/queries.js";
import { parsePageParam } from "../lib/format.js";
import { errorPage, filesPage } from "../views.js";
import { deviceInFamily } from "./device.js";
import { denialPage } from "../lib/access.js";
import { familyLayout, html } from "./page-frame.js";

/** Rows one page holds when the caller does not ask. */
export const FILES_PAGE_SIZE = 50;

/** The RPC's own ceiling (`least(coalesce(p_limit, 50), 200)` in the migration). */
export const FILES_MAX_PAGE_SIZE = 200;

/** The RPC's own offset bound; the route clamps here so a hand-edited URL is a page, not a 502. */
export const FILES_MAX_OFFSET = 1_000_000;

/** A device id is a uuid; anything else would be a PostgREST cast error dressed as a 500. */
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

/** @param {unknown} value @param {number} min @param {number} max @param {number} fallback */
function clampInt(value, min, max, fallback) {
  const number = Number.parseInt(String(value ?? ""), 10);
  if (!Number.isFinite(number)) return fallback;
  return Math.min(max, Math.max(min, number));
}

/**
 * The query window, read once so the handler, the response echo and a view all agree.
 *
 * Supported, because the RPC supports them:
 *   path (alias dir)   relative-path prefix filter  -> p_path
 *   limit | page_size  1..200 (default 50)          -> p_limit
 *   page               1-based page number         -> offset = (page - 1) * limit
 *   offset             rows to skip; wins over page
 *
 * Not supported, deliberately: free-text search (`q`) and extension filters. The RPC
 * has no such parameters, and the only way to fake them here would be to fetch page
 * after page and filter in this process — every one of those calls writes its own
 * audit entry and none of them knows where the matches end. A search box needs a
 * search parameter in SQL, not a loop in a route.
 *
 * @param {{query: (name: string) => string | undefined}} req
 */
export function parseInventoryQuery(req) {
  const rawPath = String(req.query("path") ?? req.query("dir") ?? "").trim();
  const limit = clampInt(req.query("limit") ?? req.query("page_size"), 1, FILES_MAX_PAGE_SIZE, FILES_PAGE_SIZE);
  const rawOffset = req.query("offset");
  const offset =
    rawOffset !== undefined
      ? clampInt(rawOffset, 0, FILES_MAX_OFFSET, 0)
      : Math.min(FILES_MAX_OFFSET, (parsePageParam(req.query("page")) - 1) * limit);
  // The page the caller is on, derived from the window actually served, so a
  // response can never claim a page it did not read.
  const page = Math.floor(offset / limit) + 1;
  return { path: rawPath === "" ? null : rawPath, limit, offset, page };
}

/** @param {string} relative @returns {string} */
function directoryOf(relative) {
  const trimmed = relative.replace(/\/+$/, "");
  const cut = trimmed.lastIndexOf("/");
  return cut > 0 ? trimmed.slice(0, cut) : cut === 0 ? "/" : "";
}

/** @param {string} relative @returns {string} */
function baseName(relative) {
  const trimmed = relative.replace(/\/+$/, "");
  return trimmed.slice(trimmed.lastIndexOf("/") + 1);
}

/**
 * One inventory row, as the File Explorer consumes it.
 *
 * The RPC's seven contract columns pass through untouched, and two are derived for
 * the view so it never has to parse a path itself: `path` (the full path the phone
 * reported) and `directory` (everything before the final segment).
 *
 * @param {any} row
 */
export function toFileRecord(row) {
  const relative = typeof row?.relative_path === "string" ? row.relative_path : "";
  const name = typeof row?.file_name === "string" && row.file_name ? row.file_name : baseName(relative);
  return {
    path: relative,
    relative_path: relative,
    file_name: name,
    directory: directoryOf(relative),
    size_bytes: row?.size_bytes ?? null,
    mime_type: row?.mime_type ?? null,
    sha256: row?.sha256 ?? null,
    modified_at: row?.modified_at ?? null,
    is_directory: row?.is_directory === true,
  };
}

/**
 * True when the caller is a browser asking for the HTML File Explorer rather than
 * the JSON API. `?format=json` always forces JSON; requests without `Accept: text/html`
 * (including curl and automated API clients) stay on the JSON contract.
 * @param {any} c
 */
function wantsHtml(c) {
  if (String(c.req.query("format") ?? "").toLowerCase() === "json") return false;
  const accept = String(c.req.header("accept") ?? "");
  return accept.includes("text/html");
}

/** @param {any} c @param {boolean} asHtml */
function notFound(c, asHtml = false) {
  if (!asHtml) return c.json({ error: "NOT_FOUND" }, 404);
  const session = c.get("session");
  return html(
    c,
    familyLayout(c, {
      title: "Not found",
      email: session?.email ?? "",
      body: errorPage({ message: "That device is not part of this family." }),
    }),
    404,
  );
}

/**
 * GET /f/:familyId/devices/:deviceId/files
 *
 * The device in the path must be a device of the family in the path; the family
 * guard has already loaded that family and checked the caller belongs to it.
 *
 * Response `200 application/json` (the schema the view task consumes):
 *
 *   {
 *     device: { id: string, nickname: string, timezone: string | null },
 *     query:  { path: string | null, limit: number, offset: number, page: number },
 *     count:  number,        // rows in this page
 *     has_more: boolean,     // true when the RPC had at least one row past this page
 *     results: [{
 *       path: string,          // full path as the phone reported it (== relative_path)
 *       relative_path: string,
 *       file_name: string,
 *       directory: string,     // "" at the root, otherwise the parent path
 *       size_bytes: number | null,
 *       mime_type: string | null,
 *       sha256: string | null,
 *       modified_at: string | null,   // ISO 8601 timestamp; the view renders it in device timezone
 *       is_directory: boolean
 *     }]
 *   }
 *
 * The RPC returns no total and no parent entry, so none is invented here: `has_more`
 * is decided by asking for one row more than the page shows, which is the only
 * honest way to know without a count.
 *
 * Refusals, in the portal's own vocabulary rather than the database's:
 *   401  unauthenticated (answered by the family guard for JSON callers; a browser
 *        is sent to sign-in instead)
 *   404  unknown family, unknown device, or a device outside the family in the path
 *   403  a member who is not a reader (a viewer)  ->  accessDenied.files
 *   502  the RPC failed (the audit chain is down, the database is not serving)
 *
 * @param {any} c
 */
export async function getDeviceFiles(c) {
  const client = c.get("client");
  const session = c.get("session");
  const family = c.get("family");
  const deviceId = String(c.req.param("deviceId") ?? "");
  const asHtml = wantsHtml(c);

  // Before any round trip: a non-uuid id is not a device, and asking PostgREST
  // would turn a typo into a cast error and a 500.
  if (!UUID.test(deviceId)) return notFound(c, asHtml);

  const device = await deviceInFamily(client, family, deviceId);
  if (!device) return notFound(c, asHtml);

  const query = parseInventoryQuery(c.req);
  /** @type {any[]} */
  let rows;
  try {
    // One row more than the page shows decides whether a next page exists.
    rows = await fileInventory(client, device.id, {
      path: query.path,
      limit: query.limit + 1,
      offset: query.offset,
    });
  } catch (error) {
    // The RPC is owner/parent-only and audited, so a viewer gets a 403 that says
    // so rather than a 502 that looks like an outage; a device the database no
    // longer has is a 404; and the database's FORBIDDEN never becomes the body.
    if (isForbidden(error)) {
      return asHtml
        ? denialPage(c, { reason: "files", family, device, current: "files" })
        : denialJson(c, "files");
    }
    if (isNotFound(error)) return notFound(c, asHtml);
    console.error("portal: file inventory unavailable:", String(error));
    if (asHtml) {
      return html(
        c,
        familyLayout(c, {
          title: "Files unavailable",
          email: session?.email ?? "",
          familyId: family.id,
          current: "files",
          body: errorPage({
            heading: "This page cannot be shown right now",
            message: "The file inventory could not be read. Try again in a moment.",
            actionHref: `/f/${family.id}/devices/${device.id}`,
            actionLabel: "Back to this phone",
          }),
        }),
        502,
      );
    }
    return c.json(
      {
        error: "UPSTREAM_FAILED",
        message: "The file inventory could not be read right now.",
      },
      502,
    );
  }

  const hasMore = rows.length > query.limit;
  const results = rows.slice(0, query.limit).map(toFileRecord);
  // A page of a phone's file names is not something a cache or a shared proxy
  // should keep; the frame's middleware already sets no-store, this repeats it
  // for a route that can be reached as a bare JSON endpoint.
  c.header("Cache-Control", "no-store");
  if (asHtml) {
    return html(
      c,
      familyLayout(c, {
        title: `Files · ${device.nickname ?? ""}`,
        email: session?.email ?? "",
        familyId: family.id,
        current: "files",
        body: filesPage({ device, family, results, query, hasMore }),
      }),
    );
  }
  return c.json({
    device: { id: device.id, nickname: device.nickname ?? "", timezone: device.timezone ?? null },
    query,
    count: results.length,
    has_more: hasMore,
    results,
  });
}
