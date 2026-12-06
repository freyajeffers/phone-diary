import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";

import {
  CSV_BOM,
  buildManifest,
  csvCell,
  exportFileName,
  sanitizeCell,
  sha256Hex,
  toCsv,
  toCsvFile,
  toJson,
} from "../src/lib/export.js";

// One file of vectors, read by DeviceExportParityTest.kt as well. The phone and the
// portal write the same document for the same child, so they are held to one set of
// answers rather than to each other's opinions: change one exporter alone and one of
// these two tests fails.
const vectors = JSON.parse(
  readFileSync(
    new URL("../../android/app/src/test/resources/export-parity-vectors.json", import.meta.url),
    "utf8",
  ),
);

const EOL = vectors.line_ending;
const HEADER = vectors.columns.join(",");

/** The portal's row shape, from the thirteen column values both files write. */
function portalRow(values) {
  return {
    event_id: values.event_id,
    event_type: values.event_type,
    observed_at: values.observed_at,
    recorded_at: values.recorded_at,
    status: values.status,
    consent_category: values.consent_category,
    payload: {
      package_name: values.package,
      label: values.label,
      title: values.title,
      text: values.text,
      latitude: values.latitude,
      longitude: values.longitude,
      precision: values.precision,
    },
  };
}

const rows = () => vectors.records.map((record) => portalRow(record.values));

test("the mark is the three bytes Excel looks for", () => {
  assert.equal(CSV_BOM, vectors.bom);
  assert.deepEqual([...Buffer.from(CSV_BOM, "utf8")], [0xef, 0xbb, 0xbf]);
});

test("a CSV file is the mark followed by the body", () => {
  assert.equal(toCsvFile(rows()), `${CSV_BOM}${toCsv(rows())}`);
});

test("the body on its own carries no mark", () => {
  assert.ok(!toCsv(rows()).startsWith(CSV_BOM));
});

test("a JSON export carries no mark, which RFC 8259 forbids", () => {
  assert.ok(!toJson(rows()).startsWith(CSV_BOM));
});

test("the manifest hashes the mark too, so sha256sum agrees with the header", () => {
  const body = toCsvFile(rows());
  const manifest = buildManifest({ device: { id: "d1" }, rows: rows(), format: "csv", body });
  assert.equal(manifest.sha256, sha256Hex(body));
  // The mark is part of the file, so a hash taken over the text alone is a different
  // hash — and would have disagreed with the file the parent actually saved.
  assert.notEqual(manifest.sha256, sha256Hex(toCsv(rows())));
});

test("the header is the column order both files write", () => {
  assert.equal(toCsv([]), `${HEADER}${EOL}`);
  assert.equal(toCsvFile([]), `${CSV_BOM}${HEADER}${EOL}`);
});

for (const { value, expected } of vectors.neutralised) {
  test(`neutralises ${JSON.stringify(value)}`, () => {
    assert.equal(sanitizeCell(value), expected);
  });
}

for (const { value, expected } of vectors.cells) {
  test(`quotes ${JSON.stringify(value)}`, () => {
    assert.equal(csvCell(value), expected);
  });
}

for (const record of vectors.records) {
  test(`writes the same line as the phone: ${record.name}`, () => {
    assert.equal(toCsv([portalRow(record.values)]).split(EOL)[1], record.csv_line);
  });
}

test("the whole body is the vectors, line for line", () => {
  const expected = [HEADER, ...vectors.records.map((record) => record.csv_line)].join(EOL) + EOL;
  assert.equal(toCsv(rows()), expected);
});

for (const vector of vectors.file_names) {
  test(`names the file from ${JSON.stringify(vector.nickname)}`, () => {
    const name = exportFileName({ nickname: vector.nickname }, vector.format, new Date(vector.at));
    assert.equal(name, vector.expected);
  });
}

test("no name carries a path, a quote, a control character or anything non-ASCII", () => {
  for (const vector of vectors.file_names) {
    assert.match(
      vector.expected,
      /^phone-diary-[A-Za-z0-9][A-Za-z0-9_-]*-\d{4}-\d{2}-\d{2}T\d{6}\.(csv|json)$/,
    );
    assert.doesNotMatch(vector.expected, /[\u0000-\u001f\u007f"\\/:*?<>|]/);
  }
});

test("a name made now is still a name a header and a filesystem can hold", () => {
  assert.match(
    exportFileName({ nickname: "Maddie" }, "csv"),
    /^phone-diary-Maddie-\d{4}-\d{2}-\d{2}T\d{6}\.csv$/,
  );
});

test("a format the route cannot pass still cannot carry a path", () => {
  const name = exportFileName(
    { nickname: "Maddie" },
    "../../etc/passwd",
    new Date(vectors.file_names[0].at),
  );
  assert.doesNotMatch(name, /[/\\]/);
  assert.equal(name, "phone-diary-Maddie-2026-12-06T092211.etcpasswd");
});
