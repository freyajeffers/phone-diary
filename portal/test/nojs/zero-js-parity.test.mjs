// The zero-JS parity gate: every page rendered twice, in one real browser, and compared.
//
// The portal's whole claim is that it is server-rendered — that a parent with scripts
// switched off can read the diary, answer an ask, change a limit, and sign in. The one
// script on the device page is an enhancement, and this is the gate that keeps it on that
// side of the line:
//
//   with scripts off   every page must stand on its own: readable text, a heading, filled
//                     refresh targets, CSRF on every POST form, something to click, and no
//                     claim of a live refresh it cannot perform.
//   with scripts on    the page may only add. Nothing readable may disappear or be
//                     rewritten, no form may change, no control may be lost.
//
// And because both of those could be true of a gate that does nothing, two control pages
// are run through the same functions first: one whose content is written by a script, one
// whose script deletes a paragraph. Each must produce a finding, or the gate fails.
//
// The device page's enhancement is then exercised for real: with scripts on, the page
// asks `/live` for a fragment and swaps it in; with scripts off, the same page keeps the
// content it was served and says to reload.

import assert from "node:assert/strict";
import test from "node:test";

import { findChrome, launchBrowser } from "../a11y/browser.mjs";
import { SNAPSHOT, audit, compare } from "./parity.mjs";
import { FIXTURES, serveParity } from "./serve.mjs";

const LIVE_MARKER = "com.example.live";

/** @param {import("puppeteer-core").Page} page @param {{url: (key: string) => string}} server
 * @param {string} key */
async function open(page, server, key) {
  await page.bringToFront();
  await page.goto(server.url(key), { waitUntil: "load" });
}

test("every page stands on its own without scripts, and scripts only add", { timeout: 180_000 }, async (t) => {
  const server = await serveParity();
  let browser;
  t.after(async () => {
    await browser?.close();
    await server.close();
  });
  browser = await launchBrowser();
  t.diagnostic(`browser: ${findChrome()}`);

  const without = await browser.newPage();
  await without.setJavaScriptEnabled(false);
  const withScripts = await browser.newPage();
  const pageErrors = [];
  withScripts.on("pageerror", (error) => pageErrors.push(String(error)));

  /** @type {string[]} */
  const findings = [];
  for (const fixture of FIXTURES) {
    await open(without, server, fixture.key);
    const before = await without.evaluate(SNAPSHOT);
    await open(withScripts, server, fixture.key);
    const after = await withScripts.evaluate(SNAPSHOT);

    if (fixture.control === "fills") {
      // Self-test: a page whose text arrives from a script must be caught, even though its
      // markup is otherwise a perfectly serviceable page with a heading and a link.
      const caught = compare(before, after, fixture.name);
      assert.ok(
        caught.some((finding) => /only when scripts run/.test(finding)),
        `the comparison must catch content supplied by a script; got ${JSON.stringify(caught)}`,
      );
      continue;
    }
    if (fixture.control === "removes") {
      // Self-test: a script that deletes server-rendered content must be caught.
      const caught = compare(before, after, fixture.name);
      assert.ok(
        caught.some((finding) => /disappears when scripts are on/.test(finding)),
        `the comparison must catch a script that removes content; got ${JSON.stringify(caught)}`,
      );
      continue;
    }

    findings.push(...audit(before, fixture.name), ...compare(before, after, fixture.name));
  }

  assert.deepEqual(findings, [], `zero-JS parity findings:\n  ${findings.join("\n  ")}`);
  assert.deepEqual(pageErrors, [], `uncaught errors with scripts on:\n  ${pageErrors.join("\n  ")}`);
});

test("the enhancement is opt-in: the device page without it has no hooks at all", { timeout: 120_000 }, async (t) => {
  const server = await serveParity();
  let browser;
  t.after(async () => {
    await browser?.close();
    await server.close();
  });
  browser = await launchBrowser();

  const page = await browser.newPage();
  await page.setJavaScriptEnabled(false);
  await open(page, server, "device-inert");
  const shape = await page.evaluate(() => ({
    marker: document.querySelectorAll("[data-refresh-url]").length,
    status: document.querySelectorAll("[data-refresh-status]").length,
    script: document.querySelectorAll('script[src="/assets/device-refresh.js"]').length,
    noscript: document.querySelectorAll("noscript").length,
  }));
  assert.deepEqual(shape, { marker: 0, status: 0, script: 0, noscript: 0 });
});

test("the device page without scripts is complete, and says how to update it", { timeout: 120_000 }, async (t) => {
  const server = await serveParity();
  let browser;
  t.after(async () => {
    await browser?.close();
    await server.close();
  });
  browser = await launchBrowser();

  const page = await browser.newPage();
  await page.setJavaScriptEnabled(false);
  await open(page, server, "device-live");

  const state = await page.evaluate((marker) => {
    const status = document.querySelector("[data-refresh-status]");
    const summary = document.querySelector("#device-live-summary");
    const commands = document.querySelector("#device-live-commands");
    return {
      statusText: status ? status.textContent : null,
      statusHidden: status ? getComputedStyle(status).display === "none" : null,
      statusClaim: status ? /Live updates are on/.test(status.textContent || "") : true,
      summaryText: summary ? summary.textContent : "",
      commandsText: commands ? commands.textContent : "",
      noscript: document.querySelector("noscript")?.textContent ?? "",
      refreshMarker: document.querySelector("[data-refresh-url]")?.getAttribute("data-refresh-url") ?? "",
      markers: document.body.textContent.split(marker).length - 1,
    };
  }, LIVE_MARKER);

  assert.equal(state.statusText, "", "the status region ships empty: nothing true to put in it");
  assert.equal(state.statusHidden, true, "and hidden");
  assert.equal(state.statusClaim, false, "the page must not claim the enhancement it has not run");
  assert.equal(state.refreshMarker, "/f/fam1/devices/dev1/live", "the opt-in marker is in the markup");
  assert.match(state.noscript, /does not update itself/i);
  assert.match(state.noscript, /Reload/i);
  // Complete on its own: the summary and the commands section both carry server content.
  assert.ok(state.summaryText.length > 40, `summary reads: ${state.summaryText}`);
  assert.match(state.commandsText, /Recent commands/);
  assert.equal(state.markers, 0, "nothing was fetched, because nothing ran");
});

test("with scripts on, the enhancement updates the page and the page says so", { timeout: 120_000 }, async (t) => {
  const server = await serveParity();
  let browser;
  t.after(async () => {
    await browser?.close();
    await server.close();
  });
  browser = await launchBrowser();

  const page = await browser.newPage();
  /** @type {{url: string, authorization: string}[]} */
  const requests = [];
  page.on("request", (request) => {
    const url = request.url();
    if (!url.endsWith("/live")) return;
    const headers = request.headers();
    requests.push({ url, authorization: headers.authorization ?? headers.Authorization ?? "" });
  });

  await open(page, server, "device-live");

  // The claim is made by the script, not by the markup it was served.
  const announced = await page.evaluate(() => {
    const status = document.querySelector("[data-refresh-status]");
    return {
      text: status ? status.textContent : "",
      hidden: status ? getComputedStyle(status).display === "none" : true,
    };
  });
  assert.match(announced.text, /Live updates are on/);
  assert.equal(announced.hidden, false);

  // The script's first tick is fifteen seconds away; a visibility change asks for one now,
  // which is the same path a parent takes when they come back to the tab.
  await page.evaluate(() => document.dispatchEvent(new Event("visibilitychange")));
  await page.waitForFunction(
    (marker) => (document.querySelector("#device-live-summary")?.textContent ?? "").includes(marker),
    { timeout: 15_000 },
    LIVE_MARKER,
  );

  const refreshed = await page.evaluate(() => ({
    status: document.querySelector("[data-refresh-status]")?.textContent ?? "",
    summary: document.querySelector("#device-live-summary")?.textContent ?? "",
    stillComplete: (document.querySelector("#device-live-commands")?.textContent ?? "").includes("Recent commands"),
  }));
  assert.match(refreshed.summary, /com\.example\.live/, "the fetched fragment was swapped in");
  assert.match(refreshed.status, /Updated just now/);
  assert.equal(refreshed.stillComplete, true, "the other refreshed region kept its content");

  assert.equal(requests.length, 1, "one request for one refresh");
  assert.match(requests[0].url, /^http:\/\/127\.0\.0\.1:\d+\/f\/fam1\/devices\/dev1\/live$/);
  assert.equal(requests[0].authorization, "", "the session is the cookie, never a bearer token");
});


test("the audit itself fails a page with nothing to show", () => {
  // The structural half of the gate, exercised without a browser: no heading, no control,
  // no text, a POST form without a CSRF token, and an empty refresh target.
  const findings = audit(
    {
      visibleText: "",
      entries: [],
      headings: [],
      targets: [{ id: "device-live-summary", text: "" }],
      forms: [{ action: "/f/x", method: "post", csrf: false }],
      controls: [],
      fallbackControls: [],
    },
    "blank",
  );
  assert.ok(findings.some((finding) => /no visible heading/.test(finding)));
  assert.ok(findings.some((finding) => /no CSRF token/.test(finding)));
  assert.ok(findings.some((finding) => /is empty until a script fills it/.test(finding)));
  assert.ok(findings.some((finding) => /nothing to click/.test(finding)));
});
