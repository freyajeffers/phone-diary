// @ts-check
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import { dirname, join } from "node:path";
import { after, before, test } from "node:test";

import { classifyAxeViolations } from "./axe-gate.mjs";
import { launchBrowser } from "./browser.mjs";
import { RENDERS } from "./pages.mjs";
import { serveRenders } from "./serve.mjs";

// Layer 2 of the accessibility gate: axe-core, in a real browser.
//
// The offline audit (`../a11y-csp-audit.test.mjs`) reads the markup as text: it can see an
// `onclick=` or a missing `<label>`, and it cannot see anything that depends on the page
// being laid out — contrast measured against the pixels behind the text, a target that is
// too small, focus order, an element hidden by CSS. axe runs in the engine the parent is
// actually using, against the stylesheet the portal actually serves, and holds every
// rendered page to the WCAG 2.1 A/AA rule set. A contrast regression in one of the five
// themes is caught here or nowhere.
//
// Scoped to the WCAG tags rather than axe's whole catalogue: `best-practice` rules are
// opinions (a landmark on every fragment, a heading order for its own sake) and this
// product already has an audit for the ones it agrees with. The tags are explicit so an
// axe upgrade cannot quietly add a rule the gate never agreed to.
const TAGS = ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa", "wcag22a"];
const externalBase = String(process.env.A11Y_BASE_URL ?? "").replace(/\/+$/, "");
const appBase = String(process.env.A11Y_APP_BASE_URL ?? "").replace(/\/+$/, "");

const require = createRequire(import.meta.url);
const axeSource = readFileSync(join(dirname(require.resolve("axe-core")), "axe.min.js"), "utf8");

/** @type {import("puppeteer-core").Browser} */
let browser;
/** @type {Awaited<ReturnType<typeof serveRenders>>|undefined} */
let site;

before(async () => {
  site = externalBase ? undefined : await serveRenders();
  browser = await launchBrowser();
});

/** @param {number} index */
function pageUrl(index) {
  return externalBase ? `${externalBase}/page/${index}` : site?.url(index) ?? "";
}

/** @param {string} path */
function controlUrl(path) {
  return externalBase ? `${externalBase}${path}` : site?.control(path) ?? "";
}

after(async () => {
  await browser?.close();
  await site?.close();
});

/**
 * Run axe on whatever is loaded in this page and hand back the violations.
 *
 * The rule set is resolved inside the browser, so the assertion below is about axe's own
 * result and not about a translation of it.
 *
 * @param {import("puppeteer-core").Page} page
 */
async function analyse(page) {
  // Notices use a short opacity-in animation. Wait for it before measuring contrast;
  // otherwise axe samples the transient composited colour rather than the shipped ink.
  await page.evaluate(() =>
    Promise.race([
      Promise.all(document.getAnimations().map((animation) => animation.finished.catch(() => undefined))),
      new Promise((resolve) => setTimeout(resolve, 500)),
    ]),
  );
  await page.evaluate(axeSource);
  return page.evaluate(
    (tags) =>
      // @ts-expect-error axe is injected above, as a global, from its own bundle
      window.axe.run(document, { runOnly: { type: "tag", values: tags }, resultTypes: ["violations"] }),
    TAGS,
  );
}

/**
 * One line per violation, naming the rule, its impact and the first few elements, because
 * a failing gate is read in a terminal and "3 violations" is not actionable.
 *
 * @param {{id: string, impact: string, help: string, nodes: {target: string[]}[]}[]} violations
 */
function describe(violations) {
  return violations
    .map((violation) => {
      const where = violation.nodes
        .slice(0, 3)
        .map((node) => node.target.join(" "))
        .join(" | ");
      return `${violation.id} [${violation.impact}] ${violation.help} — ${where}`;
    })
    .join("\n");
}

/** @param {string} page @param {{nonBlocking: object[], baselined: object[], unbaselined: object[]}} verdict */
function reportNonBlocking(page, verdict) {
  if (verdict.nonBlocking.length === 0) return;
  console.warn(
    `${page}: ${verdict.nonBlocking.length} non-blocking axe finding(s); ` +
    `${verdict.baselined.length} baselined, ${verdict.unbaselined.length} not baselined\n` +
    describe(verdict.nonBlocking),
  );
}

for (const [index, render] of RENDERS.entries()) {
  test(`axe: ${render.name}`, async () => {
    const page = await browser.newPage();
    try {
      await page.goto(pageUrl(index), { waitUntil: "load" });
      const result = await analyse(page);
      // A page axe checked nothing on would pass every rule by checking nothing.
      assert.ok(result.passes.length > 0, `${render.name}: axe ran no rules at all`);
      const verdict = classifyAxeViolations(render.name, result.violations);
      reportNonBlocking(render.name, verdict);
      assert.equal(
        verdict.blocking.length,
        0,
        `${render.name}: ${verdict.blocking.length} serious/critical WCAG violation(s)\n${describe(verdict.blocking)}`,
      );
    } finally {
      await page.close();
    }
  });
}

// Contrast is a property of a pair of tokens, and the same page in another theme is a
// different set of colours. `theme-tokens.test.mjs` measures all 170 pairs arithmetically;
// this measures one content-heavy page in each of the five themes in the engine, which is
// where a token applied to the wrong surface — quiet ink on a raised card, say — shows up
// as a ratio the browser computed rather than one a test intended.
const THEMES = ["theme-light", "theme-dark", "theme-oled", "theme-hc-light", "theme-hc-dark"];
// Three pages, because the tinted surfaces are where a token lands on the wrong ink: the
// device page carries a warning notice, the refused policy a failure one, the session list
// a success one. A page with none of them would let all three washes go unmeasured.
const THEMED_PAGES = ["device", "policy with a refused publish", "sessions"];

for (const theme of THEMES) {
  test(`axe: three pages in ${theme}`, async () => {
    const failures = [];
    for (const name of THEMED_PAGES) {
      const page = await browser.newPage();
      try {
        const index = RENDERS.findIndex((render) => render.name === name);
        assert.ok(index >= 0, `the theme sweep names a page that is not in RENDERS: ${name}`);
        await page.goto(pageUrl(index), { waitUntil: "load" });
        await page.evaluate((className) => {
          document.documentElement.className = className;
        }, theme);
        // Wait for anything the class change started. A contrast rule measured halfway
        // through a transition measures an ink nobody ships — that is exactly how the theme
        // switcher's own colour fade was reported as a violation. The race is bounded so an
        // animation that never finishes cannot hang the gate.
        await page.evaluate(() =>
          Promise.race([
            Promise.all(document.getAnimations().map((animation) => animation.finished.catch(() => undefined))),
            new Promise((resolve) => setTimeout(resolve, 400)),
          ]),
        );
        const result = await analyse(page);
        const verdict = classifyAxeViolations(name, result.violations);
        reportNonBlocking(`${name} (${theme})`, verdict);
        if (verdict.blocking.length) {
          failures.push(`${name}: ${verdict.blocking.length} serious/critical WCAG violation(s)\n${describe(verdict.blocking)}`);
        }
      } finally {
        await page.close();
      }
    }
    assert.deepEqual(failures, [], `${theme}\n${failures.join("\n")}`);
  });
}

// The rule a gate is only worth having if it can fail: a hand-made page with the same
// defect class the audit's own negative controls use must produce a violation here.
test("negative control: axe catches a button with no name", async () => {
  const page = await browser.newPage();
  try {
    await page.goto(controlUrl("/control/button-name"), { waitUntil: "load" });
    const result = await analyse(page);
    const verdict = classifyAxeViolations("control/button-name", result.violations);
    assert.ok(
      verdict.blocking.some((violation) => violation.id === "button-name"),
      "axe gate should refuse a button with no accessible name",
    );
  } finally {
    await page.close();
  }
});

if (appBase) {
  test("Compose app: the real Portal sign-in route passes axe", async () => {
    const page = await browser.newPage();
    try {
      await page.goto(`${appBase}/sign-in`, { waitUntil: "load" });
      const result = await analyse(page);
      assert.ok(result.passes.length > 0, "the real Portal route ran no axe rules");
      const verdict = classifyAxeViolations("compose-app/sign-in", result.violations);
      reportNonBlocking("compose-app/sign-in", verdict);
      assert.equal(
        verdict.blocking.length,
        0,
        `compose-app/sign-in: ${verdict.blocking.length} serious/critical WCAG violation(s)\n${describe(verdict.blocking)}`,
      );
    } finally {
      await page.close();
    }
  });
}
