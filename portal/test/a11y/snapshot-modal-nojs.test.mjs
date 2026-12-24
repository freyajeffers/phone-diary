// @ts-check
import assert from "node:assert/strict";
import { after, before, test } from "node:test";

import puppeteer from "puppeteer-core";

import { findChrome } from "./browser.mjs";
import { serveModalFixture } from "./modal-fixture.mjs";

/**
 * The zero-JS half of the overlay contract, driven in a real browser with scripts off.
 *
 * Layer 2b audits what the overlay looks like when it works. This proves the other
 * half of the deal: with JavaScript disabled the diary's "View layout preview" control
 * is still a real link, so a click navigates to the server-rendered snapshot page and
 * the preview is there — SVG, recorded screen text and the layout JSON — with no dialog
 * open and no inline handlers. A modal that only exists in JavaScript would fail here,
 * as would a control whose href pointed somewhere useless.
 */
/** @type {import("puppeteer-core").Browser} */
let browser;
/** @type {Awaited<ReturnType<typeof serveModalFixture>>} */
let site;

before(async () => {
  site = await serveModalFixture();
  browser = await puppeteer.launch({
    executablePath: process.env.PD_CHROME ?? findChrome(),
    args: ["--no-sandbox", "--disable-lcd-text", "--font-render-hinting=none"],
    headless: true,
  });
});

after(async () => {
  await browser?.close();
  await site?.close();
});

test("with scripts disabled the snapshot control navigates to the rendered page", async () => {
  const context = await browser.createBrowserContext();
  const page = await context.newPage();
  try {
    await page.setJavaScriptEnabled(false);
    await page.goto(site.url("/diary"), { waitUntil: "networkidle0" });

    const link = await page.$('a[data-snapshot-open]');
    assert.ok(link, "the diary renders the snapshot preview control");
    const href = await link.evaluate(
      (el) => /** @type {HTMLAnchorElement} */ (el).getAttribute("href"),
    );
    assert.match(href ?? "", /\/snapshot$/, "the control keeps a real page href for no-script readers");

    await page.evaluate(() => {
      /** @type {HTMLAnchorElement} */ (document.querySelector("a[data-snapshot-open]")).click();
    });
    await page.waitForNavigation({ waitUntil: "networkidle0" });

    /** @type {{url: string, hasDialog: boolean, h1: string|null, svg: boolean, text: string|null, details: boolean, scripts: number, inlineHandlers: number}} */
    const result = await page.evaluate(() => ({
      url: location.pathname,
      hasDialog: !!document.querySelector("dialog.snapshot-modal"),
      h1: document.querySelector("article.screen-snapshot h1")?.textContent ?? null,
      svg: !!document.querySelector("article.screen-snapshot svg"),
      text: document.querySelector(".screen-text")?.textContent ?? null,
      details: !!document.querySelector("article.screen-snapshot details pre code"),
      scripts: document.querySelectorAll("script").length,
      inlineHandlers: document.querySelectorAll("[onclick],[onload]").length,
    }));

    assert.equal(result.hasDialog, false, "no dialog is open with scripts disabled");
    assert.ok(result.h1, "the no-script target renders the snapshot heading");
    assert.ok(result.svg, "the no-script target renders the SSR SVG preview");
    assert.ok(result.text && result.text.length > 0, "the no-script target renders the recorded screen text");
    assert.ok(result.details, "the no-script target renders the recorded layout JSON");
    assert.equal(result.scripts, 0, "the no-script target runs no scripts");
    assert.equal(result.inlineHandlers, 0, "the no-script target carries no inline handlers");
  } finally {
    await context.close();
  }
});