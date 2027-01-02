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

test("opening the mobile nav drawer does not obscure focused subnav links at 375x667", async () => {
  // WCAG 2.2 SC 2.4.11 (Focus Not Obscured — Minimum): the zero-JS <details> drawer stays
  // open when keyboard focus tabs into <main>, so the panel must sit in normal document
  // flow above <main> rather than floating over .subnav links.
  const index = RENDERS.findIndex((render) => render.name === "device");
  assert.ok(index >= 0, "the device render is missing");
  const page = await open(index, { width: 375, height: 667 });

  await page.click("header.bar .nav-drawer > summary");
  await page.evaluate(() => new Promise((resolve) => requestAnimationFrame(() => resolve(undefined))));

  const state = await page.evaluate(() => {
    const drawer = document.querySelector("header.bar .nav-drawer");
    const nav = document.querySelector("header.bar .nav-drawer nav");
    const subnavLinks = document.querySelectorAll(".subnav a");
    return {
      open: Boolean(drawer && drawer.hasAttribute("open")),
      navPosition: nav ? getComputedStyle(nav).position : "",
      subnavCount: subnavLinks.length,
      scrollWidth: document.documentElement.scrollWidth,
      clientWidth: document.documentElement.clientWidth,
    };
  });
  assert.equal(state.open, true, "clicking the drawer summary must open .nav-drawer");
  assert.equal(state.navPosition, "static", "the open drawer panel must stay in normal flow");
  assert.ok(state.subnavCount > 0, "the device render must have .subnav links");
  assert.ok(
    state.scrollWidth <= state.clientWidth + 1,
    `open mobile drawer overflows horizontally (${state.scrollWidth}px in ${state.clientWidth}px)`,
  );

  // Tab from the open drawer's <summary> through the header and across every .subnav link.
  /** @type {Set<string>} */
  const visited = new Set();
  for (let step = 0; step < 60 && visited.size < state.subnavCount; step += 1) {
    await page.keyboard.press("Tab");
    const check = await page.evaluate(() => {
      const active = document.activeElement;
      if (!active || !active.matches(".subnav a")) return null;
      const nav = document.querySelector("header.bar .nav-drawer nav");
      if (!nav) throw new Error("missing header.bar .nav-drawer nav");
      const linkRect = active.getBoundingClientRect();
      const navRect = nav.getBoundingClientRect();
      const intersects =
        linkRect.left < navRect.right &&
        linkRect.right > navRect.left &&
        linkRect.top < navRect.bottom &&
        linkRect.bottom > navRect.top;
      return {
        href: active.getAttribute("href") ?? "",
        text: active.textContent?.trim() ?? "",
        intersects,
        linkTop: Math.round(linkRect.top),
        navBottom: Math.round(navRect.bottom),
      };
    });
    if (!check) continue;
    visited.add(`${check.href}|${check.text}`);
    assert.equal(
      check.intersects,
      false,
      `focused .subnav link "${check.text}" (top=${check.linkTop}) intersects open .nav-drawer nav (bottom=${check.navBottom})`,
    );
  }
  assert.equal(
    visited.size,
    state.subnavCount,
    `expected keyboard Tab to reach all ${state.subnavCount} .subnav links, reached ${visited.size}`,
  );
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