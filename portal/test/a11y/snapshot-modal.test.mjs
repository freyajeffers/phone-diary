// @ts-check
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import { dirname, join } from "node:path";
import { after, before, test } from "node:test";

import { launchBrowser } from "./browser.mjs";
import { serveModalFixture } from "./modal-fixture.mjs";

// The overlay's own accessibility gate: axe-core, in a real Chromium, on the real diary
// page with the real dialog shell, the real overlay script and the real fragment route —
// in the states a parent actually meets: the modal shut, the modal open with the layout
// preview inside it, and the same open dialog switched to the bounds rendering.
//
// The portal's layer 2 (`axe.test.mjs`) audits static renders with an empty `/assets/*`
// script. It proves the markup is clean; it cannot prove the overlay is, because the
// overlay's accessible name, its focus order and the fragment it injects only exist once
// the script has run. This file is the behaviour half of the same claim, and it fails the
// build if any state has a violation.
const TAGS = ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa", "wcag22a"];

const require = createRequire(import.meta.url);
const axeSource = readFileSync(join(dirname(require.resolve("axe-core")), "axe.min.js"), "utf8");

const DIARY = "/diary";

const THEMES = ["theme-light", "theme-dark", "theme-oled", "theme-hc-light", "theme-hc-dark"];

/** @type {import("puppeteer-core").Browser} */
let browser;
/** @type {Awaited<ReturnType<typeof serveModalFixture>>} */
let site;

/** @typedef {{ id: string, impact: string, help: string, nodes: { target: string[] }[] }[]} Violations */

/**
 * Run axe on whatever is loaded in this page and hand back the violations, plus the pass
 * count so a run that checked nothing cannot be reported as a pass.
 *
 * @param {import("puppeteer-core").Page} page
 * @returns {Promise<{passes: number, violations: Violations}>}
 */
async function analyse(page) {
  // Notices fade in; sample the settled page, not the transient composited colour.
  await page.evaluate(() =>
    Promise.race([
      Promise.all(document.getAnimations().map((animation) => animation.finished.catch(() => undefined))),
      new Promise((resolve) => setTimeout(resolve, 400)),
    ]),
  );
  await page.evaluate(axeSource);
  const result = await page.evaluate(
    (tags) =>
      // @ts-expect-error axe is injected above, as a global, from its own bundle
      window.axe.run(document, { runOnly: { type: "tag", values: tags }, resultTypes: ["violations"] }),
    TAGS,
  );
  return { passes: result.passes.length, violations: result.violations };
}

/**
 * One line per violation, naming the rule, its impact and the first few elements, because a
 * failing gate is read in a terminal and "3 violations" is not actionable.
 *
 * @param {Violations} violations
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

/**
 * Open the overlay and wait until the fragment has been injected and the dialog has been
 * named from it. Waiting on the DOM rather than on a fixed delay is what keeps this test
 * honest: a slow fragment must fail the wait, not be audited while it still says Loading.
 *
 * @param {import("puppeteer-core").Page} page
 */
async function openOverlay(page) {
  await page.click('a[data-snapshot-open]');
  await page.waitForFunction(
    () => {
      const dialog = document.querySelector("dialog.snapshot-modal");
      return Boolean(
        dialog?.open &&
          dialog.querySelector("[data-snapshot-body] h1#snapshot-modal-title") &&
          dialog.querySelector("[data-snapshot-close]"),
      );
    },
    { timeout: 10_000 },
  );
}

before(async () => {
  site = await serveModalFixture();
  browser = await launchBrowser();
});

after(async () => {
  await browser?.close();
  await site?.close();
});

test("axe: diary with the snapshot modal closed", async () => {
  const page = await browser.newPage();
  try {
    await page.goto(site.url(DIARY), { waitUntil: "load" });
    const result = await analyse(page);
    assert.ok(result.passes > 0, "axe ran no rules at all");
    assert.equal(
      result.violations.length,
      0,
      `modal closed: ${result.violations.length} WCAG violation(s)\n${describe(result.violations)}`,
    );
  } finally {
    await page.close();
  }
});

test("axe: diary with the snapshot modal open", async () => {
  const page = await browser.newPage();
  try {
    await page.goto(site.url(DIARY), { waitUntil: "load" });
    await openOverlay(page);
    const result = await analyse(page);
    assert.ok(result.passes > 0, "axe ran no rules at all");
    assert.equal(
      result.violations.length,
      0,
      `modal open: ${result.violations.length} WCAG violation(s)\n${describe(result.violations)}`,
    );
  } finally {
    await page.close();
  }
});

test("axe: diary with the snapshot modal open in bounds mode", async () => {
  const page = await browser.newPage();
  try {
    await page.goto(site.url(DIARY), { waitUntil: "load" });
    await openOverlay(page);
    // The mode switch is the second way the fragment's content changes inside the open
    // dialog, so it is audited too: a style or a label that only exists in bounds mode
    // would otherwise hide behind the schematic render.
    await page.click('a[data-snapshot-open][href*="mode=bounds"]');
    await page.waitForFunction(
      () =>
        document.querySelector("dialog.snapshot-modal[open] .screen-preview-svg")?.classList.contains(
          "screen-preview-bounds",
        ) ?? false,
      { timeout: 10_000 },
    );
    const result = await analyse(page);
    assert.equal(
      result.violations.length,
      0,
      `modal open, bounds mode: ${result.violations.length} WCAG violation(s)\n${describe(result.violations)}`,
    );
  } finally {
    await page.close();
  }
});

test("axe: diary with the snapshot modal open at phone width", async () => {
  const page = await browser.newPage();
  try {
    await page.setViewport({ width: 360, height: 780 });
    await page.goto(site.url(DIARY), { waitUntil: "load" });
    await openOverlay(page);
    const result = await analyse(page);
    assert.equal(
      result.violations.length,
      0,
      `modal open at 360px: ${result.violations.length} WCAG violation(s)\n${describe(result.violations)}`,
    );
    // The overlay must fit the window it is in: a dialog taller than the viewport, or one
    // wider than it, is a usable page that a parent cannot dismiss without scrolling the
    // page behind it. The panel scrolls; the dialog box does not leave the window.
    const geometry = await page.evaluate(() => {
      const dialog = document.querySelector("dialog.snapshot-modal");
      const box = dialog?.getBoundingClientRect();
      return {
        width: box?.width ?? 0,
        height: box?.height ?? 0,
        left: box?.left ?? 0,
        top: box?.top ?? 0,
        viewportWidth: window.innerWidth,
        viewportHeight: window.innerHeight,
      };
    });
    assert.ok(
      geometry.left >= 0 && geometry.top >= 0,
      `the modal must be inside the window: ${JSON.stringify(geometry)}`,
    );
    assert.ok(
      geometry.left + geometry.width <= geometry.viewportWidth + 1 &&
        geometry.top + geometry.height <= geometry.viewportHeight + 1,
      `the modal must not overflow the window: ${JSON.stringify(geometry)}`,
    );
  } finally {
    await page.close();
  }
});

test("axe: diary with the snapshot modal open in every theme", async () => {
  const page = await browser.newPage();
  try {
    await page.goto(site.url(DIARY), { waitUntil: "load" });
    await openOverlay(page);
    const failures = [];
    for (const theme of THEMES) {
      await page.evaluate((className) => {
        document.documentElement.className = className;
      }, theme);
      // A theme swap can start a colour transition; sample the settled page so a
      // mid-transition colour cannot hide a real contrast failure (or invent one).
      await page.evaluate(() =>
        Promise.race([
          Promise.all(document.getAnimations().map((animation) => animation.finished.catch(() => undefined))),
          new Promise((resolve) => setTimeout(resolve, 400)),
        ]),
      );
      const result = await analyse(page);
      if (result.violations.length) {
        failures.push(`${theme}: ${result.violations.length} WCAG violation(s)\n${describe(result.violations)}`);
      }
    }
    assert.deepEqual(failures, [], `modal open across themes\n${failures.join("\n")}`);
  } finally {
    await page.close();
  }
});

test("the overlay is one named dialog, labelled by its own heading, with a named close control", async () => {
  const page = await browser.newPage();
  try {
    await page.goto(site.url(DIARY), { waitUntil: "load" });
    await openOverlay(page);

    const state = await page.evaluate(() => {
      const dialog = document.querySelector("dialog.snapshot-modal");
      const labelledBy = dialog?.getAttribute("aria-labelledby") ?? "";
      const labelled = labelledBy
        ? [...document.querySelectorAll(`[id="${CSS.escape(labelledBy)}"]`)]
        : [];
      const close = dialog?.querySelector("[data-snapshot-close]");
      const title = dialog?.querySelector("h1#snapshot-modal-title");
      const box = close?.getBoundingClientRect();
      return {
        open: dialog?.open ?? false,
        modal: dialog?.getAttribute("aria-modal") ?? null,
        labelledBy,
        labelledCount: labelled.length,
        labelledText: labelled[0]?.textContent?.trim() ?? "",
        titleLevel: title?.tagName ?? null,
        closeName: close?.textContent?.trim() ?? "",
        closeVisible: box ? box.width > 0 && box.height > 0 : false,
        headings: [...(dialog?.querySelectorAll("h1, h2, h3") ?? [])].map((heading) => ({
          level: Number(heading.tagName[1]),
          text: heading.textContent?.trim().slice(0, 60) ?? "",
        })),
      };
    });

    assert.equal(state.open, true, "the overlay must be open when it is audited");
    assert.equal(state.labelledCount, 1, "aria-labelledby must resolve to exactly one element");
    assert.ok(state.labelledText.length > 0, "the dialog must have a non-empty accessible name");
    assert.equal(state.titleLevel, "H1", "the fragment's h1 is the dialog's name");
    assert.equal(state.modal, "true");
    assert.ok(state.closeVisible, "the close control must be visible, not just in the DOM");
    assert.ok(state.closeName.length > 0, "the close control needs an accessible name");
    // The heading is a document outline, not a pile of levels: the overlay opens on its h1
    // and then descends through h2/h3, never skipping a level and never re-opening the h1.
    assert.equal(state.headings[0]?.level, 1, "the overlay's first heading must be h1");
    for (let index = 1; index < state.headings.length; index += 1) {
      const previous = state.headings[index - 1].level;
      const current = state.headings[index].level;
      assert.ok(
        current <= previous + 1,
        `heading level jumps from h${previous} to h${current} in: ${JSON.stringify(state.headings)}`,
      );
    }
  } finally {
    await page.close();
  }
});

test("negative control: axe reports the open modal when its close control loses its name", async () => {
  const page = await browser.newPage();
  try {
    await page.goto(site.url(DIARY), { waitUntil: "load" });
    await openOverlay(page);
    // The overlay's own negative control: a gate that audits the closed page only would
    // pass this, because the defect lives in the opened dialog.
    await page.evaluate(() => {
      const close = document.querySelector("[data-snapshot-close]");
      if (!close) throw new Error("the close control is gone");
      close.textContent = "";
    });
    const result = await analyse(page);
    assert.ok(
      result.violations.some((violation) => violation.id === "button-name"),
      `axe should refuse the opened modal with an unnamed close control; got ${result.violations.map((v) => v.id).join(", ") || "nothing"}`,
    );
  } finally {
    await page.close();
  }
});

test("focus is trapped inside the overlay and restored to the trigger when it closes", async () => {
  const page = await browser.newPage();
  try {
    await page.goto(site.url(DIARY), { waitUntil: "load" });
    await page.click('a[data-snapshot-open]');
    await page.waitForFunction(
      () =>
        Boolean(
          document.querySelector("dialog.snapshot-modal[open] [data-snapshot-body] h1#snapshot-modal-title"),
        ),
      { timeout: 10_000 },
    );

    // The overlay takes focus on load, so a keyboard or screen-reader user lands inside it.
    const focusedAfterOpen = await page.evaluate(
      () => document.activeElement?.hasAttribute("data-snapshot-close") ?? false,
    );
    assert.equal(focusedAfterOpen, true, "the close control must receive focus when the preview loads");

    // The trap's contract is about the browser's own focus movement, so this drives real
    // Tab presses and checks the two ends: from the first control, Shift+Tab must wrap to
    // the last; from the last, Tab must wrap to the first. A dispatched KeyboardEvent
    // would not move focus and would pass for the wrong reason.
    const ends = await page.evaluate(() => {
      const dialog = document.querySelector("dialog.snapshot-modal");
      const items = [...dialog.querySelectorAll(
        "a[href], button:not([disabled]), input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex='-1'])",
      )].filter((element) => element.offsetParent !== null);
      const first = items[0];
      const last = items[items.length - 1];
      first?.focus();
      return {
        count: items.length,
        lastSignature: last ? `${last.tagName}:${last.textContent?.trim().slice(0, 40)}` : "",
      };
    });
    assert.ok(ends.count >= 2, "the overlay must contain more than one focusable control");

    await page.keyboard.down("Shift");
    await page.keyboard.press("Tab");
    await page.keyboard.up("Shift");
    const afterShiftTabFromFirst = await page.evaluate(
      () => {
        const dialog = document.querySelector("dialog.snapshot-modal");
        const active = dialog?.contains(document.activeElement) ? `${document.activeElement?.tagName}:${document.activeElement?.textContent?.trim().slice(0, 40)}` : "";
        return { inside: dialog?.contains(document.activeElement) ?? false, signature: active };
      },
    );
    assert.equal(afterShiftTabFromFirst.inside, true, "Shift+Tab from the first control must stay in the dialog");
    assert.equal(
      afterShiftTabFromFirst.signature,
      ends.lastSignature,
      "Shift+Tab from the first control must wrap to the last control",
    );

    await page.evaluate(() => {
      const dialog = document.querySelector("dialog.snapshot-modal");
      const items = [...dialog.querySelectorAll(
        "a[href], button:not([disabled]), input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex='-1'])",
      )].filter((element) => element.offsetParent !== null);
      items[items.length - 1]?.focus();
    });
    await page.keyboard.press("Tab");
    const afterTabFromLast = await page.evaluate(
      () => document.activeElement?.hasAttribute("data-snapshot-close") ?? false,
    );
    assert.equal(
      afterTabFromLast,
      true,
      "Tab from the last control must wrap to the first, the close control",
    );

    // And the rest of the tour must not escape the dialog at all. The loop drives real
    // key presses from Node, because a synthetic event cannot move focus.
    let escaped = false;
    for (let index = 0; index < 20; index += 1) {
      await page.keyboard.press("Tab");
      const inside = await page.evaluate(
        () => document.querySelector("dialog.snapshot-modal")?.contains(document.activeElement) ?? false,
      );
      if (!inside) {
        escaped = true;
        break;
      }
    }
    assert.equal(escaped, false, "Tab must stay inside the dialog");

    await page.keyboard.press("Escape");
    await page.waitForFunction(() => !document.querySelector("dialog.snapshot-modal")?.open, { timeout: 5_000 });
    const restored = await page.evaluate(
      () => document.activeElement?.matches("a[data-snapshot-open]") ?? false,
    );
    assert.equal(restored, true, "closing the overlay must return focus to the control that opened it");
  } finally {
    await page.close();
  }
});