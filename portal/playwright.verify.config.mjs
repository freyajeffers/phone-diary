// @ts-check
/*
 * The standalone verifier's browser gate (KB-W12-02G).
 *
 * Separate from `playwright.config.mjs` because that config is a screenshot matrix with
 * three pinned projects and pixel-exact goldens; this suite has no images — it opens
 * `tools/verify-standalone/verify.html` over `file://` in Playwright's Chromium and reads
 * what the page verified.
 */

import { defineConfig } from "@playwright/test";

export default defineConfig({
  testDir: "./test/verify",
  testMatch: /verify-standalone\.spec\.mjs/,
  fullyParallel: false,
  workers: 1,
  forbidOnly: !!process.env.CI,
  reporter: [["list"]],
  use: {
    headless: true,
    viewport: { width: 900, height: 900 },
    trace: "off",
  },
});
