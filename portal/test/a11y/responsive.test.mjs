// @ts-check
// Responsive and target-size gates for the two defects this batch fixes.
//
// The visual matrix photographs pages at 1280px with 100%/200% type; it does not
// reproduce a 320px phone, which is where a <pre> full of JSON turns the document into
// a 666px-wide page. This file measures the thing that matters at the widths that break:
// the document's own scrollWidth against its clientWidth, and the computed height of the
// links a parent actually taps. Both are read from a real engine, not from the stylesheet,
// so a rule that stops applying fails here rather than in a screenshot nobody compares.
//
// The pages come from the same fixture list the axe layer audits, so a page added to
// RENDERS is measured here if it names itself, and a page that does not is a page nobody
// has photographed at 320px either.

import assert from "node:assert/strict";
import { after, before, test } from "node:test";

import { layout } from "../../src/views/frame.js";
import { launchBrowser } from "./browser.mjs";
import { RENDERS } from "./pages.mjs";
import { serveRenders } from "./serve.mjs";

/** @param {string} name */
const render = (name) => {
  const found = RENDERS.find((render) => render.name === name);
  assert.ok(found, `the audit fixture has no render named ${name}`);
  return found;
};

/** @type {Awaited<ReturnType<typeof launchBrowser>>} */
let browser;
/** @type {Awaited<ReturnType<typeof serveRenders>>} */
let site;

before(async () => {
  site = await serveRenders();
  browser = await launchBrowser();
});

after(async () => {
  await browser?.close();
  await site?.close();
});

/**
 * Open a render at a viewport and optional font scale, and wait for layout.
 *
 * @param {number} index
 * @param {{width: number, height: number, fontScale?: number}} opts
 */
async function open(index, { width, height, fontScale = 1 }) {
  const page = await browser.newPage();
  await page.setViewport({ width, height });
  await page.goto(site.url(index));
  await page.evaluate(
    ({ scale }) => {
      if (scale !== 1) document.documentElement.style.fontSize = `${scale * 100}%`;
      return document.fonts.ready;
    },
    { scale: fontScale },
  );
  await page.evaluate(() => new Promise((resolve) => requestAnimationFrame(() => resolve(undefined))));
  return page;
}

/** @param {import("puppeteer-core").Page} page */
const metrics = (page) =>
  page.evaluate(() => ({
    scroll: document.documentElement.scrollWidth,
    client: document.documentElement.clientWidth,
  }));

test("the snapshot details block wraps at 320px and 360px, at 100% and 200% type", async () => {
  const index = RENDERS.findIndex((render) => render.name === "screen snapshot in English");
  assert.ok(index >= 0, "the snapshot render is missing");

  for (const width of [320, 360]) {
    for (const fontScale of [1, 2]) {
      const page = await open(index, { width, height: 900, fontScale });
      const { scroll, client } = await metrics(page);
      assert.ok(
        scroll <= client + 1,
        `the snapshot page is ${scroll}px wide in a ${client}px window at ${width}px, ${fontScale * 100}% type`,
      );
      const pre = await page.evaluate(() => {
        const element = document.querySelector("pre.pre");
        if (!element) throw new Error("the snapshot details block has no .pre");
        const style = getComputedStyle(element);
        return { whiteSpace: style.whiteSpace, overflowWrap: style.overflowWrap };
      });
      assert.equal(pre.whiteSpace, "pre-wrap", "the JSON block must keep its newlines but wrap");
      assert.equal(pre.overflowWrap, "anywhere", "an unbroken token (a hash, a key) must be able to break");
      await page.close();
    }
  }
});

test("primary nav targets are at least 24px and card titles at least 44px", async () => {
  // The bar nav is the desktop primary navigation; the drawer is the same list under
  // 900px and is already 44px. Both are measured because a fix that only applies to one
  // of them would leave half the nav too small.
  /** @type {Array<[string, number, number, string, number]>} */
  const targets = [
    ["overview", 1024, 900, "header.bar .bar-nav a", 24],
    ["overview", 360, 900, "header.bar .nav-drawer nav a", 44],
    ["device", 1024, 900, "header.bar .bar-nav a", 24],
    ["device", 360, 900, "header.bar .nav-drawer nav a", 44],
  ];
  for (const [name, width, height, selector, minimum] of targets) {
    const page = await open(RENDERS.findIndex((render) => render.name === name), { width, height });
    const sizes = await page.evaluate((selector) => {
      const links = [...document.querySelectorAll(selector)];
      return links.map((link) => link.getBoundingClientRect().height);
    }, selector);
    assert.ok(sizes.length > 0, `${name} has no ${selector} links`);
    const smallest = Math.min(...sizes);
    assert.ok(
      smallest >= minimum,
      `${name} at ${width}px: ${selector} targets are ${smallest}px tall, below the ${minimum}px minimum`,
    );
    await page.close();
  }

  // Card titles are the primary control on the pages that list phones, and the audit
  // measured them at 21px. The requirement here is the 44px AAA target size. Every
  // render that carries a card title is measured, so a page that grows one later is
  // covered without this test being edited; the overview must have at least one, or the
  // rule would otherwise be vacuous on a page with no cards.
  const titlePages = ["overview", "device", "policy"].filter((name) =>
    RENDERS.some((render) => render.name === name),
  );
  assert.ok(titlePages.includes("overview"), "the overview render is missing");
  let checkedTitles = 0;
  for (const name of titlePages) {
    const page = await open(RENDERS.findIndex((render) => render.name === name), { width: 360, height: 900 });
    const sizes = await page.evaluate(() =>
      [...document.querySelectorAll(".card h2 a")].map((link) => link.getBoundingClientRect().height),
    );
    if (sizes.length === 0) {
      await page.close();
      continue;
    }
    checkedTitles += sizes.length;
    const smallest = Math.min(...sizes);
    assert.ok(
      smallest >= 44,
      `${name} at 360px: card-title targets are ${smallest}px tall, below the 44px minimum`,
    );
    await page.close();
  }
  assert.ok(checkedTitles > 0, "no render carried a card title, so the target-size check would be vacuous");
});

test("the primary bar still fits on one line at the matrix width", async () => {
  // F-004 adds entries to the device navigation, so the bar itself is the thing that
  // could break: at 1280 the family bar must not overflow or wrap to a second row.
  const page = await open(RENDERS.findIndex((render) => render.name === "overview"), {
    width: 1280,
    height: 900,
  });
  const fit = await page.evaluate(() => {
    const bar = document.querySelector("header.bar");
    const links = [...document.querySelectorAll("header.bar .bar-nav a")];
    return {
      overflow: bar.scrollWidth - bar.clientWidth,
      count: links.length,
      rows: new Set(links.map((link) => Math.round(link.getBoundingClientRect().top))).size,
    };
  });
  assert.ok(fit.overflow <= 1, `the primary bar overflows by ${fit.overflow}px at 1280px`);
  assert.equal(fit.rows, 1, "the primary bar wraps to more than one row");
  assert.ok(fit.count >= 4, "the family bar lost entries");
  await page.close();
});

test("the device subnav names the call log and SMS, and stays on one line", async () => {
  // F-004: the call log was unreachable from the phone's own page. Both entries are
  // measured for size and fit here, so the links cannot silently become 22px again.
  const page = await open(RENDERS.findIndex((render) => render.name === "device"), {
    width: 1280,
    height: 900,
  });
  const nav = await page.evaluate(() => {
    const links = [...document.querySelectorAll(".subnav a")];
    return {
      hrefs: links.map((link) => link.getAttribute("href")),
      heights: links.map((link) => link.getBoundingClientRect().height),
      rows: new Set(links.map((link) => Math.round(link.getBoundingClientRect().top))).size,
    };
  });
  assert.ok(nav.hrefs.some((href) => href.endsWith("/calls")), "the device subnav does not link the call log");
  assert.ok(nav.hrefs.some((href) => href.endsWith("/sms")), "the device subnav does not link SMS");
  assert.ok(Math.min(...nav.heights) >= 24, `subnav targets are ${Math.min(...nav.heights)}px tall, below 24px`);
  assert.equal(nav.rows, 1, "the device subnav wraps to more than one row");
  await page.close();
});

test("the diary search row for a call and a text names them and links where they live", async () => {
  const index = RENDERS.findIndex((render) => render.name === "diary search with a call and a text");
  assert.ok(index >= 0, "the search-results render is missing");
  const page = await open(index, { width: 360, height: 900 });
  const rows = await page.evaluate(() =>
    [...document.querySelectorAll(".timeline li")].map((li) => ({
      text: li.textContent,
      href: li.querySelector("a")?.getAttribute("href") ?? "",
    })),
  );
  assert.ok(rows.length >= 2, "the search render should show a call and a text");
  const call = rows.find((row) => /call/i.test(row.text));
  const sms = rows.find((row) => /SMS message/i.test(row.text));
  if (!call) assert.fail("the CALL_LOG row is not named as a call");
  if (!sms) assert.fail("the SMS row is not named as a message");
  assert.ok(!/CALL_LOG/.test(call.text), "the CALL_LOG row still shows the raw event type");
  assert.ok(call.href.endsWith("/calls"), "the call row does not link to the call log");
  assert.ok(!/SMS_MESSAGE/.test(sms.text), "the SMS row still shows the raw event type");
  assert.ok(sms.href.endsWith("/sms"), "the SMS row does not link to the SMS threads");
  await page.close();
});

test("table-card pages stack at phone widths and keep native tables on desktop", async () => {
  const names = ["policy", "device", "sessions", "requests", "reports"];
  const viewports = [
    { width: 320, height: 900, fontScale: 1 },
    { width: 360, height: 900, fontScale: 2 },
    { width: 1200, height: 900, fontScale: 1 },
  ];

  for (const name of names) {
    const index = RENDERS.findIndex((entry) => entry.name === name);
    assert.ok(index >= 0, `the ${name} render is missing`);

    for (const viewport of viewports) {
      const page = await open(index, viewport);
      const state = await page.evaluate(() => {
        const tables = [...document.querySelectorAll("table.table-cards")];
        return {
          scroll: document.documentElement.scrollWidth,
          client: document.documentElement.clientWidth,
          tables: tables.map((table) => {
            const cells = [...table.querySelectorAll("tbody td")];
            const labelled = cells.filter((cell) => cell.hasAttribute("data-label"));
            return {
              display: getComputedStyle(table).display,
              headerPosition: table.tHead ? getComputedStyle(table.tHead).position : null,
              rowHeaders: table.querySelectorAll("tbody > tr > th").length,
              cellDisplays: [...new Set(cells.map((cell) => getComputedStyle(cell).display))],
              missingLabels: cells.filter(
                (cell) => !cell.hasAttribute("data-label") && !cell.hasAttribute("colspan"),
              ).length,
              pseudoLabels: labelled.slice(0, 2).map((cell) => getComputedStyle(cell, "::before").content),
              overflowingCells: cells.filter((cell) => cell.scrollWidth > cell.clientWidth + 1).length,
            };
          }),
        };
      });

      assert.ok(
        state.scroll <= state.client + 1,
        `${name} overflows at ${viewport.width}px/${viewport.fontScale * 100}%: ` +
          `${state.scroll}px of content in a ${state.client}px window`,
      );
      assert.ok(state.tables.length > 0, `${name} has no table-card fixture`);

      for (const table of state.tables) {
        if (viewport.width < 640) {
          assert.equal(table.display, "block", `${name} did not become a card at ${viewport.width}px`);
          if (table.headerPosition === null) {
            assert.ok(table.rowHeaders > 0, `${name} has a card table without a column or row header`);
          } else {
            assert.equal(table.headerPosition, "absolute", `${name} removed its semantic header row`);
          }
          assert.equal(table.missingLabels, 0, `${name} has an unlabeled mobile cell`);
          assert.ok(
            table.pseudoLabels.some((content) => content !== "none" && content !== '""'),
            `${name} has no visible data-label in its card cells`,
          );
          assert.equal(table.overflowingCells, 0, `${name} has an overflowing card cell`);
        } else {
          assert.equal(table.display, "table", `${name} changed its desktop table display`);
          if (table.headerPosition !== null) {
            assert.equal(table.headerPosition, "static", `${name} changed its desktop header layout`);
          }
          assert.deepEqual(table.cellDisplays, ["table-cell"], `${name} changed its desktop cell layout`);
        }
      }
      await page.close();
    }
  }
});

test("Display & language popover keeps mobile header to one row and overlays without shifting main", async () => {
  const signInIndex = RENDERS.findIndex((r) => r.name === "sign-in");
  assert.ok(signInIndex >= 0, "the sign-in render is missing");

  // Render a signed-out page (matching /demo and /sign-in) with the real portal stylesheet.
  const page = await open(signInIndex, { width: 390, height: 844 });
  const baseOrigin = new URL(site.url(signInIndex)).origin;
  const signedOutHtml = layout({ title: "Demo", body: "<h1>Demo</h1><p>Status summary.</p>" }).replace(
    'href="/assets/portal.css"',
    `href="${baseOrigin}/assets/portal.css"`,
  );
  await page.setContent(signedOutHtml, { waitUntil: "load" });
  await page.evaluate(() => new Promise((resolve) => requestAnimationFrame(() => resolve(undefined))));
  const closed = await page.evaluate(() => {
    const rect = (el) => {
      if (!el) return null;
      const r = el.getBoundingClientRect();
      return { top: r.top, bottom: r.bottom, left: r.left, right: r.right };
    };
    const brand = rect(document.querySelector("header.bar .brand-link"));
    const summary = rect(document.querySelector("header.bar .prefs-menu > summary"));
    const main = rect(document.querySelector("main"));
    return {
      scroll: document.documentElement.scrollWidth,
      client: document.documentElement.clientWidth,
      brand,
      summary,
      mainTop: main?.top ?? 0,
    };
  });

  assert.ok(closed.scroll <= closed.client + 1, `closed header overflows at 390px: ${closed.scroll} > ${closed.client}`);
  assert.ok(closed.brand && closed.summary, "brand and Display & language summary must be present");
  assert.ok(
    closed.summary.top < closed.brand.bottom && closed.brand.top < closed.summary.bottom,
    `brand (${closed.brand.top}..${closed.brand.bottom}) and trigger (${closed.summary.top}..${closed.summary.bottom}) must share one row`,
  );

  await page.click("header.bar .prefs-menu > summary");
  await page.evaluate(() => new Promise((resolve) => requestAnimationFrame(() => resolve(undefined))));

  const opened = await page.evaluate(() => {
    const details = document.querySelector("header.bar .prefs-menu");
    const panel = document.querySelector("header.bar .prefs-panel");
    const main = document.querySelector("main");
    const select = document.querySelector("header.bar .prefs-panel select");
    const button = document.querySelector("header.bar .prefs-panel button[type='submit']");
    const links = [...document.querySelectorAll("header.bar .prefs-theme-grid a")];
    const btnStyle = button ? getComputedStyle(button) : null;
    return {
      isOpen: details?.hasAttribute("open") ?? false,
      scroll: document.documentElement.scrollWidth,
      client: document.documentElement.clientWidth,
      mainTop: main?.getBoundingClientRect().top ?? 0,
      panelPosition: panel ? getComputedStyle(panel).position : "",
      selectHeight: select?.getBoundingClientRect().height ?? 0,
      buttonHeight: button?.getBoundingClientRect().height ?? 0,
      buttonBg: btnStyle?.backgroundColor ?? "",
      buttonBorderWidth: btnStyle?.borderTopWidth ?? "",
      linkCount: links.length,
      minLinkHeight: links.length > 0 ? Math.min(...links.map((a) => a.getBoundingClientRect().height)) : 0,
    };
  });

  assert.equal(opened.isOpen, true, "clicking summary must open the native details popover");
  assert.equal(opened.panelPosition, "absolute", "open popover panel must be positioned as an overlay");
  assert.equal(opened.mainTop, closed.mainTop, "opening the popover must not shift <main> down");
  assert.ok(opened.scroll <= opened.client + 1, `open popover overflows at 390px: ${opened.scroll} > ${opened.client}`);
  assert.ok(opened.selectHeight >= 44, `language select is ${opened.selectHeight}px tall, below 44px`);
  assert.ok(opened.buttonHeight >= 44, `submit button is ${opened.buttonHeight}px tall, below 44px`);
  assert.notEqual(opened.buttonBg, "rgba(0, 0, 0, 0)", "submit button must have a surface fill");
  assert.notEqual(opened.buttonBorderWidth, "0px", "submit button must have a visible border");
  assert.equal(opened.linkCount, 6, "all 6 theme links must be present in the popover");
  assert.ok(opened.minLinkHeight >= 44, `theme link target is ${opened.minLinkHeight}px tall, below 44px`);
  await page.close();

  // Authenticated family route: popover trigger must not collide with .nav-drawer or shift <main>.
  const overviewIndex = RENDERS.findIndex((r) => r.name === "overview");
  assert.ok(overviewIndex >= 0, "the overview render is missing");
  const authPage = await open(overviewIndex, { width: 390, height: 844 });
  const authBefore = await authPage.evaluate(() => {
    const rect = (el) => {
      if (!el) return null;
      const r = el.getBoundingClientRect();
      return { top: r.top, bottom: r.bottom, left: r.left, right: r.right };
    };
    return {
      mainTop: document.querySelector("main")?.getBoundingClientRect().top ?? 0,
      drawer: rect(document.querySelector("header.bar .nav-drawer > summary")),
      prefs: rect(document.querySelector("header.bar .prefs-menu > summary")),
    };
  });
  assert.ok(authBefore.drawer && authBefore.prefs, "authenticated mobile header has both nav-drawer and prefs-menu");
  const overlapsHorizontally =
    authBefore.drawer.left < authBefore.prefs.right && authBefore.prefs.left < authBefore.drawer.right;
  const overlapsVertically =
    authBefore.drawer.top < authBefore.prefs.bottom && authBefore.prefs.top < authBefore.drawer.bottom;
  assert.equal(overlapsHorizontally && overlapsVertically, false, "nav-drawer and prefs-menu triggers must not collide");

  await authPage.click("header.bar .prefs-menu > summary");
  await authPage.evaluate(() => new Promise((resolve) => requestAnimationFrame(() => resolve(undefined))));
  const authAfter = await authPage.evaluate(() => ({
    mainTop: document.querySelector("main")?.getBoundingClientRect().top ?? 0,
    scroll: document.documentElement.scrollWidth,
    client: document.documentElement.clientWidth,
  }));
  assert.equal(authAfter.mainTop, authBefore.mainTop, "opening popover on authenticated route must not shift <main>");
  assert.ok(authAfter.scroll <= authAfter.client + 1, `authenticated open popover overflows: ${authAfter.scroll} > ${authAfter.client}`);
  await authPage.close();
});