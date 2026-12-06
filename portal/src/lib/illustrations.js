// @ts-check
// Five spot illustrations for the places where a page has nothing to show.
//
// The rule for an empty state is that it should look like a room that is quiet
// rather than a page that failed: warm parchment shapes, sage accents, no red, no
// exclamation, nothing that suggests the parent broke something. Each drawing is
// built from pure paths only — the same constraint as the icons, for the same
// reason: `tools/gen-icon-assets.mjs` writes the Android `ill_pd_*.xml` files from
// this table, and a test compares the two so one drawing serves both surfaces.
//
// Colour is named by role, never by value. The portal resolves each role to a
// theme token in views.js; Android resolves it to a `@color/pd_ill_*` resource that
// exists in both `values/` and `values-night/`. A new theme therefore needs no new
// artwork, and an artwork can never be the one file that assumes light mode.

import { circlePath, ringPath, roundedRectPath } from "./icons.js";

/** The coordinate space every illustration is drawn in. */
export const ILLUSTRATION_VIEWBOX = Object.freeze({ width: 160, height: 120 });

/**
 * The roles an illustration's fills and strokes may name.
 *
 * Deliberately short: five roles is enough for a calm scene, and a closed list is
 * what lets the drift test assert that neither surface invents a sixth colour.
 */
export const ILLUSTRATION_ROLES = Object.freeze([
  "parchment",
  "parchment-deep",
  "sage",
  "sage-soft",
  "line",
]);

/**
 * @typedef {{ d: string, fill?: string, stroke?: string, strokeWidth?: number, rule?: "evenodd" }} IllustrationPath
 */

/**
 * One illustration's declaration, typed once so the table below stays literal.
 *
 * @param {string} title
 * @param {readonly IllustrationPath[]} paths
 * @returns {{ title: string, paths: readonly IllustrationPath[] }}
 */
function spot(title, paths) {
  return Object.freeze({ title, paths: Object.freeze(paths) });
}

/**
 * Every illustration, keyed by the name the markup and the drawable both use.
 *
 * @type {Readonly<Record<string, { title: string, paths: readonly IllustrationPath[] }>>}
 */
export const ILLUSTRATIONS = Object.freeze({
  /**
   * A diary with nothing in it yet: a low sun over a hill.
   *
   * The sun is low rather than setting — an empty diary on a Tuesday morning is not
   * an ending — and the horizon gives the eye somewhere to rest instead of the
   * void the rest of the page is.
   */
  quiet_day: spot("A quiet day on the hill", [
    { d: roundedRectPath(24, 86, 112, 3, 1.5), fill: "line" },
    { d: "M8 104C28 84 52 72 78 72C104 72 128 84 152 104Z", fill: "parchment" },
    { d: circlePath(112, 44, 15), fill: "sage-soft" },
    { d: circlePath(112, 44, 7), fill: "sage" },
    { d: roundedRectPath(30, 34, 34, 10, 5), fill: "parchment-deep" },
    { d: roundedRectPath(46, 50, 24, 9, 4.5), fill: "parchment-deep" },
  ]),

  /**
   * No request is waiting: an open envelope with a tick on its seal.
   *
   * Open, because "nothing waiting" on the Requests page means every ask was
   * answered, not that nobody ever wrote.
   */
  no_requests: spot("An answered envelope", [
    { d: roundedRectPath(34, 54, 92, 48, 7), fill: "parchment" },
    { d: "M34 60L80 90L126 60V54L80 84L34 54Z", fill: "parchment-deep" },
    { d: circlePath(80, 76, 16), fill: "sage" },
    { d: "M71 76L78 83L90 69", stroke: "parchment", strokeWidth: 3.5 },
  ]),

  /**
   * No phone paired yet: a handset with a plus, waiting to be filled in.
   *
   * Drawn as an outline rather than a solid, because a solid phone would read as a
   * phone that exists — and the page's whole point is that this one does not.
   */
  no_devices: spot("A phone waiting to be paired", [
    { d: roundedRectPath(58, 24, 44, 72, 9), fill: "parchment" },
    { d: roundedRectPath(64, 34, 32, 46, 4), fill: "parchment-deep" },
    { d: "M64 84H96", stroke: "line", strokeWidth: 2.5 },
    { d: roundedRectPath(67, 51, 26, 4, 2), fill: "sage" },
    { d: roundedRectPath(78, 40, 4, 26, 2), fill: "sage" },
    { d: roundedRectPath(44, 104, 72, 4, 2), fill: "line" },
  ]),

  /**
   * No search matches: a page of lines under a magnifier.
   *
   * The lens is empty on purpose. A lens with a question mark in it would put the
   * blame on the parent's query; an empty one says the search looked and the page
   * is simply not here.
   */
  no_matches: spot("A page under a magnifier", [
    { d: roundedRectPath(38, 20, 58, 78, 6), fill: "parchment" },
    { d: roundedRectPath(50, 40, 34, 4, 2), fill: "parchment-deep" },
    { d: roundedRectPath(50, 52, 26, 4, 2), fill: "parchment-deep" },
    { d: roundedRectPath(50, 64, 30, 4, 2), fill: "parchment-deep" },
    { d: circlePath(104, 70, 16.5), fill: "parchment-deep" },
    { d: ringPath(104, 70, 23, 16.5), fill: "sage", rule: "evenodd" },
    { d: "M120 86L136 102", stroke: "sage", strokeWidth: 7 },
  ]),

  /**
   * Nothing reported yet: an hourglass, half run.
   *
   * The only empty state that is about time rather than absence. It is the honest
   * shape for a phone that has not checked in: not "nothing happened", but "this
   * is still being waited for".
   */
  waiting_sync: spot("An hourglass", [
    { d: roundedRectPath(46, 16, 68, 6, 3), fill: "parchment-deep" },
    { d: roundedRectPath(46, 98, 68, 6, 3), fill: "parchment-deep" },
    {
      d:
        "M56 22C56 38 80 50 80 60C80 70 56 82 56 98H104C104 82 80 70 80 60" +
        "C80 50 104 38 104 22Z",
      fill: "parchment",
    },
    { d: "M62 30C62 40 78 50 80 58C82 50 98 40 98 30Z", fill: "sage" },
    { d: "M64 90C64 82 78 74 80 66C82 74 96 82 96 90Z", fill: "sage-soft" },
  ]),
});

/** Every illustration name, in declaration order. */
export const ILLUSTRATION_NAMES = Object.freeze(Object.keys(ILLUSTRATIONS));

/** @param {string} text @returns {string} */
function escapeAttr(text) {
  return String(text)
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

/**
 * One illustration as inline SVG.
 *
 * Decorative by default, and that default is the correct one here: every empty
 * state that uses an illustration also renders the sentence that explains it, so
 * a titled graphic would be the same information twice. `title` exists for the
 * one caller that wants a picture to be the whole message.
 *
 * @param {string} name
 * @param {{ className?: string, title?: string }} [options]
 * @returns {string}
 */
export function illustrationSvg(name, options = {}) {
  const illustration = ILLUSTRATIONS[name];
  if (!illustration) throw new Error(`unknown illustration: ${name}`);
  const { className = "pd-illustration", title = "" } = options;
  const labelled = title !== "";
  const role = labelled ? ' role="img"' : ' aria-hidden="true"';
  const titleElement = labelled ? `<title>${escapeAttr(title)}</title>` : "";
  const { width, height } = ILLUSTRATION_VIEWBOX;
  const paths = illustration.paths
    .map((path) => {
      const attributes = [`d="${path.d}"`];
      if (path.fill) attributes.push(`class="ill-${path.fill}"`);
      if (path.stroke) {
        attributes.push(
          'stroke="currentColor"',
          `stroke-width="${path.strokeWidth ?? 2}"`,
          'stroke-linecap="round"',
          'stroke-linejoin="round"',
          `data-stroke="${path.stroke}"`,
        );
      }
      if (path.rule) attributes.push(`fill-rule="${path.rule}"`);
      return `<path ${attributes.join(" ")}/>`;
    })
    .join("");
  return (
    `<svg class="${escapeAttr(className)}" viewBox="0 0 ${width} ${height}"` +
    ` width="${width}" height="${height}" data-art="${escapeAttr(name)}"` +
    ` focusable="false"${role}>${titleElement}${paths}</svg>`
  );
}
