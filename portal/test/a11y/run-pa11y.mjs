// @ts-check
import assert from "node:assert/strict";

import pa11y from "pa11y";

import { launchBrowser } from "./browser.mjs";
import { RENDERS } from "./pages.mjs";
import { PA11Y_CONFIG } from "./pa11y-options.mjs";
import { serveRenders } from "./serve.mjs";

// Layer 3's command-line runner. The options are loaded from pa11y.config.json through
// pa11y-options.mjs so CI and the node:test suite cannot silently disagree about the
// WCAG standard, warning policy, timeout, or ignore list.
const externalBase = String(process.env.A11Y_BASE_URL ?? "").replace(/\/+$/, "");
const appBase = String(process.env.A11Y_APP_BASE_URL ?? "").replace(/\/+$/, "");

/** @param {string} base @param {number} index */
const pageUrl = (base, index) => `${base}/page/${index}`;
/** @param {string} base @param {string} path */
const controlUrl = (base, path) => `${base}${path}`;

/**
 * @param {string} url
 * @param {import("puppeteer-core").Browser} browser
 */
async function audit(url, browser) {
  return pa11y(url, { ...PA11Y_CONFIG, browser });
}

/** @param {import("pa11y").Result} result */
function errorsOf(result) {
  return result.issues.filter((issue) => issue.type === "error");
}

/** @param {import("pa11y").Result} result */
function warningsOf(result) {
  return result.issues.filter((issue) => issue.type === "warning");
}

/** @param {import("pa11y").Issue[]} issues */
function describe(issues) {
  return issues
    .map((issue) => `${issue.code} ${issue.selector}: ${issue.message}`)
    .join("\n");
}

async function main() {
  /** @type {Awaited<ReturnType<typeof serveRenders>>|null} */
  let site = null;
  /** @type {import("puppeteer-core").Browser|null} */
  let browser = null;
  const base = externalBase || (site = await serveRenders()).url(0).replace(/\/page\/0$/, "");
  let failures = 0;

  try {
    browser = await launchBrowser();
    console.log(`Pa11y ${PA11Y_CONFIG.standard}: ${RENDERS.length} Portal renders at ${base}`);
    if (PA11Y_CONFIG.ignore.length !== 0) {
      console.log(`Pa11y documented ignores: ${PA11Y_CONFIG.ignore.join(", ")}`);
    } else {
      console.log("Pa11y documented ignores: none");
    }

    for (const [index, render] of RENDERS.entries()) {
      try {
        const result = await audit(pageUrl(base, index), browser);
        const errors = errorsOf(result);
        const warnings = warningsOf(result);
        if (warnings.length) {
          console.warn(`${render.name}: ${warnings.length} Pa11y warning(s)`);
        }
        if (errors.length) {
          failures += 1;
          console.error(`${render.name}: ${errors.length} Pa11y error(s)\n${describe(errors)}`);
        }
      } catch (error) {
        failures += 1;
        console.error(`${render.name}: Pa11y could not audit the page`, error);
      }
    }

    if (appBase) {
      const result = await audit(`${appBase}/sign-in`, browser);
      const errors = errorsOf(result);
      const warnings = warningsOf(result);
      if (warnings.length) console.warn(`Portal app sign-in: ${warnings.length} Pa11y warning(s)`);
      if (errors.length) {
        failures += 1;
        console.error(`Portal app sign-in: ${errors.length} Pa11y error(s)\n${describe(errors)}`);
      }
    }

    // A green runner must be able to detect the defect class it claims to gate. This
    // control is served by the same local Portal fixture service as the real renders.
    const negative = await audit(controlUrl(base, "/control/image-alt"), browser);
    assert.ok(
      errorsOf(negative).some((issue) => issue.code === "image-alt"),
      `Pa11y negative control did not report image-alt: ${JSON.stringify(negative.issues.map((issue) => issue.code))}`,
    );

    if (failures !== 0) {
      throw new Error(`Pa11y failed on ${failures} Portal render(s)`);
    }
    const appSummary = appBase ? " + Portal app /sign-in" : "";
    console.log(`Pa11y ${PA11Y_CONFIG.standard}: PASS (${RENDERS.length} renders${appSummary}, errors=0)`);
  } finally {
    await browser?.close();
    await site?.close();
  }
}

main().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
