// @ts-check

/**
 * A QR code, encoded here rather than fetched from someone else's image service.
 *
 * A pairing code is the one secret a parent reads off the portal and types into a phone
 * she is holding in one hand. A QR turns that transcription into a photograph, so it has
 * to be *here*: an image fetched from a QR API would hand the code to a third party, need
 * a network round trip to render, and force an `img-src https:` exception into a CSP whose
 * whole point is that nothing leaves the host.
 *
 * So this is ISO/IEC 18004, versions 1-4, error-correction level M — the four smallest
 * symbols, which is every payload up to 62 bytes, which is every pairing link there is
 * (`phonediary://pair?code=XXXXXXXX` is 31). Nothing beyond that is implemented, and
 * [qrMatrix] says so rather than quietly emitting a symbol that will not scan.
 *
 * Level M because this code's enemy is a phone camera at an angle and a screen whose
 * brightness a child has turned down. Level L would fit the link in a smaller symbol, but
 * smaller means denser, and a denser grid is the same damage from the other direction; Q
 * and H buy damage tolerance by taking modules away from the data, for scratches this
 * symbol is never going to collect behind a sheet of glass.
 *
 * The output is one `<path>` with every dark module as a subpath, over one white
 * rectangle. One path rather than one `<rect>` per module: far fewer bytes, no hairline
 * seams between adjacent modules at fractional zoom levels, and exactly two objects for a
 * renderer to composite.
 */

/** The quiet zone, in modules. The standard says four; scanners forgive less, phones do not. */
export const QUIET_ZONE = 4;

/**
 * The characters a pairing code can contain, and the same order the app uses. A code is
 * only ever these; [pairingUri] refuses anything else rather than encoding a link that
 * will be rejected by the phone.
 */
export const PAIRING_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

/** A pairing code is eight characters: see `PairingCode.kt` and `rpc_create_pairing_code_v1`. */
export const PAIRING_CODE_LENGTH = 8;

/**
 * QR alphanumeric mode's own character set (ISO/IEC 18004 table 5). Mode is chosen, not
 * assumed: a link full of lowercase letters has to be byte mode, but a module that only
 * ever emitted byte mode would make the alphanumeric path untested and wrong by the time
 * someone used it.
 */
const ALPHANUMERIC = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ $%*+-./:";

/**
 * Symbol geometry and error-correction layout for version-M symbols 1-4.
 *
 * `blocks` is `[dataCodewords, count]` per group, in the order the standard interleaves
 * them; `ecPerBlock` is the Reed-Solomon length for every block in that version. The
 * totals are checked in the tests against the standard's capacity table, because a
 * transposed digit here produces a symbol that is the right size and does not scan.
 */
const VERSIONS = Object.freeze({
  1: { ecPerBlock: 10, blocks: [[16, 1]], alignment: [] },
  2: { ecPerBlock: 16, blocks: [[28, 1]], alignment: [18] },
  3: { ecPerBlock: 26, blocks: [[44, 1]], alignment: [22] },
  4: { ecPerBlock: 18, blocks: [[32, 2]], alignment: [26] },
});

const MAX_VERSION = 4;

// --- GF(256), as QR defines it: 0x11d, with 2 as the primitive element --------------

const EXP = new Uint8Array(512);
const LOG = new Uint8Array(256);
{
  let x = 1;
  for (let i = 0; i < 255; i += 1) {
    EXP[i] = x;
    LOG[x] = i;
    x <<= 1;
    if (x & 0x100) x ^= 0x11d;
  }
  for (let i = 255; i < 512; i += 1) EXP[i] = EXP[i - 255];
}

/** @param {number} a @param {number} b */
function multiply(a, b) {
  return a === 0 || b === 0 ? 0 : EXP[LOG[a] + LOG[b]];
}

/**
 * The generator polynomial of the given degree: (x - a^0)(x - a^1)…(x - a^(degree-1)).
 * Coefficients highest power first, so `coefficients[0]` is always 1.
 *
 * @param {number} degree
 * @returns {number[]}
 */
function generatorPolynomial(degree) {
  /** @type {number[]} */
  let poly = [1];
  for (let i = 0; i < degree; i += 1) {
    const root = EXP[i];
    /** @type {number[]} */
    const next = new Array(poly.length + 1).fill(0);
    for (let j = 0; j < poly.length; j += 1) {
      next[j] ^= poly[j];
      next[j + 1] ^= multiply(poly[j], root);
    }
    poly = next;
  }
  return poly;
}

/**
 * The Reed-Solomon remainder of `data` divided by `generator` — the error-correction
 * codewords that follow it in the symbol.
 *
 * @param {number[]} data
 * @param {number[]} generator
 * @returns {number[]}
 */
function remainder(data, generator) {
  const degree = generator.length - 1;
  /** @type {number[]} */
  const rest = new Array(degree).fill(0);
  for (const byte of data) {
    const factor = byte ^ /** @type {number} */ (rest[0]);
    rest.shift();
    rest.push(0);
    for (let i = 0; i < degree; i += 1) rest[i] ^= multiply(generator[i + 1], factor);
  }
  return rest;
}

// --- The data stream ----------------------------------------------------------------

/**
 * How many bits a version can hold once its error-correction overhead is taken out.
 *
 * @param {number} version
 */
function capacityBits(version) {
  const spec = VERSIONS[/** @type {1|2|3|4} */ (version)];
  const dataCodewords = spec.blocks.reduce((sum, [len, count]) => sum + len * count, 0);
  return dataCodewords * 8;
}

/**
 * Appends the low `count` bits of `value`, most significant first.
 *
 * @param {number[]} bits
 * @param {number} value
 * @param {number} count
 */
function appendBits(bits, value, count) {
  for (let i = count - 1; i >= 0; i -= 1) bits.push((value >>> i) & 1);
}

/**
 * The data codewords for `text` at `version`, or null when they do not fit.
 *
 * @param {string} text
 * @param {number} version
 * @returns {number[]|null}
 */
function dataCodewords(text, version) {
  const bytes = new TextEncoder().encode(text);
  const alphanumeric = text.length > 0 && [...text].every((char) => ALPHANUMERIC.includes(char));
  // Versions 1-9: byte mode counts bytes in 8 bits, alphanumeric counts characters in 9.
  const countBits = alphanumeric ? 9 : 8;
  const characters = alphanumeric ? [...text] : [...bytes];

  /** @type {number[]} */
  const bits = [];
  appendBits(bits, alphanumeric ? 0b0010 : 0b0100, 4);
  if (characters.length >= 2 ** countBits) return null;
  appendBits(bits, characters.length, countBits);

  if (alphanumeric) {
    const chars = /** @type {string[]} */ (characters);
    for (let i = 0; i < chars.length; i += 2) {
      const first = ALPHANUMERIC.indexOf(chars[i]);
      if (i + 1 < chars.length) {
        appendBits(bits, first * 45 + ALPHANUMERIC.indexOf(chars[i + 1]), 11);
      } else {
        appendBits(bits, first, 6);
      }
    }
  } else {
    for (const byte of /** @type {number[]} */ (characters)) appendBits(bits, byte, 8);
  }

  const capacity = capacityBits(version);
  if (bits.length > capacity) return null;

  // Terminator, then the byte boundary, then the two pad bytes alternating forever. A
  // symbol shorter than its capacity is not a smaller symbol; it is the same symbol with
  // filler, and 0xec/0x11 is the filler the standard names so a decoder can tell.
  appendBits(bits, 0, Math.min(4, capacity - bits.length));
  while (bits.length % 8 !== 0) bits.push(0);
  /** @type {number[]} */
  const codewords = [];
  for (let i = 0; i < bits.length; i += 8) {
    let byte = 0;
    for (let j = 0; j < 8; j += 1) byte = (byte << 1) | bits[i + j];
    codewords.push(byte);
  }
  for (let pad = 0; codewords.length * 8 < capacity; pad += 1) {
    codewords.push(pad % 2 === 0 ? 0xec : 0x11);
  }
  return codewords;
}

/**
 * Splits the data codewords into blocks, appends each block's error correction, and
 * interleaves them the way the standard requires: the first codeword of every block,
 * then the second of every block, and so on, with the shorter blocks' tails last.
 *
 * @param {number} version
 * @param {number[]} data
 * @returns {number[]}
 */
function interleave(version, data) {
  const spec = VERSIONS[/** @type {1|2|3|4} */ (version)];
  const generator = generatorPolynomial(spec.ecPerBlock);

  /** @type {number[][]} */
  const dataBlocks = [];
  /** @type {number[][]} */
  const ecBlocks = [];
  let at = 0;
  for (const [length, count] of spec.blocks) {
    for (let i = 0; i < count; i += 1) {
      const block = data.slice(at, at + length);
      at += length;
      dataBlocks.push(block);
      ecBlocks.push(remainder(block, generator));
    }
  }

  /** @type {number[]} */
  const out = [];
  const longest = Math.max(...dataBlocks.map((block) => block.length));
  for (let i = 0; i < longest; i += 1) {
    for (const block of dataBlocks) {
      if (i < block.length) out.push(block[i]);
    }
  }
  for (let i = 0; i < spec.ecPerBlock; i += 1) {
    for (const block of ecBlocks) out.push(block[i]);
  }
  return out;
}

// --- The symbol ---------------------------------------------------------------------

/**
 * The 15-bit format information for error-correction level M and `mask`: 5 data bits
 * (level, then mask) followed by their BCH(15,5) check, then XORed with the pattern that
 * keeps it from being all zeros.
 *
 * @param {number} mask
 */
function formatInformation(mask) {
  const data = mask; // level M is 0b00, so the five data bits are just the mask
  let rest = data;
  for (let i = 0; i < 10; i += 1) rest = (rest << 1) ^ ((rest >>> 9) * 0x537);
  return ((data << 10) | rest) ^ 0x5412;
}

/**
 * @param {number} mask
 * @param {number} row
 * @param {number} column
 */
function maskApplies(mask, row, column) {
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
 * The four penalty rules of ISO/IEC 18004 §8.8.2, summed. Every mask produces a
 * decodable symbol; this is how the encoder picks the one least likely to confuse a
 * camera: long runs, blocks that look like a finder, and an unbalanced light/dark mix
 * are all things a poor scan starts from.
 *
 * @param {boolean[][]} grid
 */
function penalty(grid) {
  const size = grid.length;
  let score = 0;

  // 1:1:3:1:1 with four light modules on one side is a finder's own signature; the
  // standard penalises both orientations of it.
  const finder = [true, false, true, true, true, false, true, false, false, false, false];
  const reversedFinder = [...finder].reverse();

  /** @param {boolean[]} line */
  function lineScore(line) {
    let sum = 0;
    let run = 1;
    for (let i = 1; i <= line.length; i += 1) {
      if (i < line.length && line[i] === line[i - 1]) {
        run += 1;
        continue;
      }
      if (run >= 5) sum += 3 + (run - 5);
      run = 1;
    }
    for (let i = 0; i + 11 <= line.length; i += 1) {
      const window = line.slice(i, i + 11);
      const same = /** @type {(pattern: boolean[]) => boolean} */ ((pattern) =>
        pattern.every((value, at) => value === window[at]));
      if (same(finder) || same(reversedFinder)) sum += 40;
    }
    return sum;
  }

  for (let i = 0; i < size; i += 1) {
    score += lineScore(grid[i]);
    score += lineScore(grid.map((row) => row[i]));
  }

  for (let row = 0; row < size - 1; row += 1) {
    for (let column = 0; column < size - 1; column += 1) {
      const value = grid[row][column];
      if (value === grid[row][column + 1] && value === grid[row + 1][column] && value === grid[row + 1][column + 1]) {
        score += 3;
      }
    }
  }

  let dark = 0;
  for (const row of grid) for (const value of row) if (value) dark += 1;
  const percent = (dark * 100) / (size * size);
  score += Math.floor(Math.abs(percent - 50) / 5) * 10;
  return score;
}

/**
 * The module grid for `version` and `codewords`, unmasked and without format
 * information: function patterns first, then the data bits zig-zagging up and down the
 * two free columns on the right.
 *
 * @param {number} version
 * @param {number[]} codewords
 * @returns {{ size: number, modules: boolean[][], reserved: boolean[][] }}
 */
function buildGrid(version, codewords) {
  const size = 17 + 4 * version;
  /** @type {boolean[][]} */
  const modules = Array.from({ length: size }, () => new Array(size).fill(false));
  /** @type {boolean[][]} */
  const reserved = Array.from({ length: size }, () => new Array(size).fill(false));

  /**
   * @param {number} row
   * @param {number} column
   * @param {boolean} dark
   */
  function setFunction(row, column, dark) {
    modules[row][column] = dark;
    reserved[row][column] = true;
  }

  /**
   * A finder is a 3-module dark ring, a 1-module light ring and a 3x3 dark core. Its
   * separator is the light ring outside it, which is why the loop runs from -1.
   *
   * @param {number} row
   * @param {number} column
   */
  function finder(row, column) {
    for (let dr = -1; dr <= 7; dr += 1) {
      for (let dc = -1; dc <= 7; dc += 1) {
        const r = row + dr;
        const c = column + dc;
        if (r < 0 || r >= size || c < 0 || c >= size) continue;
        const inside = dr >= 0 && dr <= 6 && dc >= 0 && dc <= 6;
        const edge = dr === 0 || dr === 6 || dc === 0 || dc === 6;
        const core = dr >= 2 && dr <= 4 && dc >= 2 && dc <= 4;
        setFunction(r, c, inside && (edge || core));
      }
    }
  }
  finder(0, 0);
  finder(0, size - 7);
  finder(size - 7, 0);

  // Timing: the alternating row and column between the finders, which is what tells a
  // scanner how big a module is before it has decoded anything.
  for (let i = 8; i < size - 8; i += 1) {
    setFunction(6, i, i % 2 === 0);
    setFunction(i, 6, i % 2 === 0);
  }

  // Alignment: the same 5x5 shape in the middle of the symbol, for versions 2 and up.
  const alignment = VERSIONS[/** @type {1|2|3|4} */ (version)].alignment;
  for (const row of [6, ...alignment]) {
    for (const column of [6, ...alignment]) {
      if (reserved[row][column]) continue; // the three finder corners have no alignment
      for (let dr = -2; dr <= 2; dr += 1) {
        for (let dc = -2; dc <= 2; dc += 1) {
          setFunction(row + dr, column + dc, Math.max(Math.abs(dr), Math.abs(dc)) !== 1);
        }
      }
    }
  }

  // Format information lives in two copies, so a symbol with a thumb over one of them
  // still scans. Reserved here, written once the mask is chosen.
  /** @type {[number, number][]} */
  const formatCells = [];
  for (let i = 0; i <= 5; i += 1) formatCells.push([i, 8]);
  formatCells.push([7, 8], [8, 8], [8, 7]);
  for (let i = 9; i < 15; i += 1) formatCells.push([8, 14 - i]);
  for (let i = 0; i < 8; i += 1) formatCells.push([8, size - 1 - i]);
  for (let i = 8; i < 15; i += 1) formatCells.push([size - 15 + i, 8]);
  formatCells.push([size - 8, 8]); // the dark module, always set
  for (const [row, column] of formatCells) reserved[row][column] = true;

  // Data: two columns at a time, from the bottom right, alternating upwards and
  // downwards, skipping the vertical timing column entirely.
  let bit = 0;
  let upward = true;
  for (let right = size - 1; right >= 1; right -= 2) {
    if (right === 6) right = 5;
    for (let step = 0; step < size; step += 1) {
      const row = upward ? size - 1 - step : step;
      for (let column = right; column > right - 2; column -= 1) {
        if (reserved[row][column]) continue;
        modules[row][column] = bit < codewords.length * 8
          ? ((codewords[bit >> 3] >>> (7 - (bit & 7))) & 1) === 1
          : false; // remainder bits pad a version whose capacity is not a multiple of 8
        bit += 1;
      }
    }
    upward = !upward;
  }

  return { size, modules, reserved };
}

/**
 * Writes the format information for `mask` into a copy of the grid.
 *
 * @param {boolean[][]} modules
 * @param {number} mask
 */
function withFormat(modules, mask) {
  const size = modules.length;
  const bits = formatInformation(mask);
  /** @param {number} row @param {number} column @param {number} index */
  const write = (row, column, index) => {
    modules[row][column] = ((bits >>> index) & 1) === 1;
  };

  for (let i = 0; i <= 5; i += 1) write(i, 8, i);
  write(7, 8, 6);
  write(8, 8, 7);
  write(8, 7, 8);
  for (let i = 9; i < 15; i += 1) write(8, 14 - i, i);

  for (let i = 0; i < 8; i += 1) write(8, size - 1 - i, i);
  for (let i = 8; i < 15; i += 1) write(size - 15 + i, 8, i);
  modules[size - 8][8] = true;
}

/**
 * A copy of the grid with `mask` applied and its format information written.
 *
 * @param {{ size: number, modules: boolean[][], reserved: boolean[][] }} base
 * @param {number} mask
 * @returns {boolean[][]}
 */
function maskedGrid(base, mask) {
  const grid = base.modules.map((row) => [...row]);
  for (let row = 0; row < base.size; row += 1) {
    for (let column = 0; column < base.size; column += 1) {
      if (!base.reserved[row][column] && maskApplies(mask, row, column)) {
        grid[row][column] = !grid[row][column];
      }
    }
  }
  withFormat(grid, mask);
  return grid;
}

/**
 * Encode `text` as a QR symbol.
 *
 * `version` is chosen as the smallest symbol that holds the text, unless a caller names
 * one (the tests do, to pin the geometry). `mask` is chosen by penalty score unless a
 * caller names one. Both are returned, so a caller can assert on them and a decoder can
 * read the symbol back.
 *
 * @param {string} text
 * @param {{ version?: number, mask?: number }} [options]
 * @returns {{ version: number, mask: number, size: number, modules: boolean[][], penalty: number }}
 * @throws {RangeError} when the text does not fit a version 1-4 symbol at level M
 */
export function qrMatrix(text, options = {}) {
  if (typeof text !== "string" || text.length === 0) {
    throw new RangeError("a QR symbol needs something to say");
  }
  if (options.version !== undefined && (options.version < 1 || options.version > MAX_VERSION)) {
    throw new RangeError(`this encoder knows versions 1-${MAX_VERSION}, not ${options.version}`);
  }

  let version = options.version ?? 0;
  /** @type {number[]|null} */
  let data = null;
  if (version) {
    data = dataCodewords(text, version);
    if (!data) throw new RangeError(`"${text}" does not fit a version ${version} symbol at level M`);
  } else {
    for (let candidate = 1; candidate <= MAX_VERSION; candidate += 1) {
      data = dataCodewords(text, candidate);
      if (data) {
        version = candidate;
        break;
      }
    }
    if (!data) {
      throw new RangeError(
        `"${text}" is too long for a version 1-4 QR symbol at level M (62 bytes at version 4)`,
      );
    }
  }

  const codewords = interleave(version, /** @type {number[]} */ (data));
  const base = buildGrid(version, codewords);

  if (options.mask !== undefined) {
    const grid = maskedGrid(base, options.mask);
    return { version, mask: options.mask, size: base.size, modules: grid, penalty: penalty(grid) };
  }

  // No mask named: encode eight times and keep the square that scored best. Every one of
  // them decodes; this is about which one a camera is least likely to misread, and the
  // score is taken with the format bits already drawn because they are part of the
  // symbol §8.8.2 asks about.
  let mask = 0;
  let bestScore = Infinity;
  /** @type {boolean[][]} */
  let best = [];
  for (let candidate = 0; candidate < 8; candidate += 1) {
    const grid = maskedGrid(base, candidate);
    const score = penalty(grid);
    if (score < bestScore) {
      bestScore = score;
      best = grid;
      mask = candidate;
    }
  }

  return { version, mask, size: base.size, modules: best, penalty: bestScore };
}

// --- The two things this module is for -----------------------------------------------

/**
 * The link the app opens: `phonediary://pair?code=XXXXXXXX`.
 *
 * The code is normalised the way `PairingCode.normalize` does it — case, spaces and
 * dashes fall away — because a code pasted from a page that grouped it `ABCD-EFGH` is
 * the same code. It returns null rather than a link the phone will refuse when the
 * result is not eight characters of the alphabet: a QR that scans into "invalid code"
 * is worse than no QR, because the parent has no way to tell which half lied.
 *
 * @param {unknown} code
 * @returns {string|null}
 */
export function pairingUri(code) {
  const normalised = String(code ?? "").toUpperCase().replace(/[^A-Z0-9]/g, "");
  if (normalised.length !== PAIRING_CODE_LENGTH) return null;
  if (![...normalised].every((char) => PAIRING_ALPHABET.includes(char))) return null;
  return `phonediary://pair?code=${normalised}`;
}

/**
 * `A B C D E F G H`, the way a person would read a code down a phone line.
 *
 * @param {string} code
 * @returns {string}
 */
export function spokenCode(code) {
  return String(code ?? "").toUpperCase().replace(/[^A-Z0-9]/g, "").split("").join(" ");
}

/**
 * @param {string} value
 * @returns {string}
 */
function escapeAttr(value) {
  return String(value)
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;");
}

/**
 * The symbol as one inline `<svg>`: a white quiet zone, then every dark module as a
 * subpath of a single `<path>`.
 *
 * `shape-rendering="crispEdges"` is not decoration. A QR is a grid of squares, and a
 * renderer with anti-aliasing on will average the two colours across every module
 * boundary, which is exactly the blur a camera's binariser has to undo. The quiet zone
 * is a real `<rect>` rather than padding in the stylesheet so it survives a dark theme,
 * a print stylesheet and a screenshot: the white square around the code is part of the
 * code.
 *
 * The SVG is sized by CSS (`.pair-qr svg`), not by width/height attributes, so it stays
 * sharp at any zoom and prints at the page's own scale.
 *
 * @param {string} text
 * @param {{ label?: string }} [options] `label` is what a screen reader hears instead of
 *   the squares, so a caller should say what the code is *for*, not that it is a QR code.
 * @returns {string}
 */
export function qrSvg(text, options = {}) {
  const { size, modules } = qrMatrix(text);
  const span = size + QUIET_ZONE * 2;
  /** @type {string[]} */
  const runs = [];
  for (let row = 0; row < size; row += 1) {
    let column = 0;
    while (column < size) {
      if (!modules[row][column]) {
        column += 1;
        continue;
      }
      const start = column;
      while (column < size && modules[row][column]) column += 1;
      const width = column - start;
      runs.push(`M${start + QUIET_ZONE} ${row + QUIET_ZONE}h${width}v1h-${width}z`);
    }
  }

  const label = escapeAttr(options.label ?? "QR code");
  // `role="img"` with a `<title>` is the drawing's name in SVG's own terms, and the
  // `aria-label` beside it is the same sentence stated in ARIA — the attribute wins where
  // both are supported, so the square is announced once, as what it is for. The `<title>`
  // is also what makes the symbol a named image to a consumer that reads markup rather
  // than the accessibility tree (the portal's offline audit is one).
  return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${span} ${span}" role="img" aria-label="${label}" shape-rendering="crispEdges"><title>${label}</title><rect width="${span}" height="${span}" fill="#ffffff"/><path fill="#000000" d="${runs.join("")}"/></svg>`;
}

/**
 * The pairing QR for `code`, or "" when the code cannot be turned into a link. The
 * caller keeps its typed instructions either way, so "" degrades to the screen that
 * existed before this module did.
 *
 * @param {unknown} code
 * @param {{ label?: string }} [options]
 * @returns {string}
 */
export function pairingQrSvg(code, options = {}) {
  const uri = pairingUri(code);
  if (!uri) return "";
  return qrSvg(uri, {
    label: options.label ?? "Pairing QR code: the same code as the letters beside it, as a link the Phone Diary app can scan.",
  });
}
