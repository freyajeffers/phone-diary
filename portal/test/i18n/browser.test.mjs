// @ts-check
// The internationalization gate, in a real browser.
//
// The unit suite (`../i18n.test.mjs`) asserts what the catalog, the negotiator and the
// stylesheet say. This layer asserts what an engine *does* with them, because three of the
// claims Phase 20 makes cannot be read out of source:
//
//   1. **A page in another language is still a passable page.** Every render is laid out at
//      320px, in Spanish and in the right-to-left probe, and submitted to the same WCAG 2.2
//      AA rule set the accessibility gate uses. A translation that pushes a control under
//      44px, or a longer sentence that lowers a contrast pair onto another surface, is a
//      violation here and nowhere else.
//   2. **The portal's own script is not what makes it accessible.** Requests for the
//      portal's JavaScript are aborted before the page loads, so axe judges the document a
//      parent gets from the server. (axe itself still executes: it *is* the instrument. What
//      is withheld is the portal's script — which is the thing the zero-JS promise is
//      about.) A canary script proves the block works rather than being assumed to.
//   3. **A right-to-left page mirrors rather than being a left-to-right page with Arabic
//      in it.** The `.notice` rule carries its accent on `border-inline-start`, which is a
//      physical left edge in English and a physical right edge in Arabic. That swap is
//      asserted as a computed value, so a `border-left` reintroduced anywhere in the shared
//      rule fails here — not in a screenshot somebody has to notice.
//
// Two negative controls run first and prove the gate can fail: a document whose content
// overflows 320px must be reported, and a button with no name must be refused by axe.

import assert from "node:assert/strict";
import http from "node:http";
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import { dirname, join } from "node:path";
import { after, before, test } from "node:test";

import { runWithLocale } from "../../src/i18n/index.js";
import { CSS, layout, signInPage, signOutPage } from "../../src/views.js";
import { launchBrowser } from "../a11y/browser.mjs";

const TAGS = ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22a", "wcag22aa"];

const require = createRequire(import.meta.url);
const axeSource = readFileSync(join(dirname(require.resolve("axe-core")), "axe.min.js"), "utf8");

/** The script whose absence the gate is about. Never served: the request is aborted. */
const CANARY = "/assets/pd-canary.js";

const CSRF = "csrf-token";
const EMAIL = "parent@example.com";

/**
 * One localized page: a body renderer run inside a locale, wrapped in the frame that same
 * locale writes. Both halves are called here rather than read from `a11y/pages.mjs`
 * because that list is rendered once, at import time, in whatever locale the process
 * happens to be in — and a translated frame is exactly what this layer checks.
 *
 * @param {string} locale
 * @param {() => string} body
 */
function page(locale, body) {
  return runWithLocale(locale, () =>
    layout({
      title: "Phone Diary",
      body: body(),
      email: EMAIL,
      familyId: "fam1",
      current: "overview",
      pendingAsksCount: 2,
      // A canary the gate can watch: if the request block failed, this sets a global and
      // every locale assertion below says so instead of quietly measuring a page that ran
      // the very script the zero-JS promise is about.
      scripts: `<script src="${CANARY}"></script>`,
    }),
  );
}

/** The pages every locale is judged on: the sign-in form, and a notice-bearing page. */
const PAGES = [
  {
    name: "sign-in",
    // A notice, because `.notice` is the rule whose accent edge is inline-start: its
    // presence is what makes the mirroring assertion measurable.
    render: (/** @type {string} */ locale) =>
      page(locale, () => signInPage({ csrf: CSRF, notice: "Saved." })),
  },
  {
    name: "sign-out",
    render: (/** @type {string} */ locale) =>
      page(locale, () => signOutPage({ csrf: CSRF, email: EMAIL })),
  },
];

/** Two renders per locale, plus the frames they are wrapped in. */
const LOCALES = [
  { tag: "en", dir: "ltr" },
  { tag: "es", dir: "ltr" },
  { tag: "ar-XB", dir: "rtl" },
];

const CONTROL_OVERFLOW =
  '<!doctype html><html lang="en" dir="ltr"><head><meta charset="utf-8">' +
  '<meta name="viewport" content="width=device-width, initial-scale=1"><title>control</title>' +
  '<style>body{margin:0}div{width:900px;height:20px}</style></head>' +
  "<body><main><h1>control</h1><div></div></main></body></html>";

const CONTROL_BUTTON =
  '<!doctype html><html lang="en" dir="ltr"><head><meta charset="utf-8">' +
  '<meta name="viewport" content="width=device-width, initial-scale=1"><title>control</title></head>' +
  "<body><main><h1>control</h1><button></button></main></body></html>";

/** @type {import("puppeteer-core").Browser} */
let browser;

/** @type {http.Server} */
let server;

/** @type {string} */
let origin;

/** The documents this run serves, in order. @type {string[]} */
const documents = [];

before(async () => {
  for (const locale of LOCALES) {
    for (const entry of PAGES) documents.push(entry.render(locale.tag));
  }
  server = http.createServer((req, res) => {
    const path = new URL(req.url ?? "/", "http://127.0.0.1").pathname;
    if (path === "/assets/portal.css") {
      res.writeHead(200, { "content-type": "text/css; charset=utf-8" });
      return res.end(CSS);
    }
    if (path === "/assets/pd-canary.js") {
      // Reached only when the block failed: the canary says so loudly.
      res.writeHead(200, { "content-type": "text/javascript; charset=utf-8" });
      return res.end("window.__pdScriptRan = true;");
    }
    if (path === "/control/overflow") {
      res.writeHead(200, { "content-type": "text/html; charset=utf-8" });
      return res.end(CONTROL_OVERFLOW);
    }
    if (path === "/control/button-name") {
      res.writeHead(200, { "content-type": "text/html; charset=utf-8" });
      return res.end(CONTROL_BUTTON);
    }
    if (path.startsWith("/page/")) {
      const index = Number(path.slice("/page/".length));
      if (Number.isInteger(index) && index >= 0 && index < documents.length) {
        res.writeHead(200, { "content-type": "text/html; charset=utf-8" });
        return res.end(documents[index]);
      }
    }
    res.writeHead(404, { "content-type": "text/plain; charset=utf-8" });
    res.end("not found");
  });
  await new Promise((resolve) => server.listen(0, "127.0.0.1", () => resolve(undefined)));
  const address = server.address();
  if (address === null || typeof address === "string") throw new Error("the gate needs a TCP port");
  origin = `http://127.0.0.1:${address.port}`;
  browser = await launchBrowser();
});

after(async () => {
  await browser?.close();
  await new Promise((resolve) => server?.close(resolve));
});

/**
 * Load a page at phone width with the portal's own script blocked.
 *
 * The canary is injected into every served document by the frame's `scripts` slot only
 * when a test asks for it; instead, the request interception aborts `CANARY` wherever it
 * appears, and `assertScriptBlocked` proves nothing ran.
 *
 * @param {string} path
 */
async function open(path) {
  const tab = await browser.newPage();
  await tab.setViewport({ width: 320, height: 800, deviceScaleFactor: 1 });
  await tab.setRequestInterception(true);
  tab.on("request", (request) => {
    if (request.url().endsWith(CANARY)) void request.abort();
    else void request.continue();
  });
  await tab.goto(`${origin}${path}`, { waitUntil: "load" });
  return tab;
}

/**
 * Run axe on the loaded document.
 * @param {import("puppeteer-core").Page} tab
 */
async function analyse(tab) {
  await tab.evaluate(axeSource);
  return tab.evaluate(
    (tags) =>
      // @ts-expect-error axe is injected above, as a global, from its own bundle
      window.axe.run(document, { runOnly: { type: "tag", values: tags }, resultTypes: ["violations"] }),
    TAGS,
  );
}

/**
 * What a page looks like to a person: its declared language and direction, whether it
 * overflows the phone it is on, and the physical edges its accent is painted on.
 *
 * `border-unset` is reported as 0 by `getComputedStyle`, so a rule that names no edge
 * cannot look like a mirrored one.
 *
 * @param {import("puppeteer-core").Page} tab
 */
async function metrics(tab) {
  return tab.evaluate(() => {
    const root = document.documentElement;
    const notice = document.querySelector(".notice");
    const noticeStyle = notice ? getComputedStyle(notice) : null;
    return {
      lang: root.lang,
      dir: root.dir,
      scrollWidth: root.scrollWidth,
      clientWidth: root.clientWidth,
      noticeBorderLeft: noticeStyle ? parseFloat(noticeStyle.borderLeftWidth) : null,
      noticeBorderRight: noticeStyle ? parseFloat(noticeStyle.borderRightWidth) : null,
      buttons: [...document.querySelectorAll("button")].map((element) => {
        const box = element.getBoundingClientRect();
        return { plain: element.classList.contains("plain"), height: box.height, width: box.width };
      }),
      canary: typeof (/** @type {any} */ (window).__pdScriptRan) === "undefined" ? "blocked" : "ran",
    };
  });
}

/**
 * Whether a document is wider than the phone it is read on.
 *
 * One pixel of slack: a fractional layout can round a 320px viewport to 320.33, and a gate
 * that failed on rounding would be a gate people learn to ignore.
 * @param {{scrollWidth: number, clientWidth: number}} measured
 */
const overflows = (measured) => measured.scrollWidth > measured.clientWidth + 1;

// ---------------------------------------------------------------------------
// The gate can fail
// ---------------------------------------------------------------------------

test("negative control: a 900px row overflows a 320px phone", async () => {
  const tab = await open("/control/overflow");
  try {
    assert.equal(overflows(await metrics(tab)), true, "the overflow check must see a wider-than-phone row");
  } finally {
    await tab.close();
  }
});

test("negative control: axe refuses a button with no name while the portal's script is blocked", async () => {
  const tab = await open("/control/button-name");
  try {
    const result = await analyse(tab);
    assert.ok(result.violations.some((/** @type {{id: string}} */ v) => v.id === "button-name"));
  } finally {
    await tab.close();
  }
});

// ---------------------------------------------------------------------------
// Every page, every locale
// ---------------------------------------------------------------------------

for (const [localeIndex, locale] of LOCALES.entries()) {
  for (const [pageIndex, entry] of PAGES.entries()) {
    const index = localeIndex * PAGES.length + pageIndex;

    test(`i18n: ${entry.name} in ${locale.tag} is one page, in that language, at phone width`, async () => {
      const tab = await open(`/page/${index}`);
      try {
        const measured = await metrics(tab);
        assert.equal(measured.lang, locale.tag, "the document must say which language it is in");
        assert.equal(measured.dir, locale.dir, `${locale.tag} must declare dir="${locale.dir}"`);
        assert.equal(measured.canary, "blocked", "the portal's own script must not have run");
        assert.equal(
          overflows(measured),
          false,
          `${entry.name} in ${locale.tag} overflows 320px (${measured.scrollWidth} > ${measured.clientWidth})`,
        );
      } finally {
        await tab.close();
      }
    });

    test(`i18n: ${entry.name} in ${locale.tag} passes WCAG 2.2 AA without the portal's script`, async () => {
      const tab = await open(`/page/${index}`);
      try {
        const result = await analyse(tab);
        const described = result.violations
          .map(
            (/** @type {{id: string, impact: string, nodes: {target: string[]}[]}} */ violation) =>
              `${violation.id} [${violation.impact}] ${violation.nodes.map((node) => node.target.join(" ")).join(" | ")}`,
          )
          .join("\n");
        assert.ok(result.passes.length > 0, `${entry.name} in ${locale.tag}: axe ran no rules`);
        assert.equal(result.violations.length, 0, `${entry.name} in ${locale.tag}\n${described}`);
      } finally {
        await tab.close();
      }
    });
  }
}

// ---------------------------------------------------------------------------
// The direction the page is drawn in
// ---------------------------------------------------------------------------

test("the accent edge follows the direction, not the left side of the screen", async () => {
  const english = await open(`/page/0`);
  const arabic = await open(`/page/${(LOCALES.length - 1) * PAGES.length}`);
  try {
    const ltr = await metrics(english);
    const rtl = await metrics(arabic);
    assert.equal(ltr.noticeBorderLeft, 3, "the English notice's accent is its left edge");
    assert.equal(ltr.noticeBorderRight, 0);
    assert.equal(rtl.noticeBorderLeft, 0, "a border-left reintroduced in the shared rule would land here");
    assert.equal(rtl.noticeBorderRight, 3, "the mirrored notice's accent is its right edge");
  } finally {
    await english.close();
    await arabic.close();
  }
});

// A text-style control (`.plain`) is a link with a submit button's clothes: WCAG 2.2's
// target-size rule exempts it when its spacing is sufficient, and axe measured that above.
// The controls a person is meant to press are the ones held to the 44px floor here — a
// Spanish sentence is longer than its English original, and a button that grew a word must
// not have answered by shrinking.
for (const locale of ["es", "ar-XB"]) {
  test(`a translated control is still a 44px target (${locale})`, async () => {
    const index = LOCALES.findIndex((entry) => entry.tag === locale) * PAGES.length;
    const tab = await open(`/page/${index}`);
    try {
      const measured = await metrics(tab);
      const primary = measured.buttons.filter((button) => !button.plain);
      assert.ok(primary.length > 0, `${locale}: the page has no primary control to measure`);
      for (const button of primary) {
        assert.ok(button.height >= 44, `${locale}: a translated button shrank to ${button.height}px`);
        assert.ok(button.width >= 44, `${locale}: a translated button shrank to ${button.width}px wide`);
      }
    } finally {
      await tab.close();
    }
  });
}
