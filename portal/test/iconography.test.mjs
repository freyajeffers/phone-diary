import assert from "node:assert/strict";
import { readFileSync, existsSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

import {
  BADGE_SHAPES,
  ICONS,
  ICON_NAMES,
  ICON_STROKE_WIDTH,
  ICON_VIEWBOX,
  iconSvg,
} from "../src/lib/icons.js";
import {
  ILLUSTRATIONS,
  ILLUSTRATION_NAMES,
  ILLUSTRATION_ROLES,
  ILLUSTRATION_VIEWBOX,
  illustrationSvg,
} from "../src/lib/illustrations.js";
import { THEME_TOKENS } from "../src/views.js";
import { assets, drawableDir, ICON_MASK_COLOR } from "../../tools/gen-icon-assets.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const root = resolve(here, "..", "..");

// The Android side is six modules, so a resource is found by asking each one whether it
// holds the file — and, where two modules could hold a `colors.xml`, by asking which one
// holds the value being compared. The order is the module graph, deepest first: the first
// hit is the module the application actually compiles.
const modules = ["core-security", "core-data", "core-ui", "feature-guard", "feature-admin", "app"];

function moduleFile(relative, { containing } = {}) {
  for (const module of modules) {
    const path = join(root, "android", module, "src", "main", relative);
    if (!existsSync(path)) continue;
    if (containing && !readFileSync(path, "utf8").includes(containing)) continue;
    return path;
  }
  throw new Error(`no module holds src/main/${relative}${containing ? ` containing ${containing}` : ""}`);
}

const drawable = drawableDir;

// ---------------------------------------------------------------------------
// A path is a shape, not a picture: the sixteen icons and five illustrations are
// drawn with <path> and nothing else, so one drawing can become an inline SVG and an
// Android VectorDrawable without a translation step that could differ.
// ---------------------------------------------------------------------------

const ARITY = { M: 2, L: 2, H: 1, V: 1, C: 6, S: 4, Q: 4, T: 2, A: 7, Z: 0 };

/**
 * Walk an SVG path's command stream and fail on anything a renderer would reject.
 *
 * This is deliberately a real parser rather than a `startsWith("M")` smoke test: the
 * failure this guards against is a hand-edited coordinate that leaves a command one
 * argument short, which renders as a truncated shape on one surface and an exception
 * on the other. Arcs get their flags checked as flags — a rotation of `0.5` parses as a
 * number and is not a boolean.
 *
 * @param {string} d
 * @returns {{ commands: string[], numbers: number[] }}
 */
function parsePathData(d) {
  assert.equal(typeof d, "string");
  assert.ok(d.trim().length > 0, "empty path");
  const tokens = [...d.matchAll(/([MmLlHhVvCcSsQqTtAaZz])|(-?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?)/g)];
  // The tokens must consume the whole string; a stray letter or a lone "." is a typo.
  const rebuilt = tokens.map((token) => token[0]).join(" ").replace(/\s+/g, " ");
  const spaced = d
    .replace(/([MmLlHhVvCcSsQqTtAaZz])/g, " $1 ")
    .replace(/,/g, " ")
    .trim()
    .replace(/\s+/g, " ");
  assert.equal(rebuilt, spaced, `path has a token that is neither a command nor a number: ${d}`);

  let index = 0;
  /** @type {string[]} */
  const commands = [];
  /** @type {number[]} */
  const numbers = [];
  let first = true;
  while (index < tokens.length) {
    const token = tokens[index];
    const letter = token[1];
    assert.ok(letter, `path starts mid-command: ${d}`);
    const upper = letter.toUpperCase();
    assert.ok(upper in ARITY, `unknown path command ${letter}`);
    if (first) {
      assert.ok(upper === "M", `a path must start with M or m, not ${letter}: ${d}`);
      first = false;
    }
    commands.push(letter);
    index += 1;
    let consumed = 0;
    while (index < tokens.length && !tokens[index][1]) {
      index += 1;
      consumed += 1;
    }
    const arity = ARITY[upper];
    if (arity === 0) {
      // Z takes nothing; a repeat of Z is legal but this repository never writes one.
      assert.equal(consumed, 0, `Z takes no arguments: ${d}`);
      continue;
    }
    assert.ok(consumed > 0, `${letter} has no arguments: ${d}`);
    assert.equal(consumed % arity, 0, `${letter} takes ${arity} arguments, saw ${consumed}: ${d}`);
    if (upper === "A") {
      const args = tokens.slice(index - consumed, index).map((t) => Number(t[2]));
      for (let arc = 0; arc < args.length; arc += 7) {
        assert.ok([0, 1].includes(args[arc + 3]), `arc sweep flag must be 0 or 1: ${d}`);
        assert.ok([0, 1].includes(args[arc + 4]), `arc large-arc flag must be 0 or 1: ${d}`);
        assert.ok(args[arc + 2] >= 0, `arc rotation must not be negative: ${d}`);
      }
    }
  }
  for (let at = 1; at < tokens.length; at += 1) {
    if (!tokens[at][1]) numbers.push(Number(tokens[at][2]));
  }
  return { commands, numbers };
}

/** Every number in a path, including the one on the leading M token. @param {string} d */
function coordinates(d) {
  const { numbers } = parsePathData(d);
  const lead = Number(d.match(/^M\s*(-?[\d.]+)\s+(-?[\d.]+)/)?.slice(1, 3).join(" ").split(" ").join(" "));
  return Number.isFinite(lead) ? [lead, ...numbers] : numbers;
}

test("there are exactly sixteen icons, each with a title, and their ids are unique", () => {
  assert.equal(ICON_NAMES.length, 16, `expected 16 icons, saw ${ICON_NAMES.length}`);
  assert.equal(new Set(ICON_NAMES).size, 16);
  for (const name of ICON_NAMES) {
    const icon = ICONS[name];
    assert.match(name, /^[a-z][a-z-]*$/, `icon id ${name} is markup-safe`);
    assert.ok(icon.title.length > 0, `${name} has an accessible title`);
    assert.ok(icon.paths.length > 0, `${name} has at least one path`);
  }
});

test("every icon is pure path data on a 24 grid, stroked at 1.75 with round ends", () => {
  for (const name of ICON_NAMES) {
    const svg = iconSvg(name);
    assert.match(svg, /viewBox="0 0 24 24"/, `${name} is drawn on the 24 grid`);
    assert.match(svg, /stroke-width="1\.75"/, `${name} uses the shared stroke`);
    assert.match(svg, /stroke-linecap="round"/, `${name} has round caps`);
    assert.match(svg, /stroke-linejoin="round"/, `${name} has round joins`);
    assert.match(svg, /stroke="currentColor"/, `${name} is tintable`);
    assert.match(svg, /aria-hidden="true"/, `${name} is decorative beside a word`);
    // The only element is <path>: no <circle>, <rect>, <polygon>, <text> or <image>,
    // because a VectorDrawable can only carry a path without a translation step.
    const elements = [...svg.matchAll(/<([a-zA-Z]+)[\s>]/g)].map((m) => m[1].toLowerCase());
    assert.deepEqual(
      elements.filter((tag) => tag !== "svg"),
      ICONS[name].paths.map(() => "path"),
      `${name} contains only paths`,
    );
    for (const d of ICONS[name].paths) {
      parsePathData(d);
      const inside = coordinates(d).every((value) => value >= 0 && value <= ICON_VIEWBOX);
      assert.ok(inside, `${name} stays inside the 24 grid: ${d}`);
    }
  }
});

test("an icon carries no colour and no external reference", () => {
  for (const name of ICON_NAMES) {
    const svg = iconSvg(name);
    assert.doesNotMatch(svg, /fill="#|stroke="#[0-9a-fA-F]/, `${name} does not bake a colour in`);
    assert.doesNotMatch(svg, /<image|<use|href=|<text/, `${name} references nothing outside itself`);
    assert.doesNotMatch(svg, /@font|font-family/, `${name} is not a glyph from a font`);
  }
});

test("the five illustrations declare only the five artwork roles", () => {
  assert.equal(ILLUSTRATION_NAMES.length, 5, `expected 5 illustrations, saw ${ILLUSTRATION_NAMES.length}`);
  for (const name of ILLUSTRATION_NAMES) {
    const art = ILLUSTRATIONS[name];
    assert.ok(art.paths.length >= 3, `${name} is a drawing, not a placeholder`);
    for (const path of art.paths) {
      assert.ok(path.fill || path.stroke, `${name} has a path with neither fill nor stroke`);
      for (const role of [path.fill, path.stroke].filter(Boolean)) {
        assert.ok(ILLUSTRATION_ROLES.includes(role), `${name} names an unknown role ${role}`);
      }
      parsePathData(path.d);
      const inBounds = coordinates(path.d).every(
        (value) => value >= 0 && value <= Math.max(ILLUSTRATION_VIEWBOX.width, ILLUSTRATION_VIEWBOX.height),
      );
      assert.ok(inBounds, `${name} stays inside its viewBox: ${path.d}`);
    }
  }
});

test("an illustration is decorative by default and titled only on request", () => {
  for (const name of ILLUSTRATION_NAMES) {
    const decorative = illustrationSvg(name);
    assert.match(decorative, /aria-hidden="true"/, `${name} is decorative beside its sentence`);
    assert.doesNotMatch(decorative, /<title>/, `${name} has no duplicate accessible name`);
    const labelled = illustrationSvg(name, { title: ILLUSTRATIONS[name].title });
    assert.match(labelled, /role="img"/);
    assert.match(labelled, new RegExp(`<title>${ILLUSTRATIONS[name].title}</title>`));
  }
});

// ---------------------------------------------------------------------------
// The Android assets are generated from these tables, so they cannot be a second
// drawing with the same name. `--check` in the generator is the same comparison; this
// runs it in-process so a stale asset fails the suite rather than a manual step.
// ---------------------------------------------------------------------------

test("every Android vector asset matches the drawing it was generated from", () => {
  const files = assets();
  assert.equal(files.size, 21, "16 icons and 5 illustrations");
  for (const [path, expected] of files) {
    assert.ok(existsSync(path), `${path} is missing — run node tools/gen-icon-assets.mjs`);
    assert.equal(readFileSync(path, "utf8"), expected, `${path} has drifted from portal/src/lib`);
  }
});

test("the generated vectors are well-formed XML with the drawing's own geometry", () => {
  for (const [path, xml] of assets()) {
    // A shallow but real well-formedness check: every open tag is closed, in order.
    // The files are generated, so a failure here is a bug in the generator rather than
    // a typo in a hand-edited asset — which is exactly when it should fail loudly.
    const stack = [];
    for (const match of xml.matchAll(/<(\/?)([a-zA-Z][\w:-]*)([^>]*?)(\/?)>/g)) {
      const [, closing, tag, , selfClosing] = match;
      if (closing === "/") {
        assert.equal(stack.pop(), tag, `${path} closes ${tag} out of order`);
      } else if (!selfClosing) {
        stack.push(tag);
      }
    }
    assert.deepEqual(stack, [], `${path} leaves a tag open`);
    assert.match(xml, /^<\?xml version="1\.0" encoding="utf-8"\?>/);
    assert.match(xml, /<vector xmlns:android="http:\/\/schemas\.android\.com\/apk\/res\/android"/);
    const offSite = [...xml.matchAll(/https?:\/\/[^\s"'<>]+/g)]
      .map(([url]) => url)
      .filter(
        (url) =>
          !url.startsWith("http://schemas.android.com/") &&
          !url.startsWith("https://schemas.android.com/"),
      );
    assert.deepEqual(offSite, [], `${path} references the network`);
    assert.doesNotMatch(xml, /<group|<clip-path|<gradient/, `${path} is a flat path drawing`);
  }
});

test("every icon drawable is a tintable mask on the 24 grid at the shared stroke", () => {
  for (const name of ICON_NAMES) {
    const xml = readFileSync(join(drawable, `ic_pd_${name}.xml`), "utf8");
    assert.match(xml, /android:width="24dp"/);
    assert.match(xml, /android:height="24dp"/);
    assert.match(xml, /android:viewportWidth="24"/);
    assert.match(xml, /android:viewportHeight="24"/);
    assert.match(xml, new RegExp(`android:strokeWidth="${ICON_STROKE_WIDTH}"`));
    assert.match(xml, /android:strokeLineCap="round"/);
    assert.equal((xml.match(/android:strokeColor="#FFFFFFFF"/g) ?? []).length, ICONS[name].paths.length);
    assert.equal(ICON_MASK_COLOR, "#FFFFFFFF", "the mask is the placeholder every consumer tints");
    // No design colour and no theme attribute: the icon is one ink the caller chooses.
    assert.doesNotMatch(xml, /@color\//);
    assert.doesNotMatch(xml, /\?attr\//);
  }
});

test("every illustration drawable names only the five pd_ill resources", () => {
  const allowed = new Set(ILLUSTRATION_ROLES.map((role) => `@color/pd_ill_${role.replace(/-/g, "_")}`));
  for (const name of ILLUSTRATION_NAMES) {
    const xml = readFileSync(join(drawable, `ill_pd_${name}.xml`), "utf8");
    assert.match(xml, /android:viewportWidth="160"/);
    assert.match(xml, /android:viewportHeight="120"/);
    for (const match of xml.matchAll(/android:(?:fill|stroke)Color="([^"]+)"/g)) {
      const value = match[1];
      if (value === "@android:color/transparent") continue;
      assert.ok(allowed.has(value), `${name} uses ${value}, which is not an artwork role`);
    }
  }
});

test("the one artwork colour both surfaces spell out is the same value", () => {
  // Four of the five artwork roles are each surface's own semantic colour — the
  // portal's accent and tertiarySoft, Android's primary and tertiaryContainer — and
  // those were never byte-identical between the two palettes (a browser and a phone
  // do not share a rendering pipeline). `parchmentDeep` is the one value that is not a
  // semantic role anywhere, so it is the one that must not drift: it is the second
  // warm step a drawing's shadows use, and two different browns would make the same
  // illustration look like two drawings. The Kotlin IllustrationRolesTest checks the
  // rest against PhoneDiaryPalette.
  const light = readFileSync(moduleFile("res/values/colors.xml", { containing: "pd_ill_parchment_deep" }), "utf8");
  const night = readFileSync(moduleFile("res/values-night/colors.xml", { containing: "pd_ill_parchment_deep" }), "utf8");
  const colorOf = (xml, name) => xml.match(new RegExp(`<color name="${name}">(#[0-9A-Fa-f]{6})</color>`))?.[1];
  assert.equal(colorOf(light, "pd_ill_parchment_deep")?.toLowerCase(), THEME_TOKENS.light.parchmentDeep);
  assert.equal(colorOf(night, "pd_ill_parchment_deep")?.toLowerCase(), THEME_TOKENS.dark.parchmentDeep);
  assert.equal(THEME_TOKENS.light.parchmentDeep, "#e4cfa8");
  assert.equal(THEME_TOKENS.dark.parchmentDeep, "#4c4231");
});

test("the badge shapes are five distinct silhouettes, not five colours", () => {
  assert.equal(Object.keys(BADGE_SHAPES).length, 5);
  const paths = Object.values(BADGE_SHAPES).map((shape) => shape.d);
  assert.equal(new Set(paths).size, 5, "no two shapes may share a path");
  for (const [name, shape] of Object.entries(BADGE_SHAPES)) {
    assert.ok(shape.title.length > 0, `${name} has a title`);
    parsePathData(shape.d);
    const inside = coordinates(shape.d).every((value) => value >= 0 && value <= 12);
    assert.ok(inside, `${name} stays inside the 12 grid`);
  }
  // A circle and a square differ in vertex count; a triangle and a diamond differ in
  // their corner positions. Counting commands is enough to prove the vocabulary is
  // geometric rather than a tint with a shape name on top.
  const commandCounts = Object.values(BADGE_SHAPES).map((shape) => parsePathData(shape.d).commands.length);
  assert.ok(new Set(commandCounts).size >= 3, `shapes are built differently: ${commandCounts}`);
});

test("the repository carries no icon font or external icon library", () => {
  for (const module of modules) {
    const gradle = readFileSync(join(root, "android", module, "build.gradle.kts"), "utf8");
    assert.doesNotMatch(gradle, /material-icons|materialicons|fontawesome|icomoon/i, `${module} imports an icon set`);
    assert.doesNotMatch(gradle, /compose\.material\.icons/, `${module} imports an icon set`);
  }
  const views = readFileSync(join(root, "portal", "src", "views.js"), "utf8");
  assert.doesNotMatch(views, /https?:\/\/[^"'`\s]*\.(svg|woff2?|ttf)/i, "no remote icon or font URL");
  for (const name of ICON_NAMES) {
    assert.ok(existsSync(join(drawable, `ic_pd_${name}.xml`)), `${name} exists as a drawable`);
  }
});
