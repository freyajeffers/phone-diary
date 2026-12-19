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

export default defineConfig({
  testDir: "./test/visual",
  // One worker: the suite starts its own fixture server and the images are compared against
  // one set of goldens, so parallelism buys seconds and costs determinism.
  fullyParallel: false,
  workers: 1,
  forbidOnly: !!process.env.CI,
  reporter: [["list"]],
  use: {
    headless: true,
    // Use grayscale, non-hinted glyph rasterisation so the same bundled font produces
    // identical pixels in the CI image and a clean Linux container.
    args: ["--disable-lcd-text", "--font-render-hinting=none"],
    // The three widths the plan's gate names, in CSS pixels.
    viewport: { width: 360, height: 780 },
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
  projects: [
    { name: "compact", use: { viewport: { width: 320, height: 640 } } },
    { name: "phone", use: { viewport: { width: 360, height: 780 } } },
    { name: "column", use: { viewport: { width: 1200, height: 900 } } },
  ],
});
