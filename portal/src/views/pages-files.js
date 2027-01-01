// @ts-check
// File Explorer page for a managed device (HTML counterpart to GET /files).
// Pure server-rendered HTML, zero scripts, 100% translated via t().

import { t } from "../i18n/index.js";
import { emptyState } from "../lib/empty-state.js";
import { absoluteTime, deviceTimezone, escapeHtml, relativeTime } from "../lib/format.js";
import { deviceNavigation } from "./frame.js";
import { timeZoneBadge } from "../lib/diary-view.js";

/** @param {number | null | undefined} bytes */
export function formatFileSize(bytes) {
  if (typeof bytes !== "number" || !Number.isFinite(bytes) || bytes < 0) return "—";
  if (bytes < 1024) return `${bytes} B`;
  const kb = bytes / 1024;
  if (kb < 1024) return `${kb.toFixed(kb < 10 ? 1 : 0)} KB`;
  const mb = kb / 1024;
  if (mb < 1024) return `${mb.toFixed(mb < 10 ? 1 : 0)} MB`;
  const gb = mb / 1024;
  return `${gb.toFixed(2)} GB`;
}

/** @param {string} base @param {{path?: string | null, page?: number, limit?: number}} params */
function filesHref(base, { path = null, page = 1, limit = 50 } = {}) {
  const sp = new URLSearchParams();
  if (path) sp.set("path", path);
  if (page > 1) sp.set("page", String(page));
  if (limit && limit !== 50) sp.set("limit", String(limit));
  const qs = sp.toString();
  return qs ? `${base}?${qs}` : base;
}

/** @param {string} base @param {string | null} currentPath @param {number} limit */
function breadcrumbHtml(base, currentPath, limit) {
  if (!currentPath) return "";
  const parts = currentPath.split("/").filter(Boolean);
  let acc = "";
  const crumbs = [
    `<a href="${escapeHtml(filesHref(base, { limit }))}">${escapeHtml(t("body.files.root"))}</a>`,
    ...parts.map((part, idx) => {
      acc = acc ? `${acc}/${part}` : part;
      const isLast = idx === parts.length - 1;
      if (isLast) return `<span aria-current="location">${escapeHtml(part)}</span>`;
      return `<a href="${escapeHtml(filesHref(base, { path: `${acc}/`, limit }))}">${escapeHtml(part)}</a>`;
    }),
  ];
  return `<nav class="subnav files-breadcrumbs" aria-label="${escapeHtml(t("body.files.breadcrumbsLabel"))}">${crumbs.join(" / ")}</nav>`;
}

/**
 * File Explorer HTML view.
 *
 * @param {{
 *   device: any,
 *   family: any,
 *   results?: any[],
 *   query?: { path: string | null, limit: number, offset: number, page: number },
 *   hasMore?: boolean,
 * }} opts
 */
export function filesPage({
  device,
  family,
  results = [],
  query = { path: null, limit: 50, offset: 0, page: 1 },
  hasMore = false,
}) {
  const base = `/f/${family.id}/devices/${device.id}/files`;
  const tz = deviceTimezone(device);
  const currentPath = query.path ?? null;
  const page = query.page ?? 1;
  const limit = query.limit ?? 50;

  const jsonSep = currentPath || page > 1 || limit !== 50 ? "&" : "?";
  const jsonUrl = `${filesHref(base, { path: currentPath, page, limit })}${jsonSep}format=json`;
  const filterForm = renderFilterForm({ base, currentPath, limit, jsonUrl });
  const rowsHtml = renderFileRows({ base, results, currentPath, limit, tz });

  const pagerLinks = [];
  if (page > 1) {
    pagerLinks.push(
      `<a class="button secondary" rel="prev" href="${escapeHtml(filesHref(base, { path: currentPath, page: page - 1, limit }))}">${escapeHtml(t("body.files.previous"))}</a>`,
    );
  }
  if (hasMore) {
    pagerLinks.push(
      `<a class="button secondary" rel="next" href="${escapeHtml(filesHref(base, { path: currentPath, page: page + 1, limit }))}">${escapeHtml(t("body.files.next"))}</a>`,
    );
  }
  const pagerHtml = pagerLinks.length ? `<p class="row">${pagerLinks.join(" ")}</p>` : "";

  return `<h1>${t("body.files.title", { device: escapeHtml(device.nickname) })}</h1>
${deviceNavigation(family, device, "files")}
<p class="lede">${t("body.files.lede")}</p>
${timeZoneBadge(tz)}
${filterForm}
${breadcrumbHtml(base, currentPath, limit)}
${rowsHtml}
${pagerHtml}
<p class="meta">${t("body.files.pageNote", { page: String(page) })}</p>`;
}

/** @param {{base: string, currentPath: string | null, limit: number, jsonUrl: string}} opts */
function renderFilterForm({ base, currentPath, limit, jsonUrl }) {
  const clear = currentPath
    ? `<a class="button secondary" href="${escapeHtml(filesHref(base, { limit }))}">${escapeHtml(t("body.files.clearFilter"))}</a>`
    : "";
  return `<form class="row files-filter" method="get" action="${escapeHtml(base)}" role="search" aria-label="${escapeHtml(t("body.files.filterLabel"))}">
    <label for="files-path-input">${escapeHtml(t("body.files.pathLabel"))}</label>
    <input id="files-path-input" type="search" name="path" value="${escapeHtml(currentPath ?? "")}" placeholder="${escapeHtml(t("body.files.pathPlaceholder"))}">
    <button class="button secondary" type="submit">${escapeHtml(t("body.files.filterButton"))}</button>
    ${clear}
    <a class="meta" href="${escapeHtml(jsonUrl)}">${escapeHtml(t("body.files.jsonLink"))}</a>
  </form>`;
}

/** @param {any} item @param {string} base @param {number} limit @param {string} tz */
function renderFileRow(item, base, limit, tz) {
  const isDir = item?.is_directory === true;
  const name = String(item?.file_name ?? item?.relative_path ?? "");
  const relPath = String(item?.relative_path ?? "");
  const dir = String(item?.directory ?? "");
  const kindBadge = isDir
    ? `<span class="pill">${escapeHtml(t("body.files.folder"))}</span>`
    : `<span class="meta">${escapeHtml(item?.mime_type || t("body.files.file"))}</span>`;
  const dirPrefix = relPath.endsWith("/") ? relPath : `${relPath}/`;
  const nameCell = isDir
    ? `<a href="${escapeHtml(filesHref(base, { path: dirPrefix, limit }))}">${escapeHtml(name)}/</a>`
    : `<span>${escapeHtml(name)}</span>`;
  let pathHint = "";
  if (dir) { pathHint = `<div class="meta">${escapeHtml(dir)}</div>`; }
  const sizeText = isDir ? "—" : formatFileSize(item?.size_bytes);
  const modified = item?.modified_at
    ? `<time datetime="${escapeHtml(String(item.modified_at))}">${escapeHtml(absoluteTime(item.modified_at, tz) || relativeTime(item.modified_at))}</time>`
    : "—";
  return `<tr><td>${nameCell}${pathHint}</td><td>${kindBadge}</td><td>${escapeHtml(sizeText)}</td><td>${modified}</td></tr>`;
}

/** @param {{base: string, results: any[], currentPath: string | null, limit: number, tz: string}} opts */
function renderFileRows({ base, results, currentPath, limit, tz }) {
  if (!results.length) {
    const emptyKey = currentPath ? "body.files.emptyFiltered" : "body.files.empty";
    return emptyState({
      illustration: "quiet_day",
      html: `<div class="notice" role="status">${escapeHtml(t(emptyKey))}</div>`,
    });
  }
  const bodyRows = results.map(function mapRow(item) { return renderFileRow(item, base, limit, tz); }).join("");
  return `<div class="table-scroll">
    <table class="files-table" aria-label="${escapeHtml(t("body.files.tableLabel"))}">
      <thead>
        <tr>
          <th scope="col">${escapeHtml(t("body.files.colName"))}</th>
          <th scope="col">${escapeHtml(t("body.files.colType"))}</th>
          <th scope="col">${escapeHtml(t("body.files.colSize"))}</th>
          <th scope="col">${escapeHtml(t("body.files.colModified"))}</th>
        </tr>
      </thead>
      <tbody>${bodyRows}</tbody>
    </table>
  </div>`;
}
