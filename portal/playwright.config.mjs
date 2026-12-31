// @ts-check
/*
 * The portal's visual regression matrix (W02-34).
 *
 * Five themes x three widths x two font scales, photographed from the same fixtures the
 * accessibility layers audit. It runs as its own Playwright suite rather than inside
 * `node --test` because Playwright owns the two things a screenshot gate needs: a pinned
 * browser build and a snapshot comparison that fails with a diff image.
 *
 * The browser is Playwright's own Chromium — deliberately not `findChrome()` from the a11y
 * layer. That resolver prefers the distro's Google Chrome, which is a different build on a
 * developer machine than in CI, and a pixel comparison across browser builds fails on text
 * rasterisation. `npx playwright install chromium` pins the build; CI installs the same one.
 */

import { defineConfig } from "@playwright/test";

import { VIEWPORTS } from "./test/visual/matrix-config.mjs";

export default defineConfig({
  testDir: "./test/visual",
  // One worker: the suite starts its own fixture server and the images are compared against
  // one set of goldens, so parallelism buys seconds and costs determinism.
  fullyParallel: false,
  workers: 1,
  forbidOnly: !!process.env.CI,
  // Keep the concise console output and always write a browsable report. On a failed pixel
  // comparison Playwright links the expected, actual, and diff images from test-results/.
  reporter: [["list"], ["html", { outputFolder: "playwright-report", open: "never" }]],
  outputDir: "test-results",
  use: {
    headless: true,
    // Use grayscale, non-hinted glyph rasterisation so the same bundled font produces
    // identical pixels in the CI image and a clean Linux container.
    args: ["--disable-lcd-text", "--font-render-hinting=none"],
    // Keep the base context aligned with the first contract viewport; projects below override it.
    viewport: { width: VIEWPORTS[0].width, height: VIEWPORTS[0].height },
    deviceScaleFactor: 1,
    // Fixed inputs to rendering: a different locale would change number and date formatting,
    // and a different timezone would move every timestamp the fixtures print.
    locale: "en-US",
    timezoneId: "UTC",
    colorScheme: "light",
    // Every image is taken with motion turned off, so a 200ms fade can never be caught
    // mid-frame. The reduced-motion stylesheet is also part of what is being verified: each
    // capture proves the page still lays out with the tokens collapsed.
    reducedMotion: "reduce",
    trace: "off",
  },
  expect: {
    toHaveScreenshot: {
      animations: "disabled",
      caret: "hide",
      scale: "css",
      // No tolerance: the fixtures are static, the clock is frozen and the browser is pinned,
      // so a changed pixel is a changed page.
      maxDiffPixels: 0,
    },
  },
  // Goldens live beside the fixtures, one directory per width, and carry no platform suffix:
  // they are recorded on Linux and verified on Linux (the same image CI uses).
  snapshotPathTemplate: "{testDir}/__screenshots__/{projectName}/{arg}{ext}",
  // These representatives are the same compact/medium/expanded widths used by
  // PhoneDiaryVisualMatrixTest; do not replace them with guessed device presets.
  projects: VIEWPORTS.map(({ id, width, height }) => ({
    name: id,
    use: { viewport: { width, height } },
  })),
});
