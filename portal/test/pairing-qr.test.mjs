// @ts-check
// W02-13: a QR is only a convenience if it scans. Everything here is about the parts of
// that sentence a test can hold: the link it encodes, the geometry compared against an
// encoder written by someone else, the quiet zone, and the one `<path>` the browser is
// actually given.
//
// There is no QR decoder in this repository and no network in this suite, so the symbol
// is read back by an independent reader below — the standard's layout restated from the
// figures rather than imported from the encoder. The reference file beside this test is
// the second opinion: four symbols produced by python-qrcode, byte for byte.

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";

import {
  PAIRING_ALPHABET,
  PAIRING_CODE_LENGTH,
  QUIET_ZONE,
  pairingQrSvg,
  pairingUri,
  qrMatrix,
  qrSvg,
  spokenCode,
} from "../src/lib/qr-svg.js";
import { CSS, pairingPanel } from "../src/views.js";

/** @type {{ note: string, cases: { why: string, text: string, version: number, mask: number, rows: string[] }[] }} */
const REFERENCE = JSON.parse(
  readFileSync(new URL("./qr-reference.json", import.meta.url), "utf8"),
);

const LINK = "phonediary://pair?code=ABCDEFGH";

// --- Reading a symbol back, the way a scanner would ---------------------------------

/**
 * The cells that carry data, per ISO/IEC 18004 figures 3-6.
 *
 * @param {number} version
 */
function functionCells(version) {
  const size = 17 + 4 * version;
  /** @type {boolean[][]} */
  const taken = Array.from({ length: size }, () => new Array(size).fill(false));
  /** @param {number} row @param {number} column */
  const mark = (row, column) => {
    if (row >= 0 && row < size && column >= 0 && column < size) taken[row][column] = true;
  };

  for (let i = 0; i < 8; i += 1) {
    for (let j = 0; j < 8; j += 1) {
      mark(i, j);
      mark(i, size - 1 - j);
      mark(size - 1 - i, j);
    }
  }
  // Alignment centres per version, read from the standard's table rather than imported from
  // the encoder: this reader exists to disagree with the encoder when it is wrong.
  const centres = {
    1: [], 2: [18], 3: [22], 4: [26], 5: [30], 6: [34], 7: [22, 38], 8: [24, 42],
    9: [26, 46], 10: [28, 50], 11: [30, 54], 12: [32, 58], 13: [34, 62],
    14: [26, 46, 66], 15: [26, 48, 70], 16: [26, 50, 74], 17: [30, 54, 78],
    18: [30, 56, 82], 19: [30, 58, 86], 20: [34, 62, 90], 21: [28, 50, 72, 94],
    22: [26, 50, 74, 98], 23: [30, 54, 78, 102], 24: [28, 54, 80, 106],
    25: [32, 58, 84, 110], 26: [30, 58, 86, 114], 27: [34, 62, 90, 118],
    28: [26, 50, 74, 98, 122], 29: [30, 54, 78, 102, 126], 30: [26, 52, 78, 104, 130],
  }[version];
  for (const row of [6, ...centres]) {
    for (const column of [6, ...centres]) {
      if (taken[row][column]) continue;
      for (let dr = -2; dr <= 2; dr += 1) {
        for (let dc = -2; dc <= 2; dc += 1) mark(row + dr, column + dc);
      }
    }
  }

  // Timing after alignment, for the same reason the encoder draws it in that order: from
  // version 7 an alignment pattern sits on the timing row and column, and marking timing
  // first makes those two patterns look already taken.
  for (let i = 0; i < size; i += 1) {
    mark(6, i);
    mark(i, 6);
  }

  // Versions 7 and up carry the symbol's own size in two 3x6 blocks.
  if (version >= 7) {
    for (let i = 0; i < 18; i += 1) {
      mark(size - 11 + (i % 3), Math.floor(i / 3));
      mark(Math.floor(i / 3), size - 11 + (i % 3));
    }
  }

  for (let i = 0; i <= 8; i += 1) {
    mark(8, i);
    mark(i, 8);
  }
  for (let i = 0; i < 8; i += 1) mark(8, size - 1 - i);
  for (let i = 0; i < 7; i += 1) mark(size - 1 - i, 8);
  mark(size - 8, 8);

  return taken;
}

/** @param {number} mask @param {number} row @param {number} column */
function masked(mask, row, column) {
  switch (mask) {
    case 0: return (row + column) % 2 === 0;
    case 1: return row % 2 === 0;
    case 2: return column % 3 === 0;
    case 3: return (row + column) % 3 === 0;
    case 4: return (Math.floor(row / 2) + Math.floor(column / 3)) % 2 === 0;
    case 5: return ((row * column) % 2) + ((row * column) % 3) === 0;
    case 6: return (((row * column) % 2) + ((row * column) % 3)) % 2 === 0;
    default: return (((row + column) % 2) + ((row * column) % 3)) % 2 === 0;
  }
}

/**
 * The 15 format bits, read from the copy beside the top-left finder.
 *
 * @param {boolean[][]} modules
 */
function readFormat(modules) {
  let bits = 0;
  for (let i = 0; i <= 5; i += 1) bits |= (modules[i][8] ? 1 : 0) << i;
  bits |= (modules[7][8] ? 1 : 0) << 6;
  bits |= (modules[8][8] ? 1 : 0) << 7;
  bits |= (modules[8][7] ? 1 : 0) << 8;
  for (let i = 9; i < 15; i += 1) bits |= (modules[8][14 - i] ? 1 : 0) << i;
  return bits ^ 0x5412;
}

/**
 * The codewords a scanner would recover: unmask, walk the zig-zag, then undo the
 * interleaving of the data blocks.
 *
 * @param {boolean[][]} modules
 * @param {number} version
 */
function readDataCodewords(modules, version) {
  const size = modules.length;
  const format = readFormat(modules);
  assert.equal((format >> 13) & 0b11, 0b00, "the symbol does not claim error-correction level M");
  const mask = (format >> 10) & 0b111;

  const taken = functionCells(version);
  /** @type {number[]} */
  const bits = [];
  let upward = true;
  for (let right = size - 1; right >= 1; right -= 2) {
    if (right === 6) right = 5;
    for (let step = 0; step < size; step += 1) {
      const row = upward ? size - 1 - step : step;
      for (let column = right; column > right - 2; column -= 1) {
        if (taken[row][column]) continue;
        bits.push((modules[row][column] ? 1 : 0) ^ (masked(mask, row, column) ? 1 : 0));
      }
    }
    upward = !upward;
  }

  /** @type {number[]} */
  const stream = [];
  for (let i = 0; i + 8 <= bits.length; i += 8) {
    let byte = 0;
    for (let j = 0; j < 8; j += 1) byte = (byte << 1) | bits[i + j];
    stream.push(byte);
  }

  /** @type {Record<number, number[][]>} [dataCodewords, blocks] per group, shorter first */
  const blockShape = {
    1: [[16, 1]], 2: [[28, 1]], 3: [[44, 1]], 4: [[32, 2]], 5: [[43, 2]], 6: [[27, 4]],
    7: [[31, 4]], 8: [[38, 2], [39, 2]], 9: [[36, 3], [37, 2]], 10: [[43, 4], [44, 1]],
    11: [[50, 1], [51, 4]], 12: [[36, 6], [37, 2]], 13: [[37, 8], [38, 1]],
    14: [[40, 4], [41, 5]], 15: [[41, 5], [42, 5]], 16: [[45, 7], [46, 3]],
    17: [[46, 10], [47, 1]], 18: [[43, 9], [44, 4]], 19: [[44, 3], [45, 11]],
    20: [[41, 3], [42, 13]], 21: [[42, 17]], 22: [[46, 17]], 23: [[47, 4], [48, 14]],
    24: [[45, 6], [46, 14]], 25: [[47, 8], [48, 13]], 26: [[46, 19], [47, 4]],
    27: [[45, 22], [46, 3]], 28: [[45, 3], [46, 23]], 29: [[45, 21], [46, 7]],
    30: [[47, 19], [48, 10]],
  };
  /** @type {number[][]} */
  const blocks = [];
  for (const [length, count] of blockShape[version]) {
    for (let i = 0; i < count; i += 1) blocks.push(new Array(length).fill(0));
  }
  // The interleave is column-wise, with the shorter blocks' tails arriving last.
  const longest = Math.max(...blocks.map((block) => block.length));
  let at = 0;
  for (let i = 0; i < longest; i += 1) {
    for (const block of blocks) if (i < block.length) block[i] = stream[at++];
  }
  return { mask, codewords: blocks.flat() };
}

/**
 * The text a scanner would get back out of the symbol.
 *
 * @param {boolean[][]} modules
 * @param {number} version
 */
function readPayload(modules, version) {
  const { mask, codewords } = readDataCodewords(modules, version);
  const ALPHANUMERIC = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ $%*+-./:";

  /** @type {number[]} */
  const bits = [];
  for (const byte of codewords) for (let i = 7; i >= 0; i -= 1) bits.push((byte >>> i) & 1);
  let at = 0;
  /** @param {number} count */
  const take = (count) => {
    let value = 0;
    for (let i = 0; i < count; i += 1) value = (value << 1) | bits[at++];
    return value;
  };

  const mode = take(4);
  const wide = version >= 10;
  if (mode === 0b0100) {
    const length = take(wide ? 16 : 8);
    const bytes = [];
    for (let i = 0; i < length; i += 1) bytes.push(take(8));
    return { mask, text: new TextDecoder().decode(new Uint8Array(bytes)), mode: "byte" };
  }
  if (mode === 0b0010) {
    const length = take(wide ? 11 : 9);
    let text = "";
    for (let i = 0; i < length; i += 2) {
      const pair = take(i + 1 < length ? 11 : 6);
      text += i + 1 < length
        ? ALPHANUMERIC[Math.floor(pair / 45)] + ALPHANUMERIC[pair % 45]
        : ALPHANUMERIC[pair];
    }
    return { mask, text, mode: "alphanumeric" };
  }
  assert.fail(`unexpected mode indicator ${mode.toString(2)}`);
}

/**
 * The modules an SVG `<path>` actually draws: every run subpath, back into a grid that
 * includes the quiet zone.
 *
 * @param {string} svg
 */
function pathGrid(svg) {
  const view = /viewBox="0 0 (\d+) (\d+)"/.exec(svg);
  assert.ok(view, "the SVG has no viewBox");
  const span = Number(view[1]);
  assert.equal(Number(view[2]), span, "the viewBox is not square");
  /** @type {boolean[][]} */
  const grid = Array.from({ length: span }, () => new Array(span).fill(false));

  const d = /<path [^>]*d="([^"]*)"/.exec(svg);
  assert.ok(d, "the SVG has no path");
  const run = /M(\d+) (\d+)h(\d+)v1h-(\d+)z/g;
  let match;
  let at = 0;
  while ((match = run.exec(d[1])) !== null) {
    assert.equal(match.index, at, `unparsed path data at ${at}: ${d[1].slice(at, at + 30)}`);
    at = run.lastIndex;
    const [x, y, width, same] = match.slice(1).map(Number);
    assert.equal(same, width, "a run does not close on itself");
    for (let i = 0; i < width; i += 1) grid[y][x + i] = true;
  }
  assert.equal(at, d[1].length, "the path has trailing data");
  return grid;
}

/** @param {boolean[][]} grid @param {number} quiet */
function withoutQuietZone(grid, quiet) {
  const size = grid.length - quiet * 2;
  return grid.slice(quiet, quiet + size).map((row) => row.slice(quiet, quiet + size));
}

// --- The link ------------------------------------------------------------------------

test("the pairing link is the one the app answers to", () => {
  assert.equal(pairingUri("ABCDEFGH"), LINK);
  assert.equal(pairingUri("abcd-efgh"), LINK, "case and separators are not part of a code");
  assert.equal(pairingUri(" ABCD EFGH "), LINK);
  assert.equal(pairingUri("ABCD2345"), "phonediary://pair?code=ABCD2345");
});

test("a code that cannot pair produces no link at all", () => {
  // Seven characters, nine characters, and the four glyphs the alphabet exists to avoid.
  // A link built out of any of them scans into "that code is not valid", which is worse
  // than no QR: the parent cannot tell which half of the screen lied.
  for (const bad of ["ABCDEFG", "ABCDEFGHJ", "ABCDEFG0", "ABCDEFGI", "ABCD-EFG0", ""]) {
    assert.equal(pairingUri(bad), null, `${JSON.stringify(bad)} produced a link`);
  }
  assert.equal(pairingUri(null), null);
  assert.equal(pairingUri(undefined), null);

  // The alphabet the app uses, and the four glyphs it leaves out because they are read
  // as other glyphs. Derived from the alphabet rather than listed, so a character moving
  // on the phone cannot leave this test calling it impossible.
  assert.equal(PAIRING_ALPHABET.length, 32);
  assert.equal(PAIRING_CODE_LENGTH, 8, "rpc_create_pairing_code_v1 draws eight characters");
  const impossible = [..."ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"].filter(
    (char) => !PAIRING_ALPHABET.includes(char),
  );
  assert.deepEqual(impossible, ["I", "O", "0", "1"]);
});

test("the code is spelled out the way a person would read it", () => {
  assert.equal(spokenCode("ABCD-EFGH"), "A B C D E F G H");
  assert.equal(spokenCode("abcd efgh"), "A B C D E F G H");
});

// --- The symbol ----------------------------------------------------------------------

test("the pairing link is one symbol, version 3, and the same one every time", () => {
  const first = qrMatrix(LINK);
  assert.equal(first.version, 3, "31 bytes does not fit version 2's 26");
  assert.equal(first.size, 29);
  assert.equal(first.modules.length, 29);
  assert.ok(first.modules.every((row) => row.length === 29));
  assert.equal(qrMatrix(LINK).mask, first.mask, "the mask choice has to be deterministic");
  assert.deepEqual(qrMatrix(LINK).modules, first.modules);
  assert.ok(first.mask >= 0 && first.mask < 8);
});

test("a different code is a different symbol", () => {
  const one = qrMatrix(LINK);
  const other = qrMatrix("phonediary://pair?code=ABCDEFGJ");
  assert.notDeepEqual(one.modules, other.modules, "the code never reached the encoder");
});

test("the smallest symbol that fits is the one used, up to the last one that fits", () => {
  assert.equal(qrMatrix("A").version, 1);
  assert.equal(qrMatrix("HELLO WORLD").version, 1, "alphanumeric packs two characters into 11 bits");
  assert.equal(qrMatrix("x".repeat(26)).version, 2, "26 bytes is exactly version 2's limit");
  assert.equal(qrMatrix("x".repeat(27)).version, 3);
  assert.equal(qrMatrix("x".repeat(42)).version, 3, "42 bytes is exactly version 3's limit");
  assert.equal(qrMatrix("x".repeat(43)).version, 4);
  assert.equal(qrMatrix("x".repeat(62)).version, 4, "62 bytes is version 4's limit at level M");

  // Byte mode's ceilings. Versions 1-9 spend 12 bits on the mode and the count and 8 bits
  // a byte, so a version holds `dataCodewords - 2` bytes; versions 10 and up widen the
  // count to 16 bits, which costs one more byte. Past version 13 the entries are the ones a
  // zero-touch document needs: the square a parent scans is 640-720 bytes, so an encoder
  // that stopped at 331 could not draw one at all.
  for (const [bytes, expected] of [
    [63, 5], [84, 5], [85, 6], [106, 6], [107, 7], [122, 7], [123, 8], [152, 8],
    [153, 9], [180, 9], [181, 10], [213, 10], [214, 11], [251, 11], [252, 12],
    [287, 12], [288, 13], [331, 13],
    [332, 14], [362, 14], [363, 15], [412, 15], [413, 16], [450, 16], [451, 17],
    [504, 17], [505, 18], [560, 18], [561, 19], [624, 19], [625, 20], [666, 20],
    [667, 21], [711, 21], [712, 22], [779, 22], [780, 23], [857, 23], [858, 24],
    [911, 24], [912, 25], [997, 25], [998, 26], [1059, 26], [1060, 27], [1125, 27],
    [1126, 28], [1190, 28], [1191, 29], [1264, 29], [1265, 30], [1370, 30],
  ]) {
    assert.equal(qrMatrix("x".repeat(bytes)).version, expected, `${bytes} bytes`);
  }

  // Refusing is part of the contract: a symbol that silently drops the tail of a link is
  // a QR that scans into the wrong thing.
  assert.throws(() => qrMatrix("x".repeat(1371)), RangeError);
  assert.throws(() => qrMatrix(""), RangeError);
  assert.throws(() => qrMatrix(LINK, { version: 2 }), RangeError, "31 bytes is not a version 2 symbol");
});

test("the geometry matches an encoder written by someone else", () => {
  for (const reference of REFERENCE.cases) {
    const matrix = qrMatrix(reference.text, { version: reference.version, mask: reference.mask });
    const rows = matrix.modules.map((row) => row.map((value) => (value ? "#" : ".")).join(""));
    assert.equal(matrix.size, reference.rows.length, `${reference.why}: wrong size`);
    assert.deepEqual(rows, reference.rows, `${reference.why}: modules differ from the reference`);
  }
});

test("the reference comparison bites", () => {
  // A test that passes when handed any square of the right size is not a test. One
  // flipped module has to fail it.
  const reference = REFERENCE.cases[2];
  const rows = reference.rows.map((row) => [...row]);
  rows[12][12] = rows[12][12] === "#" ? "." : "#";
  const mutated = rows.map((row) => row.join(""));
  assert.notDeepEqual(mutated, reference.rows);
  const honest = qrMatrix(reference.text, { version: reference.version, mask: reference.mask });
  assert.deepEqual(honest.modules[12][12], reference.rows[12][12] === "#", "the module under test is not the one flipped");
});

test("a scanner reading the matrix gets the link back", () => {
  const matrix = qrMatrix(LINK);
  const read = readPayload(matrix.modules, matrix.version);
  assert.equal(read.text, LINK);
  assert.equal(read.mode, "byte", "a lowercase link cannot be alphanumeric mode");
  assert.equal(read.mask, matrix.mask, "the format bits name a different mask than the one applied");
});

test("a scanner reading the alphanumeric case gets that back too", () => {
  const matrix = qrMatrix("HELLO WORLD");
  const read = readPayload(matrix.modules, matrix.version);
  assert.equal(read.text, "HELLO WORLD");
  assert.equal(read.mode, "alphanumeric");
});

test("every symbol version reads back, including the two-block one", () => {
  for (const reference of REFERENCE.cases) {
    const matrix = qrMatrix(reference.text, { version: reference.version, mask: reference.mask });
    const read = readPayload(matrix.modules, matrix.version);
    assert.equal(read.text, reference.text, `version ${reference.version} did not read back`);
  }
});

// --- The SVG -------------------------------------------------------------------------

test("the quiet zone is four modules of white on every side", () => {
  const matrix = qrMatrix(LINK);
  const svg = qrSvg(LINK, { label: "x" });
  const span = matrix.size + QUIET_ZONE * 2;
  assert.match(svg, new RegExp(`viewBox="0 0 ${span} ${span}"`));
  assert.match(svg, new RegExp(`<rect width="${span}" height="${span}" fill="#ffffff"/>`));

  const grid = pathGrid(svg);
  assert.equal(grid.length, span);
  for (let i = 0; i < QUIET_ZONE; i += 1) {
    assert.ok(grid[i].every((value) => !value), `row ${i} of the quiet zone has ink in it`);
    assert.ok(grid[span - 1 - i].every((value) => !value), `row ${span - 1 - i} of the quiet zone has ink in it`);
    assert.ok(grid.every((row) => !row[i] && !row[span - 1 - i]), `column ${i} of the quiet zone has ink in it`);
  }
  assert.deepEqual(withoutQuietZone(grid, QUIET_ZONE), matrix.modules, "the drawing is not the matrix");
});

test("the drawing is faithful for every symbol size", () => {
  for (const text of ["A", "HELLO WORLD", LINK, "x".repeat(62)]) {
    const matrix = qrMatrix(text);
    const grid = withoutQuietZone(pathGrid(qrSvg(text, { label: "x" })), QUIET_ZONE);
    assert.deepEqual(grid, matrix.modules, `the drawing of ${JSON.stringify(text.slice(0, 12))} is not the matrix`);
  }
});

test("the markup is two shapes and a label, and nothing the CSP would drop", () => {
  const svg = qrSvg(LINK, { label: "Pairing QR code" });
  assert.equal((svg.match(/<svg/g) ?? []).length, 1);
  assert.equal((svg.match(/<rect/g) ?? []).length, 1, "the quiet zone is one rectangle");
  assert.equal((svg.match(/<path/g) ?? []).length, 1, "every module is one path");
  assert.match(svg, /^<svg /);
  assert.match(svg, /<\/svg>$/);
  assert.match(svg, /xmlns="http:\/\/www\.w3\.org\/2000\/svg"/);
  assert.match(svg, /role="img"/);
  assert.match(svg, /aria-label="Pairing QR code"/);
  // The same sentence again as SVG's own title: `role="img"` with a `<title>` is how a
  // drawing is named in the format itself, and it is what the portal's offline audit
  // requires of every inline SVG that is not decorative. The aria-label still wins where
  // both are understood, so the square is announced once.
  assert.match(svg, /<title>Pairing QR code<\/title>/);
  assert.match(svg, /shape-rendering="crispEdges"/, "a blurred module boundary is a worse scan");
  assert.doesNotMatch(svg, / style="/, "the CSP drops inline style");
  assert.doesNotMatch(svg, /<script/, "no client script");
  assert.doesNotMatch(svg, /xlink:href|href=/, "nothing is fetched");
  assert.doesNotMatch(svg, /width="10rem"|height="240"/, "the size belongs to the stylesheet");
});

test("a label with punctuation in it is escaped, not injected", () => {
  const svg = qrSvg(LINK, { label: 'Say "cheese" & <smile>' });
  assert.match(svg, /aria-label="Say &quot;cheese&quot; &amp; &lt;smile&gt;"/);
  assert.doesNotMatch(svg, /<smile>/);
});

test("a code that cannot pair renders no QR, rather than one that lies", () => {
  assert.equal(pairingQrSvg("ABCDEFG0"), "");
  assert.equal(pairingQrSvg(""), "");
  const good = pairingQrSvg("ABCD-EFGH");
  assert.match(good, /^<svg /);
  assert.match(good, /role="img"/);
});

// --- The screen ----------------------------------------------------------------------

test("the pairing panel shows the square and the same code as letters", () => {
  const html = pairingPanel({
    csrf: "csrf",
    familyId: "family-1",
    code: "ABCDEFGH",
    expiresAt: new Date(Date.now() + 15 * 60 * 1000).toISOString(),
  });

  assert.match(html, /<svg [^>]*role="img"/, "no QR on the panel");
  assert.match(html, /viewBox="0 0 37 37"/, "the QR is not a version 3 symbol");
  assert.match(html, /class="code">ABCD-EFGH</, "the typed code is gone");
  assert.match(html, /<span class="sr-only">Pairing code: A B C D E F G H\.<\/span>/);
  assert.match(html, /aria-hidden="true"/, "the visual code is read twice without it");
  assert.match(html, /camera at the square/, "the panel does not say what the square is for");
  assert.doesNotMatch(html, / style="/, "the CSP drops inline style");
});

test("a panel with no code offers the button and no square", () => {
  const html = pairingPanel({ csrf: "csrf", familyId: "family-1" });
  assert.match(html, /Get a pairing code/);
  assert.doesNotMatch(html, /<svg/);
});

test("the stylesheet sizes the square and keeps forced colours out of it", () => {
  const rule = /\.pair-qr svg \{[^}]*\}/.exec(CSS);
  assert.ok(rule, "the stylesheet does not size the QR");
  assert.match(rule[0], /width: 10rem/);
  // The square's height follows its own ratio rather than a second 10rem: at 200% type a
  // fixed 10rem width is wider than the phone, so the width is capped by the column and the
  // height has to follow it instead of overflowing (W02-34).
  assert.match(rule[0], /max-width: 100%/);
  assert.match(rule[0], /height: auto/);
  assert.match(rule[0], /aspect-ratio: 1/);
  // Forced colours would paint the quiet zone and the modules the same colour: the one
  // graphic on the portal whose meaning is its exact two colours.
  assert.match(rule[0], /forced-color-adjust: none/);
  assert.match(CSS, /\.pair \{[^}]*flex-wrap: wrap/, "the square and the code cannot wrap on a phone");
});

// --- The panel around the code -------------------------------------------------------

test("the code expires at a machine-readable time, and can be replaced without a reload", () => {
  const expiresAt = new Date(Date.now() + 15 * 60 * 1000).toISOString();
  const html = pairingPanel({ csrf: "csrf", familyId: "family-1", code: "7NTA9PM2", expiresAt, firstPhone: false });

  // A phrase is not a time: a reader that can use a timestamp is given one.
  assert.match(html, new RegExp(`<time datetime="${expiresAt}" title="[^"]+ UTC">in 15 minutes</time>`));
  // The refresh lives in the panel. Once a code is on screen the button that issued it is
  // gone from the page, so replacing a lapsed code meant reloading and hoping the
  // one-time cookie handed the button back.
  assert.match(html, /<form method="post" action="\/f\/family-1\/pairing-code" class="inline">/);
  assert.match(html, /<button type="submit" class="secondary">Get a new code<\/button>/);
  assert.match(html, /Asking again replaces this one/);
});

test("the panel knows whether this is the family's first phone", () => {
  const first = pairingPanel({ csrf: "c", familyId: "f1" });
  assert.match(first, /No phone is reporting to this family yet/);

  // The overview shows this same body inside "Add another phone" while listing a phone
  // directly above it, so the sentence has to be the caller's fact rather than a default.
  const another = pairingPanel({ csrf: "c", familyId: "f1", firstPhone: false });
  assert.doesNotMatch(another, /No phone is reporting to this family yet/);
  assert.match(another, /Each phone needs its own/);

  // A body, not a panel: the page supplies the one frame and the one name.
  for (const html of [first, another]) assert.doesNotMatch(html, /class="panel"/);
});

test("a failure keeps the way to try again", () => {
  const html = pairingPanel({ csrf: "c", familyId: "f1", error: "A code could not be issued just now. Try again." });
  assert.match(html, /class="notice bad" role="alert"/);
  assert.match(html, /Get a pairing code/, "an error that takes the button away is a dead end");
});
