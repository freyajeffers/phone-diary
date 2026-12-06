// @ts-check
// The one drawing of every icon Phone Diary uses.
//
// Sixteen icons on a 24x24 grid, drawn as pure paths: no <circle>, no <rect>, no
// <polygon>, no font glyph and no external sprite. A path is the only shape an
// Android VectorDrawable and an inline SVG can both carry without a translation
// step, so `tools/gen-icon-assets.mjs` can write the `ic_pd_*.xml` files straight
// from this table and a test can prove the two never drift.
//
// The stroke is 1.75 in both places, with round caps and round joins, and every
// coordinate sits inside a 3..21 envelope so the optical weight of a row of icons
// matches. Colour is never in the path data: the portal tints with `currentColor`
// and Android tints with `Icon(painterResource(...), tint = ...)`, which is what
// lets one drawing serve five themes.

/** The coordinate space every icon is drawn in. */
export const ICON_VIEWBOX = 24;

/**
 * The stroke width, in the 24-unit grid.
 *
 * 1.75 rather than 1.5 or 2: at 24dp a 1.5 stroke thins out on a 3x screen and a
 * 2 stroke closes the counters of the densest glyph (the key's bow, the hourglass'
 * waist), and both failures are measured in this file's test.
 */
export const ICON_STROKE_WIDTH = 1.75;

/** @param {number} value */
function n(value) {
  const rounded = Math.round(value * 100) / 100;
  return String(rounded);
}

/**
 * A circle as a path, so "pure path" is true rather than aspirational.
 *
 * @param {number} cx @param {number} cy @param {number} r
 * @returns {string}
 */
export function circlePath(cx, cy, r) {
  const left = n(cx - r);
  const right = n(cx + r);
  const radius = n(r);
  return `M${left} ${n(cy)}A${radius} ${radius} 0 1 1 ${right} ${n(cy)}A${radius} ${radius} 0 1 1 ${left} ${n(cy)}Z`;
}

/**
 * A rounded rectangle as a path.
 *
 * @param {number} x @param {number} y @param {number} w @param {number} h @param {number} r
 * @returns {string}
 */
export function roundedRectPath(x, y, w, h, r) {
  const radius = Math.min(r, w / 2, h / 2);
  const x2 = n(x + w);
  const y2 = n(y + h);
  const rr = n(radius);
  return (
    `M${n(x + radius)} ${n(y)}H${n(x + w - radius)}A${rr} ${rr} 0 0 1 ${x2} ${n(y + radius)}` +
    `V${n(y + h - radius)}A${rr} ${rr} 0 0 1 ${n(x + w - radius)} ${y2}` +
    `H${n(x + radius)}A${rr} ${rr} 0 0 1 ${n(x)} ${n(y + h - radius)}` +
    `V${n(y + radius)}A${rr} ${rr} 0 0 1 ${n(x + radius)} ${n(y)}Z`
  );
}

/**
 * A hollow circle: two subpaths wound in the same direction, filled even-odd.
 *
 * @param {number} cx @param {number} cy @param {number} outer @param {number} inner
 * @returns {string}
 */
export function ringPath(cx, cy, outer, inner) {
  return `${circlePath(cx, cy, outer)}${circlePath(cx, cy, inner)}`;
}

/**
 * Every icon, keyed by the name the markup and the drawable both use.
 *
 * `title` is the accessible name an icon carries when it stands alone (an icon
 * button, an illustration's caption). Beside a word, `iconSvg` renders it
 * `aria-hidden`: a screen reader hearing "in force" twice is a stutter, and the
 * badge's text is the thing that was already true.
 *
 * @type {Readonly<Record<string, { title: string, paths: readonly string[] }>>}
 */
export const ICONS = Object.freeze({
  /** A handset: the child's phone, wherever a device is named. */
  phone: Object.freeze({
    title: "Phone",
    paths: Object.freeze([
      "M7.5 3.75H16.5A2.25 2.25 0 0 1 18.75 6V18A2.25 2.25 0 0 1 16.5 20.25H7.5A2.25 2.25 0 0 1 5.25 18V6A2.25 2.25 0 0 1 7.5 3.75Z",
      "M10.75 17.25H13.25",
    ]),
  }),
  /** A clock face: a duration, a limit, the passage of time. */
  clock: Object.freeze({
    title: "Clock",
    paths: Object.freeze([
      "M12 3.25A8.75 8.75 0 1 1 11.99 3.25Z",
      "M12 7.25V12L15.25 13.9",
    ]),
  }),
  /** A crescent: bedtime, the hours when nothing is watched. */
  moon: Object.freeze({
    title: "Night",
    paths: Object.freeze([
      "M20 14.5A8.5 8.5 0 1 1 9.5 4A6.75 6.75 0 0 0 20 14.5Z",
    ]),
  }),
  /** Two bars: limits paused, enforcement suspended. */
  pause: Object.freeze({
    title: "Paused",
    paths: Object.freeze(["M9.5 5.5V18.5", "M14.5 5.5V18.5"]),
  }),
  /** A padlock: a blocked app, a thing that is closed. */
  lock: Object.freeze({
    title: "Blocked",
    paths: Object.freeze([
      "M6.5 10.75H17.5A1.75 1.75 0 0 1 19.25 12.5V19A1.75 1.75 0 0 1 17.5 20.75H6.5A1.75 1.75 0 0 1 4.75 19V12.5A1.75 1.75 0 0 1 6.5 10.75Z",
      "M8.25 10.75V8A3.75 3.75 0 0 1 15.75 8V10.75",
    ]),
  }),
  /** A shield: the guard standing, a device that is managed. */
  shield: Object.freeze({
    title: "Protected",
    paths: Object.freeze([
      "M12 3.25L19 6V11.6C19 15.8 16.2 19.2 12 20.75C7.8 19.2 5 15.8 5 11.6V6L12 3.25Z",
      "M8.9 11.9L11.1 14.1L15.1 9.9",
    ]),
  }),
  /** A tick: in force, available, done. */
  check: Object.freeze({
    title: "Done",
    paths: Object.freeze(["M5 12.5L9.4 16.9L19 7.2"]),
  }),
  /** A triangle with a bang: something needs attention but is not broken. */
  alert: Object.freeze({
    title: "Attention",
    paths: Object.freeze([
      "M12 4.2L21 19.4H3L12 4.2Z",
      "M12 9.6V14.2",
      // A0.55 circle rather than a zero-length line: a round cap on a zero-length
      // segment is a dot in a browser and *nothing* in an Android vector, so the
      // mark would have existed on one surface and not the other.
      circlePath(12, 16.9, 0.55),
    ]),
  }),
  /** A cross: refused, removed, not in force. */
  cross: Object.freeze({
    title: "Not in force",
    paths: Object.freeze(["M6.5 6.5L17.5 17.5", "M17.5 6.5L6.5 17.5"]),
  }),
  /** A magnifier: search the diary. */
  search: Object.freeze({
    title: "Search",
    paths: Object.freeze([
      "M10.75 4.25A6.5 6.5 0 1 1 10.74 4.25Z",
      "M15.4 15.4L20 20",
    ]),
  }),
  /** Two arrows around a gap: check in, sync, refresh. */
  refresh: Object.freeze({
    title: "Check in",
    paths: Object.freeze([
      "M4.75 12A7.25 7.25 0 0 1 17.15 6.9",
      "M17.9 3.6V7.5H14",
      "M19.25 12A7.25 7.25 0 0 1 6.85 17.1",
      "M6.1 20.4V16.5H10",
    ]),
  }),
  /** A box with an arrow going in: a backup leaving the phone. */
  backup: Object.freeze({
    title: "Backup",
    paths: Object.freeze([
      "M3.75 7.5H20.25V10.5H3.75Z",
      "M5.25 10.5V18.75A1.5 1.5 0 0 0 6.75 20.25H17.25A1.5 1.5 0 0 0 18.75 18.75V10.5",
      "M12 8V14",
      "M9.4 11.4L12 14L14.6 11.4",
    ]),
  }),
  /** A box with an arrow coming out: a backup put back. */
  restore: Object.freeze({
    title: "Restore",
    paths: Object.freeze([
      "M4.75 10.5V18A1.5 1.5 0 0 0 6.25 19.5H17.75A1.5 1.5 0 0 0 19.25 18V10.5",
      "M3.75 10.5H20.25",
      "M12 15.25V4.2",
      "M8.6 7.6L12 4.2L15.4 7.6",
    ]),
  }),
  /** A key: a passkey, a browser session, a way back in. */
  key: Object.freeze({
    title: "Key",
    paths: Object.freeze([
      "M11.25 12A3.5 3.5 0 1 1 7.75 8.5A3.5 3.5 0 0 1 11.25 12Z",
      "M11.25 12H20",
      "M17 12V15",
      "M19.5 12V14.2",
    ]),
  }),
  /** A map pin: home, a place the diary remembers. */
  pin: Object.freeze({
    title: "Place",
    paths: Object.freeze([
      "M12 20.5C12 20.5 18.5 14.4 18.5 10A6.5 6.5 0 0 0 5.5 10C5.5 14.4 12 20.5 12 20.5Z",
      "M14.5 10A2.5 2.5 0 1 1 9.5 10A2.5 2.5 0 0 1 14.5 10Z",
    ]),
  }),
  /** An hourglass: a request waiting on an answer, a phone yet to report. */
  hourglass: Object.freeze({
    title: "Waiting",
    paths: Object.freeze([
      "M7 3.75H17",
      "M7 20.25H17",
      "M7.75 3.75V6.35C7.75 7.95 12 10.25 12 12C12 13.75 7.75 16.05 7.75 17.65V20.25",
      "M16.25 3.75V6.35C16.25 7.95 12 10.25 12 12C12 13.75 16.25 16.05 16.25 17.65V20.25",
    ]),
  }),
});

/** Every icon name, in declaration order. */
export const ICON_NAMES = Object.freeze(Object.keys(ICONS));

/**
 * The shapes a status badge's leading mark can take, on a 12x12 grid.
 *
 * Shape is the channel that survives every form of colour blindness, a monochrome
 * print, and forced-colors mode: a circle, a triangle, a square, a diamond and a bar
 * are distinguishable from each other at 10px with no hue at all. An octagon was the
 * first draft for "stopped" and was rejected by looking at it: at badge size its cut
 * corners round off into a circle, which is the one thing this channel must not do.
 * The portal renders these paths; Android draws the same five from `PdBadgeShape`, and
 * the badge tests on both sides assert that the vocabulary is exactly this set and
 * that no two tones claim one shape.
 *
 * @type {Readonly<Record<string, { title: string, d: string }>>}
 */
export const BADGE_SHAPES = Object.freeze({
  circle: Object.freeze({ title: "Round", d: "M6 1A5 5 0 1 1 5.99 1Z" }),
  triangle: Object.freeze({ title: "Triangle", d: "M6 1L11.4 10.8H0.6Z" }),
  square: Object.freeze({ title: "Square", d: "M1.4 1.4H10.6V10.6H1.4Z" }),
  diamond: Object.freeze({ title: "Diamond", d: "M6 1L11 6L6 11L1 6Z" }),
  bar: Object.freeze({
    title: "Bar",
    // Full width, like the circle and the square: a bar inset from its own box read as
    // a mark floating away from the glyph beside it.
    d: "M1 4.25H11A1.75 1.75 0 0 1 11 7.75H1A1.75 1.75 0 0 1 1 4.25Z",
  }),
});

/** Every badge shape name, in declaration order. */
export const BADGE_SHAPE_NAMES = Object.freeze(Object.keys(BADGE_SHAPES));

/** @param {string} text @returns {string} */
function escapeAttr(text) {
  return String(text)
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

/**
 * One icon as inline SVG.
 *
 * Decorative by default: `aria-hidden` is the right answer beside a word, because
 * the word is already the name and a second announcement is a stutter. Pass
 * `title` only where the icon *is* the label — an icon-only control — and the
 * element becomes `role="img"` with that title as its name.
 *
 * No `style=` attribute is emitted, so the page keeps `default-src 'self'` and
 * zero inline styles; size comes from CSS, which overrides the width/height
 * attributes because presentation attributes lose to a stylesheet.
 *
 * @param {string} name
 * @param {{ className?: string, title?: string, size?: number }} [options]
 * @returns {string}
 */
export function iconSvg(name, options = {}) {
  const icon = ICONS[name];
  if (!icon) throw new Error(`unknown icon: ${name}`);
  const { className = "pd-icon", title = "", size = ICON_VIEWBOX } = options;
  const labelled = title !== "";
  const label = escapeAttr(title || icon.title);
  const role = labelled ? ' role="img"' : ' aria-hidden="true"';
  const titleElement = labelled ? `<title>${label}</title>` : "";
  const paths = icon.paths
    .map((d) => `<path d="${d}"/>`)
    .join("");
  return (
    `<svg class="${escapeAttr(className)}" viewBox="0 0 ${ICON_VIEWBOX} ${ICON_VIEWBOX}"` +
    ` width="${n(size)}" height="${n(size)}" fill="none" stroke="currentColor"` +
    ` stroke-width="${ICON_STROKE_WIDTH}" stroke-linecap="round" stroke-linejoin="round"` +
    ` focusable="false"${role}>${titleElement}${paths}</svg>`
  );
}
