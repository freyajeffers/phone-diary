// @ts-check
/**
 * The cross-surface visual matrix contract.
 *
 * `contracts/visual-matrix.json` is intentionally plain data: the Playwright portal suite
 * consumes it directly, while the Android matrix documents and asserts the same source-defined
 * theme ids, breakpoint representatives, and 100%/200% font scales. Keeping the dimensions in
 * one small contract prevents a portal-only viewport or theme from silently drifting away from
 * the Roborazzi gate.
 */

import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

/** @typedef {{ id: string, androidMode: string }} VisualTheme */
/** @typedef {{ id: string, width: number, height: number, androidWindowSizeClass: string }} VisualViewport */
/** @typedef {{ version: number, themes: VisualTheme[], viewports: VisualViewport[], fontScales: number[] }} VisualMatrixContract */

const CONTRACT_PATH = fileURLToPath(new URL("../../../contracts/visual-matrix.json", import.meta.url));
const CONTRACT = /** @type {VisualMatrixContract} */ (JSON.parse(readFileSync(CONTRACT_PATH, "utf8")));

function assertContract() {
  if (CONTRACT.version !== 1) throw new Error(`unsupported visual matrix contract version: ${CONTRACT.version}`);
  if (CONTRACT.themes.length !== 5) throw new Error(`visual matrix needs 5 themes, found ${CONTRACT.themes.length}`);
  if (CONTRACT.viewports.length !== 3) throw new Error(`visual matrix needs 3 viewports, found ${CONTRACT.viewports.length}`);
  if (JSON.stringify(CONTRACT.fontScales) !== JSON.stringify([1, 2])) {
    throw new Error(`visual matrix must include 100% and 200% font scales: ${CONTRACT.fontScales.join(", ")}`);
  }

  const themeIds = CONTRACT.themes.map(({ id }) => id);
  const viewportIds = CONTRACT.viewports.map(({ id }) => id);
  if (new Set(themeIds).size !== themeIds.length) throw new Error("visual matrix theme ids must be unique");
  if (new Set(viewportIds).size !== viewportIds.length) throw new Error("visual matrix viewport ids must be unique");
  if (!themeIds.every((id) => /^[a-z]+(?:-[a-z]+)*$/.test(id))) throw new Error("visual matrix theme ids must be kebab-case");
  for (const viewport of CONTRACT.viewports) {
    if (!Number.isInteger(viewport.width) || !Number.isInteger(viewport.height) || viewport.width <= 0 || viewport.height <= 0) {
      throw new Error(`invalid visual matrix viewport dimensions: ${JSON.stringify(viewport)}`);
    }
  }
}

assertContract();

/** Source-defined portal/Android theme ids. */
export const THEMES = Object.freeze(CONTRACT.themes.map(({ id }) => id));

/** Breakpoint representatives shared with the Android matrix. */
export const VIEWPORTS = Object.freeze(
  CONTRACT.viewports.map((viewport) => Object.freeze({ ...viewport })),
);

/** 100% control and the explicit 200% accessibility target. */
export const FONT_SCALES = Object.freeze([...CONTRACT.fontScales]);

/** The number of screenshots in a four-archetype portal matrix. */
export const VISUAL_MATRIX_CASES_PER_PAGE = THEMES.length * VIEWPORTS.length * FONT_SCALES.length;
