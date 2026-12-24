// @ts-check
// Real-Chromium, JavaScript-disabled check of the diary's snapshot control:
// the anchor must navigate to the snapshot URL and render the preview with no
// script at all (the modal must not appear, and no dialog may be open).
import assert from "node:assert/strict";
import puppeteer from "puppeteer-core";

import { findChrome } from "./browser.mjs";

import { serveModalFixture } from "./modal-fixture.mjs";

const site = await serveModalFixture();
const browser = await puppeteer.launch({
  executablePath: process.env.PD_CHROME ?? findChrome(),
  args: ["--no-sandbox", "--disable-lcd-text"],
  headless: true,
});
try {
  const context = await browser.createBrowserContext();
  // Puppeteer's setJavaScriptEnabled is per-page; use page.setJavaScriptEnabled.
  const page = await context.newPage();
  await page.setJavaScriptEnabled(false);
  await page.goto(site.url("/diary"), { waitUntil: "networkidle0" });

  const link = await page.$('a[data-snapshot-open]');
  assert.ok(link, "diary page renders the snapshot preview control");
  const href = await link.evaluate((el) => el.getAttribute("href"));
  assert.match(href ?? "", /\/snapshot$/, "control keeps a real page href for the no-script path");

  await page.evaluate(() => document.querySelector('a[data-snapshot-open]').click());
  await page.waitForNavigation({ waitUntil: "networkidle0" });

  const result = await page.evaluate(() => ({
    url: location.pathname,
    hasDialog: !!document.querySelector("dialog.snapshot-modal"),
    dialogOpen: !!document.querySelector("dialog.snapshot-modal")?.open,
    h1: document.querySelector("article.screen-snapshot h1")?.textContent ?? null,
    svg: !!document.querySelector("article.screen-snapshot svg"),
    text: document.querySelector(".screen-text")?.textContent ?? null,
    details: !!document.querySelector("article.screen-snapshot details pre code"),
    scripts: document.querySelectorAll("script").length,
    inlineHandlers: document.querySelectorAll("[onclick],[onload]").length,
  }));

  console.log(JSON.stringify(result, null, 2));
  assert.ok(!result.hasDialog && !result.dialogOpen, "no dialog is open with scripts disabled");
  assert.ok(result.h1, "the no-JS target renders the snapshot heading");
  assert.ok(result.svg, "the no-JS target renders the SSR SVG preview");
  assert.ok(result.text && result.text.length > 0, "the no-JS target renders the recorded screen text");
  assert.ok(result.details, "the no-JS target renders the recorded layout JSON");
  assert.equal(result.inlineHandlers, 0, "no inline event handlers");
  console.log("PASS: no-JS click navigates to the snapshot page with content, no dialog, no handlers");
} finally {
  await browser.close();
  await site.close();
}