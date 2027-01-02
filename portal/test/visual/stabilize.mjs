// @ts-check

import { fileURLToPath } from "node:url";

import { FIXED_NOW_MS, BROWSER_CLOCK_SCRIPT } from "./freeze-time.mjs";

export const VISUAL_FONTS_CSS = fileURLToPath(new URL("./fonts.css", import.meta.url));

export const VISUAL_RENDERING_CSS = `
  html,
  html *,
  html *::before,
  html *::after {
    animation: none !important;
    transition: none !important;
    caret-color: transparent !important;
    font-family: "HermesVisualTest", sans-serif !important;
    -webkit-font-smoothing: antialiased !important;
  }
  .policy-actions {
    contain: paint !important;
  }
`;

// Fixtures have no production-only clocks or network-fed widgets, but explicit opt-in masks
// keep a future live marker from making exact screenshots flaky without hiding normal content.
const VISUAL_MASK_SELECTORS = Object.freeze([
  "[data-visual-nondeterministic]",
  "[data-visual-mask]",
]);

/** @param {import("@playwright/test").Page} page */
export async function installVisualClock(page) {
  // Keep the import visible to callers: it documents the exact instant used by the server and
  // makes browser-side Date.now()/new Date() agree with the fixture renderer before navigation.
  void FIXED_NOW_MS;
  await page.addInitScript({ content: BROWSER_CLOCK_SCRIPT });
}

/**
 * Apply local fonts and settle every render input that can affect a pixel.
 * @param {import("@playwright/test").Page} page
 */
export async function stabilizeVisualRendering(page) {
  await page.addStyleTag({ path: VISUAL_FONTS_CSS });
  await page.addStyleTag({ content: VISUAL_RENDERING_CSS });
  await page.evaluate(async () => {
    await Promise.all(
      [400, 500, 600, 700].map((weight) => document.fonts.load(`${weight} 16px "HermesVisualTest"`)),
    );
    await document.fonts.ready;
    const unfinishedFonts = [...document.fonts]
      .filter((font) => font.family === "HermesVisualTest" && font.status !== "loaded")
      .map((font) => `${font.weight}:${font.status}`);
    if (unfinishedFonts.length > 0) {
      throw new Error(`visual fonts did not settle: ${unfinishedFonts.join(", ")}`);
    }
    await Promise.all(
      [...document.images].map(async (image) => {
        if (!image.complete) {
          await new Promise((resolve) => {
            image.addEventListener("load", resolve, { once: true });
            image.addEventListener("error", resolve, { once: true });
          });
        }
        // decode() is best-effort: a broken fixture image is still complete and should not
        // turn a visual test into an unrelated browser API failure.
        const decoded = image.decode?.();
        if (decoded) await decoded.catch(() => undefined);
      }),
    );
  });

  const browserNow = await page.evaluate(() => Date.now());
  if (browserNow !== FIXED_NOW_MS) {
    throw new Error(`visual browser clock drifted: expected ${FIXED_NOW_MS}, received ${browserNow}`);
  }

  const unexpectedFonts = await page.evaluate(() => {
    const visibleElements = [...document.querySelectorAll("*")].filter((element) => {
      const style = getComputedStyle(element);
      return style.display !== "none" && style.visibility !== "hidden" && element.getClientRects().length > 0;
    });
    return visibleElements
      .filter((element) => !/^['\"]?HermesVisualTest['\"]?(?:,|$)/.test(getComputedStyle(element).fontFamily))
      .map((element) => ({
        element: element.tagName.toLowerCase(),
        fontFamily: getComputedStyle(element).fontFamily,
      }))
      .slice(0, 10);
  });
  if (unexpectedFonts.length > 0) {
    throw new Error(`visible elements must use HermesVisualTest first: ${JSON.stringify(unexpectedFonts)}`);
  }
}

/**
 * Exact screenshot options shared by the page and modal specs.
 * @param {import("@playwright/test").Page} page
 */
export function visualScreenshotOptions(page) {
  return {
    mask: VISUAL_MASK_SELECTORS.map((selector) => page.locator(selector)),
    maskColor: "#ff00ff",
  };
}
