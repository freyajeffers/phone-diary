/**
 * Export: a parent's (or a child's) copy of their own diary.
 *
 * The manifest is the point. An export nobody can verify is a file that could have
 * been truncated, edited, or produced from a different window, and a parent has no
 * way to tell. So every export carries the row count, the window, and a SHA-256 of
 * the bytes — printed in the response headers, in the JSON body, and as the first
 * line of the CSV.
 */

import { createHash } from "node:crypto";

/** @param {string} text */
export function sha256Hex(text) {
  return createHash("sha256").update(text, "utf8").digest("hex");
}

const COLUMNS = [
  "event_id",
  "event_type",
  "observed_at",
  "recorded_at",
  "status",
  "consent_category",
  "package",
  "label",
  "title",
  "text",
  "latitude",
  "longitude",
  "precision",
];

/** @param {any} row */
function flatten(row) {
  const payload = row.payload ?? {};
  return {
    event_id: row.event_id ?? "",
    event_type: row.event_type ?? "",
    observed_at: row.observed_at ?? "",
    recorded_at: row.recorded_at ?? "",
    status: row.status ?? "",
    consent_category: row.consent_category ?? "",
    package: payload.package_name ?? payload.package ?? "",
    label: payload.label ?? "",
    title: payload.title ?? "",
    // Screen text is the same field as notification text to a parent reading a
    // CSV; the event_type distinguishes them.
    text: payload.text ?? payload.screen_text ?? "",
    latitude: payload.latitude ?? "",
    longitude: payload.longitude ?? "",
    precision: payload.precision ?? "",
  };
}

/** RFC 4180 quoting: a comma, quote, or newline must not break the file. */
/**
 * Spreadsheet formulas are executable content. A cell whose first non-space
 * character is one of these prefixes is neutralised before RFC 4180 quoting.
 * Leading spaces are ignored (Excel does too), but a leading tab or CR is
 * itself a trigger, so only spaces are skipped here.
 */
export function sanitizeCell(value) {
  let text = value === null || value === undefined ? "" : String(value);
  const first = text.replace(/^ +/, "")[0] ?? "";
  if (first && "=+-@\t\r".includes(first)) text = `'${text}`;
  return text;
}

function csvCell(value) {
  const text = sanitizeCell(value);
  if (/[",\n\r]/.test(text)) return `"${text.replaceAll('"', '""')}"`;
  return text;
}

/** @param {any[]} rows */
export function toCsv(rows) {
  const lines = [COLUMNS.join(",")];
  for (const row of rows) {
    const flat = flatten(row);
    lines.push(COLUMNS.map((c) => csvCell(flat[c])).join(","));
  }
  return `${lines.join("\r\n")}\r\n`;
}

/** @param {any[]} rows */
export function toJson(rows) {
  return JSON.stringify(rows.map(flatten), null, 2);
}

/**
 * @param {{device: any, rows: any[], format: "json"|"csv", body: string, from?: string|null, to?: string|null}} input
 */
export function buildManifest({ device, rows, format, body, from = null, to = null }) {
  return {
    format,
    device_id: device.id,
    device_nickname: device.nickname,
    generated_at: new Date().toISOString(),
    rows: rows.length,
    window: { from, to },
    sha256: sha256Hex(body),
    note:
      "sha256 covers the file body exactly as served. Verify with: sha256sum <file>",
  };
}

/** A filename that cannot smuggle a path or a shell metacharacter. */
export function exportFileName(device, format) {
  const safe = String(device.nickname ?? "device").replace(/[^A-Za-z0-9_-]+/g, "-").slice(0, 40);
  const stamp = new Date().toISOString().slice(0, 19).replaceAll(":", "");
  return `phone-diary-${safe}-${stamp}.${format}`;
}
