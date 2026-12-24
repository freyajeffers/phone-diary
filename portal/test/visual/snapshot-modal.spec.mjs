// @ts-check
/*
 * The screenshot half of the overlay's accessibility gate: a pixel assertion of the open
 * dialog, in the layout the parent is most likely to hold — a phone — and in a wide column.
 *
 * The a11y layer proves there are no violations and that focus behaves; it cannot see a
 * close button that is painted off-screen, a panel whose sticky header overlaps the
 * preview, or a backdrop that makes the dialog unreadable. This file opens the real overlay
 * from the real diary page and compares it against a recorded image, in the same pinned
 * browser and with the same deterministic font the visual matrix uses.
 *
 * The fixture is the a11y layer's (`test/a11y/modal-fixture.mjs`) so both layers exercise
 * one piece of fixture code and cannot drift apart: the real diary page, the real dialog
 * shell, the real overlay script and the real fragment route.
 */

import { fileURLToPath } from "node:url";

import { expect, test } from "@playwright/test";

// Pin the clock before the fixture renders, so the page behind the overlay prints the same
// relative times on every run. The module must be imported before anything that renders a
// fixture, for the same reason the visual matrix's own server has it first.
import "./freeze-time.mjs";
import { serveModalFixture } from "../a11y/modal-fixture.mjs";

const VISUAL_FONTS_CSS = fileURLToPath(new URL("./fonts.css", import.meta.url));
const VISUAL_RENDERING_CSS = `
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
`;

/** @type {Awaited<ReturnType<typeof serveModalFixture>>} */
let server;

test.beforeAll(async () => {
  server = await serveModalFixture();
});

test.afterAll(async () => {
  await server.close();
});

/**
 * Open the overlay from the real diary page and settle its rendering: the same bundled font
 * and frozen animation state the visual matrix uses, so a changed pixel is a changed page
 * rather than a different font or a frame mid-fade.
 *
 * @param {import("@playwright/test").Page} page
 */
async function openOverlay(page) {
  await page.goto(server.url("/diary"), { waitUntil: "load" });
  await page.click('a[data-snapshot-open]');
  await page.waitForFunction(
    () => Boolean(document.querySelector("dialog.snapshot-modal[open] [data-snapshot-body] h1#snapshot-modal-title")),
    { timeout: 10_000 },
  );
  await page.addStyleTag({ path: VISUAL_FONTS_CSS });
  await page.addStyleTag({ content: VISUAL_RENDERING_CSS });
  await page.evaluate(() => document.fonts.ready);
  await page.evaluate(() => new Promise((resolve) => requestAnimationFrame(() => resolve(undefined))));
}

test("the snapshot modal is open and readable", async ({ page }) => {
  await openOverlay(page);

  const dialog = page.locator("dialog.snapshot-modal");
  await expect(dialog).toBeVisible();
  await expect(dialog).toContainText("Robin's phone");
  await expect(dialog.getByRole("button", { name: /close/i })).toBeVisible();

  // The photograph includes the dimmed page behind it: the overlay's backdrop is part of
  // what a parent sees, and a transparent or clipped backdrop would not show up in an
  // element-only capture.
  await expect(page).toHaveScreenshot("snapshot-modal-open-page.png");
  // And the dialog itself, so a change inside the panel is not diluted by the page behind.
  await expect(dialog).toHaveScreenshot("snapshot-modal-open-dialog.png");
});