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

/**
 * One finished cell: neutralised, then RFC 4180 quoted. Exported because the phone
 * writes the same two steps in `DeviceExport.cell`, and one set of vectors has to be
 * able to name both.
 */
export function csvCell(value) {
  const text = sanitizeCell(value);
  if (/[",\n\r]/.test(text)) return `"${text.replaceAll('"', '""')}"`;
  return text;
}

/**
 * Three bytes at the head of the file that say "this is UTF-8".
 *
 * Without it Excel reads a CSV in the machine's legacy encoding, so a phone called
 * "Zoë" arrives as "ZoÃ«" — the export is the one place a parent opens the diary in
 * a spreadsheet, and mojibake is a report that the file is corrupted.
 */
export const CSV_BOM = "\uFEFF";

/** @param {any[]} rows */
export function toCsv(rows) {
  const lines = [COLUMNS.join(",")];
  for (const row of rows) {
    const flat = flatten(row);
    lines.push(COLUMNS.map((c) => csvCell(flat[c])).join(","));
  }
  return `${lines.join("\r\n")}\r\n`;
}

/**
 * The CSV as the parent downloads it: the body plus the mark Excel needs.
 *
 * The mark travels with the body rather than being added by the response, because the
 * manifest hashes what is served. A hash that covered the text but not the first three
 * bytes would disagree with `sha256sum` on the very file the parent saved.
 *
 * @param {any[]} rows
 */
export function toCsvFile(rows) {
  return `${CSV_BOM}${toCsv(rows)}`;
}

/** @param {any[]} rows */
export function toJson(rows) {
  return JSON.stringify(rows.map(flatten), null, 2);
}

/**
 * What an export does not contain, so the manifest can say it out loud.
 *
 * Three disclosure notes travel with every export so a parent knows what can appear
 * and what a blank cell means:
 *
 *   * captured screen text and snapshots are unredacted and may include text shown in
 *     password fields;
 *   * an app on the family's block list is never recorded, so its events are absent
 *     rather than empty;
 *   * notification and screen text are stored only with the child's consent, and the
 *     database strips the text when consent is absent.
 *
 * The first two are policy, not per-row facts, so they travel as the note. The third is
 * counted where it is visible: the phone drops an empty capture instead of storing it,
 * so a SCREEN_TEXT row whose text is not in the file had that text withheld. A
 * notification without text is *not* counted — a notification genuinely can be empty,
 * and claiming otherwise would put a number on a guess.
 *
 * @param {any[]} rows
 */
export function redactionSummary(rows) {
  let withheld = 0;
  for (const row of rows ?? []) {
    if (row?.event_type !== "SCREEN_TEXT") continue;
    const payload = row.payload ?? {};
    if (!payload.screen_text && !payload.text) withheld += 1;
  }
  return {
    screen_text_withheld: withheld,
    note:
      "Captured screen text and snapshots are unredacted and may include text shown in " +
      "password fields. Apps on the block list are never recorded. " +
      "Notification and screen text are stored only with the child's consent, so absent " +
      "text was withheld rather than empty.",
  };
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
    // The file is the record, and the manifest is the account of it: what was left out
    // belongs here rather than in a comment header, because the body is hashed exactly
    // as served and a header would change the bytes the hash describes.
    redactions: redactionSummary(rows),
    note:
      "sha256 covers the file body exactly as served. Verify with: sha256sum <file>",
  };
}

/** Long enough to read at a glance, short enough that a filesystem will not truncate it. */
const MAX_SLUG = 40;

/**
 * A nickname reduced to something that can sit in a header and in a filename.
 *
 * Accents are folded rather than deleted ("Zoë" is "Zoe", not "Zo"), every run of
 * anything else — a slash, a quote, a control character, a script this file cannot
 * spell — becomes one dash, and the dashes at either end are removed so a name cannot
 * begin with "-" and be read as an option. A nickname of "../../etc/passwd" therefore
 * names the file "etc-passwd", and one that is nothing but punctuation falls back to
 * "device" instead of producing "phone-diary--.csv".
 *
 * ASCII is a requirement, not tidiness: Content-Disposition has no encoding for a
 * quoted filename, so a non-ASCII byte in the header is the bug RFC 5987 exists for.
 * `DeviceExport.fileName` on the phone applies the same rules, and the shared vectors
 * in `android/app/src/test/resources/export-parity-vectors.json` keep them together.
 *
 * @param {unknown} value
 */
function slug(value) {
  const folded = String(value ?? "")
    .normalize("NFD")
    .replace(/\p{M}+/gu, "");
  const dashed = folded
    .replace(/[^A-Za-z0-9_-]+/gu, "-")
    .replace(/^-+|-+$/gu, "")
    .slice(0, MAX_SLUG)
    .replace(/-+$/u, "");
  return dashed || "device";
}

/** UTC to the second: 2026-12-06T09:22:11Z becomes 2026-12-06T092211. */
function stamp(at) {
  return at.toISOString().slice(0, 19).replaceAll(":", "");
}

/**
 * A filename that cannot smuggle a path or a shell metacharacter.
 *
 * @param {{nickname?: string|null}} device
 * @param {string} format
 * @param {Date} [at] — the moment in the name; a test passes one instead of now.
 */
export function exportFileName(device, format, at = new Date()) {
  const extension = String(format).toLowerCase().replace(/[^a-z0-9]+/gu, "") || "txt";
  return `phone-diary-${slug(device?.nickname)}-${stamp(at)}.${extension}`;
}
