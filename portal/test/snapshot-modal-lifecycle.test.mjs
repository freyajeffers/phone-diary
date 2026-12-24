// The snapshot overlay is browser behavior, not template text: a preview click must
// open the page's own dialog in place, the fetched fragment must land in the shell's
// content area, and close/Escape must restore focus to the control that opened the
// dialog. These tests run the exact served client in a real DOM (happy-dom) against
// the real diary page and the real fragment markup, with only the fragment fetch
// mocked, so a regression in markup, selectors, or lifecycle fails in the unit suite
// instead of only in a browser.
import assert from "node:assert/strict";
import test from "node:test";
import { Window } from "happy-dom";

import { SNAPSHOT_MODAL_JS } from "../src/assets/snapshot-modal.js";
import { diaryPage } from "../src/views.js";
import { screenSnapshotFragment } from "../src/lib/diary-view.js";

const family = { id: "family-1" };
const device = { id: "device-1", nickname: "Sam's phone", timezone: "UTC" };
const snapshot = {
  observed_at: "2026-12-05T18:00:00Z",
  expires_at: "2026-12-06T18:00:00Z",
  screen_text: "Dinner at seven",
  snapshot: { width: 100, height: 200, nodes: [] },
};
const SNAPSHOT_PATH = "/f/family-1/devices/device-1/diary/event-1/snapshot";
const ACTIVITY = [{ event_type: "SCREEN_TEXT", event_id: "event-1", has_snapshot: true, text: "Dinner" }];

const schematicFragment = screenSnapshotFragment({ device, snapshot, snapshotHref: SNAPSHOT_PATH });
const boundsFragment = screenSnapshotFragment({
  device,
  snapshot,
  snapshotHref: SNAPSHOT_PATH,
  mode: "bounds",
});

/**
 * Mount the real diary page with the real overlay client, then answer the fragment
 * request with the real fragment renderer. The fetch is the only mock: the markup,
 * the dialog shell, and the client's selectors all come from the served code.
 */
function mount({ fragmentFor = () => schematicFragment, ok = true } = {}) {
  const window = new Window({ url: "http://localhost/f/family-1/devices/device-1/diary" });
  // The page markup is trusted server-rendered app HTML (it includes the modal shell
  // and the trigger), not user input; the fragment is the same renderer the route serves.
  window.document.body.innerHTML = diaryPage({
    family,
    device,
    entries: [],
    activity: ACTIVITY,
    email: "parent@example.test",
    csrf: "csrf",
  });

  const fetches = [];
  window.fetch = async (url, options) => {
    const href = String(url);
    fetches.push({ url: href, options });
    if (!ok) return { ok: false, status: 500, text: async () => "" };
    return { ok: true, text: async () => fragmentFor(href) };
  };

  window.eval(SNAPSHOT_MODAL_JS);

  const dialog = window.document.querySelector("dialog.snapshot-modal");
  const trigger = window.document.querySelector("[data-snapshot-open]");
  assert.ok(dialog, "the diary page renders the modal shell");
  assert.ok(trigger, "the diary page renders a View layout preview control");
  return { window, dialog, trigger, fetches };
}

/** Let the modal's fetch chain and the handlers awaiting it run to completion. */
const settle = async (ticks = 25) => {
  for (let index = 0; index < ticks; index += 1) {
    await new Promise((resolve) => setTimeout(resolve, 0));
  }
};

/** Open the modal through the real control and wait for the fragment to arrive. */
async function openModal(options) {
  const mounted = mount(options);
  const { window, dialog, trigger } = mounted;
  trigger.focus();
  assert.equal(window.document.activeElement, trigger, "the trigger can take focus before opening");
  trigger.click();
  await settle();
  assert.equal(dialog.open, true, "the modal opens after the click");
  return { ...mounted, trigger, dialog };
}

test("View layout preview opens the modal in page without changing location or navigating", async () => {
  const { window, dialog, trigger, fetches } = mount();
  const before = window.location.href;
  const defaultPrevented = [];
  window.document.addEventListener("click", (event) => defaultPrevented.push(event.defaultPrevented));

  trigger.click();
  await settle();

  assert.equal(dialog.open, true, "the modal opens on click");
  assert.equal(window.location.href, before, "the location does not change");
  assert.equal(defaultPrevented.at(-1), true, "the anchor's default navigation is prevented");
  assert.equal(fetches.length, 1, "one fragment request is made");
  assert.equal(fetches[0].url, `${SNAPSHOT_PATH}?fragment=1`);
  assert.equal(fetches[0].options.headers.Accept, "text/html");
});

test("the resolved fragment fills the modal body with the SVG, schematic switch, and details panel", async () => {
  const { window, dialog, trigger } = await openModal();
  const body = dialog.querySelector("[data-snapshot-body]");
  assert.ok(body, "the shell keeps a content area");

  const heading = body.querySelector("h1");
  assert.ok(heading, "the fragment heading is injected");
  assert.match(heading.textContent, /Screen snapshot · Sam's phone/);
  assert.equal(dialog.getAttribute("aria-labelledby"), heading.id, "the dialog is labelled by the fragment heading");
  assert.equal(dialog.querySelector("[data-snapshot-title-placeholder]"), null, "the loading placeholder is replaced");
  assert.equal(dialog.querySelectorAll("dialog").length, 0, "the fragment adds no nested dialog");
  assert.equal(window.document.querySelectorAll("dialog.snapshot-modal").length, 1, "there is exactly one modal dialog");

  const svg = body.querySelector("svg.screen-preview-svg");
  assert.ok(svg, "the SSR SVG preview is in the body");
  assert.match(svg.getAttribute("class"), /screen-preview-schematic/);

  const switchNav = body.querySelector("nav[aria-label='Structural screen preview']");
  assert.ok(switchNav, "the schematic/bounds switch is in the body");
  const schematic = switchNav.querySelector('a[href$="?mode=schematic"]');
  const bounds = switchNav.querySelector('a[href$="?mode=bounds"]');
  assert.ok(schematic && bounds, "both modes keep their links");
  assert.ok(schematic.hasAttribute("data-snapshot-open"), "the in-modal switch opens in place");

  const details = body.querySelector("section.card:not(.screen-preview)");
  assert.ok(details, "the details panel is in the body");
  assert.match(details.textContent, /Recorded details/);
  assert.match(details.textContent, /Dinner at seven/, "the recorded screen text is in the details panel");
  assert.match(details.textContent, /Screen layout \(JSON\)/, "the layout JSON disclosure is in the body");
  const code = details.querySelector("details[open] pre code");
  assert.ok(code, "the layout JSON is rendered");
  assert.match(code.textContent, /"width": 100/);
  assert.match(code.textContent, /"height": 200/);
});

test("the close button closes the modal and returns focus to the trigger", async () => {
  const { window, dialog, trigger } = await openModal();
  const close = dialog.querySelector("[data-snapshot-close]");
  assert.ok(close, "the shell owns a close control");
  assert.equal(close.getAttribute("type"), "button");

  close.click();
  await settle();

  assert.equal(dialog.open, false, "the modal closes");
  assert.equal(window.document.activeElement, trigger, "focus returns to the trigger");
});

test("Escape closes the modal and returns focus to the trigger", async () => {
  const { window, dialog, trigger } = await openModal();

  dialog.dispatchEvent(new window.KeyboardEvent("keydown", { key: "Escape", bubbles: true, cancelable: true }));
  await settle();

  assert.equal(dialog.open, false, "Escape closes the modal");
  assert.equal(window.document.activeElement, trigger, "focus returns to the trigger");
});

test("the dialog exposes role=dialog, aria-modal, and a single accessible name", () => {
  const { dialog } = mount();

  assert.equal(dialog.localName, "dialog");
  assert.equal(dialog.getAttribute("role"), "dialog");
  assert.equal(dialog.getAttribute("aria-modal"), "true");
  assert.equal(dialog.getAttribute("aria-labelledby"), "snapshot-modal-title");
  assert.ok(dialog.querySelector("[data-snapshot-close]"), "the close control is in the shell");
  assert.ok(dialog.querySelector("[data-snapshot-body]"), "the content area is in the shell");
});

test("the opened modal markup is CSP-clean: no inline styles or on* handler attributes", async () => {
  const { dialog } = await openModal();

  for (const element of [dialog, ...dialog.querySelectorAll("*")]) {
    assert.equal(element.hasAttribute("style"), false, `${element.localName} must not carry an inline style`);
    for (const attribute of element.attributes) {
      assert.ok(!/^on/i.test(attribute.name), `${element.localName} must not carry an ${attribute.name} handler`);
    }
  }

  for (const tag of schematicFragment.match(/<[^>]+>/g) ?? []) {
    assert.ok(!/\sstyle\s*=/i.test(tag), `fragment tag must not carry an inline style: ${tag.slice(0, 80)}`);
    assert.ok(!/\son[a-z]+\s*=/i.test(tag), `fragment tag must not carry an event handler: ${tag.slice(0, 80)}`);
  }
});

test("switching Schematic/Bounds inside the modal keeps one close control and the dialog open", async () => {
  const { window, dialog, fetches } = await openModal({ fragmentFor: (url) => (url.includes("mode=bounds") ? boundsFragment : schematicFragment) });
  const close = dialog.querySelector("[data-snapshot-close]");
  const bounds = dialog.querySelector('[data-snapshot-url$="mode=bounds"]');
  assert.ok(bounds, "the bounds switch is present after the first load");

  bounds.click();
  await settle();

  assert.equal(dialog.open, true, "the dialog stays open across the mode swap");
  assert.deepEqual(fetches.map((call) => call.url), [
    `${SNAPSHOT_PATH}?fragment=1`,
    `${SNAPSHOT_PATH}?fragment=1&mode=bounds`,
  ]);
  assert.equal(dialog.querySelector("[data-snapshot-close]"), close, "the same close control survives the swap");
  assert.equal(dialog.querySelectorAll("[data-snapshot-close]").length, 1, "the swap injects no second close control");
  assert.match(dialog.querySelector("[data-snapshot-body] svg").getAttribute("class"), /screen-preview-bounds/);
  assert.equal(window.document.activeElement, close, "focus stays on the close control after the swap");
});