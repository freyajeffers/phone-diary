// The dialog shell is the part of the overlay the fragment cannot supply: the close
// control and the content area. These tests run the served client against that shell
// and a real-shaped fragment (content only, no close button) so a regression that puts
// the close button back inside the fetched content fails here instead of in a browser.
import assert from "node:assert/strict";
import test from "node:test";
import vm from "node:vm";

import { SNAPSHOT_MODAL_JS } from "../src/assets/snapshot-modal.js";
import { diaryPage } from "../src/views.js";
import { screenSnapshotFragment, snapshotModal } from "../src/lib/diary-view.js";

const SNAPSHOT_URL = "/f/family-1/devices/device-1/diary/event-1/snapshot";

function element(tag) {
  return {
    tag,
    dataset: {},
    attributes: {},
    children: [],
    textContent: "",
    className: "",
    type: "",
    removed: false,
    setAttribute(name, value) {
      this.attributes[name] = value;
    },
    getAttribute(name) {
      return this.attributes[name] ?? null;
    },
    focus() {
      this.focused = true;
    },
    remove() {
      this.removed = true;
    },
    closest(selector) {
      return selector === "[data-snapshot-close]" ? this : null;
    },
    appendChild(child) {
      this.children.push(child);
      return child;
    },
    replaceChildren(...nodes) {
      this.children = nodes;
    },
  };
}

/**
 * Run the client against the shell `snapshotModal()` renders and a fragment that carries
 * content only. The dialog exposes just the lookups the client makes, so a missing
 * container or close control cannot slip through as a silent fallback to the dialog.
 */
function runShellModal({ ok = true, fragment = FRAGMENT } = {}) {
  /** @type {{url: string}[]} */
  const fetchCalls = [];
  /** @type {any[]} */
  const focusLog = [];
  const documentListeners = [];
  const dialogListeners = [];

  const panel = element("div");
  panel.className = "snapshot-modal-panel";
  const body = element("div");
  body.setAttribute("data-snapshot-body", "");
  const placeholder = element("h2");
  placeholder.setAttribute("id", "snapshot-modal-title");
  placeholder.setAttribute("data-snapshot-title-placeholder", "");
  placeholder.textContent = "Loading layout preview…";
  const closeButton = element("button");
  closeButton.setAttribute("data-snapshot-close", "");
  closeButton.textContent = "Close";
  closeButton.type = "button";
  panel.appendChild(closeButton);
  panel.appendChild(placeholder);
  panel.appendChild(body);

  const dialog = {
    open: false,
    dataset: {
      loadingLabel: "Loading layout preview…",
      errorLabel: "This layout preview is no longer available.",
      closeLabel: "Close",
    },
    attributes: {},
    children: [panel],
    contains: (node) => node === dialog || node === panel || node === body || node === closeButton || node === placeholder || node.inDialog === true,
    setAttribute(name, value) {
      dialog.attributes[name] = value;
    },
    getAttribute(name) {
      return dialog.attributes[name] ?? null;
    },
    querySelector(selector) {
      if (selector === "dialog.snapshot-modal") return dialog;
      if (selector === "[data-snapshot-body]") return body;
      if (selector === ".snapshot-modal-panel") return panel;
      if (selector === "[data-snapshot-title-placeholder]") return placeholder.removed ? null : placeholder;
      if (selector === "[data-snapshot-close]") return closeButton;
      if (selector === "#snapshot-modal-title") return placeholder.removed ? null : placeholder;
      return null;
    },
    querySelectorAll: () => [],
    replaceChildren(...nodes) {
      dialog.children = nodes;
    },
    showModal() {
      dialog.open = true;
    },
    close() {
      dialog.open = false;
      for (const { handler } of dialogListeners.filter((one) => one.type === "close")) {
        handler({ type: "close", target: dialog });
      }
    },
    addEventListener(type, handler) {
      dialogListeners.push({ type, handler });
    },
    dispatch(type, target) {
      for (const { handler } of dialogListeners.filter((one) => one.type === type)) {
        handler({ type, target, preventDefault() {} });
      }
    },
  };

  const makeHeading = (label) => ({
    tag: "h1",
    id: "",
    attributes: {},
    textContent: label,
    setAttribute(name, value) {
      this.attributes[name] = value;
    },
    getAttribute(name) {
      return this.attributes[name] ?? null;
    },
    focus() {},
  });
  const makeContent = (label) => ({ tag: "section", textContent: label, attributes: {} });
  const makeBody = (label) => {
    const heading = makeHeading(label);
    const content = makeContent(label);
    return {
      childNodes: [heading, content],
      heading,
      querySelector: (selector) => (selector === "h1" ? heading : element("button")),
    };
  };

  // The fragment is rebuilt per request so each mode gets its own heading/content pair.
  const parsedFor = (url) => {
    const bounds = url.includes("mode=bounds");
    const body = makeBody(bounds ? "Layout (bounds)" : "Layout");
    body.heading = body.childNodes[0];
    return body;
  };

  const trigger = {
    tag: "a",
    inDialog: false,
    focused: false,
    getAttribute(name) {
      if (name === "href") return SNAPSHOT_URL;
      if (name === "data-snapshot-url") return `${SNAPSHOT_URL}?fragment=1`;
      return null;
    },
    closest: (selector) => (selector === "[data-snapshot-open]" ? trigger : null),
    focus() {
      this.focused = true;
    },
  };

  const sandbox = {
    document: {
      documentElement: { classList: { added: [], add(name) { this.added.push(name); } } },
      readyState: "complete",
      activeElement: null,
      contains: (node) => node === trigger || node === dialog || node === panel || node === body || node === closeButton || node === placeholder || node.inDialog === true,
      querySelector: (selector) => (selector === "dialog.snapshot-modal" ? dialog : null),
      createElement: element,
      addEventListener(type, handler) {
        documentListeners.push({ type, handler });
      },
    },
    DOMParser: class {
      parseFromString() {
        return { body: parsedFor(currentUrl) };
      }
    },
    fetch: async (url, options) => {
      fetchCalls.push({ url, options });
      currentUrl = url;
      return { ok, text: async () => fragment };
    },
    AbortController,
    setTimeout: () => 0,
    clearTimeout: () => {},
    console,
  };

  let currentUrl = SNAPSHOT_URL;
  vm.runInNewContext(SNAPSHOT_MODAL_JS, sandbox);

  const click = (target) => {
    for (const { handler } of documentListeners.filter((one) => one.type === "click")) {
      handler({ type: "click", target, preventDefault() {} });
    }
  };

  return { dialog, panel, body, placeholder, closeButton, trigger, fetchCalls, click, focusLog };
}

const FRAGMENT = '<article class="screen-snapshot"><header><h1>Layout · Sam\'s phone</h1></header><section class="card screen-preview"><svg data-testid="preview"></svg></section><section class="card"><h2>Details</h2><blockquote>Dinner at seven</blockquote></section></article>';

test("the diary page shell carries the close control, content area and title placeholder", () => {
  const html = diaryPage({
    family: { id: "family-1" },
    device: { id: "device-1", nickname: "Sam's phone", timezone: "UTC" },
    entries: [],
    activity: [],
    week: [],
    search: null,
    page: 1,
    entriesHasNext: false,
    timeZone: "UTC",
    email: "parent@example.test",
    csrf: "csrf",
  });
  assert.match(html, /<div class="snapshot-modal-panel">/);
  assert.match(html, /data-snapshot-close/);
  assert.match(html, /data-snapshot-body/);
  assert.match(html, /<h2 id="snapshot-modal-title" data-snapshot-title-placeholder class="sr-only">/);
  assert.doesNotMatch(html, /\son(click|keydown|close)=/i);
  assert.doesNotMatch(html, /\sstyle="/i);
});

test("opening a content-only fragment keeps the shell close button and labels the dialog from the h1", async () => {
  const modal = runShellModal();
  modal.click(modal.trigger);
  await new Promise((resolve) => setTimeout(resolve, 0));

  assert.equal(modal.dialog.open, true);
  assert.equal(modal.fetchCalls.length, 1);
  assert.equal(modal.body.children.length, 2, "the fragment heading and content are injected");
  assert.equal(modal.body.children[0].tag, "h1");
  assert.equal(modal.body.children[0].id, "snapshot-modal-title");
  assert.equal(modal.placeholder.removed, true, "the placeholder heading is replaced, not duplicated");
  assert.equal(modal.dialog.getAttribute("aria-labelledby"), "snapshot-modal-title");
  assert.equal(modal.closeButton.focused, true, "focus moves to the close control");
  assert.equal(modal.panel.children.includes(modal.closeButton), true, "the shell close button is still the panel child");
  assert.equal(modal.panel.children.filter((child) => child.getAttribute("data-snapshot-close") !== null).length, 1);
});

test("switching modes inside the modal keeps the same close button and swaps only the content", async () => {
  const modal = runShellModal();
  modal.click(modal.trigger);
  await new Promise((resolve) => setTimeout(resolve, 0));

  const bounds = {
    tag: "a",
    inDialog: true,
    focused: false,
    getAttribute(name) {
      if (name === "href") return `${SNAPSHOT_URL}?mode=bounds`;
      if (name === "data-snapshot-url") return `${SNAPSHOT_URL}?fragment=1&mode=bounds`;
      return null;
    },
    closest: (selector) => (selector === "[data-snapshot-open]" ? bounds : null),
    focus() {},
  };
  modal.body.children.push(bounds);

  modal.click(bounds);
  await new Promise((resolve) => setTimeout(resolve, 0));

  assert.deepEqual(modal.fetchCalls.map((call) => call.url), [
    `${SNAPSHOT_URL}?fragment=1`,
    `${SNAPSHOT_URL}?fragment=1&mode=bounds`,
  ]);
  assert.equal(modal.dialog.open, true, "the dialog stays open across the swap");
  assert.equal(modal.closeButton.focused, true, "focus stays on the close control");
  assert.equal(modal.panel.children.filter((child) => child.getAttribute("data-snapshot-close") !== null).length, 1, "no second close button is injected");
  assert.equal(modal.body.children[0].id, "snapshot-modal-title");
  assert.match(modal.body.children[1].textContent, /bounds/);
  assert.equal(modal.placeholder.removed, true);
});

test("a failed fetch keeps the close button and announces the error in the dialog's name", async () => {
  const modal = runShellModal({ ok: false });
  modal.click(modal.trigger);
  await new Promise((resolve) => setTimeout(resolve, 0));

  assert.equal(modal.dialog.open, true);
  assert.equal(modal.body.children[0]?.getAttribute("role"), "alert");
  assert.match(modal.body.children[0].textContent, /no longer available/);
  assert.equal(modal.placeholder.textContent, "This layout preview is no longer available.");
  assert.equal(modal.panel.children.filter((child) => child.getAttribute("data-snapshot-close") !== null).length, 1);
  assert.equal(modal.closeButton.focused, true);
});

test("the close button closes the dialog and returns focus to the trigger", async () => {
  const modal = runShellModal();
  modal.click(modal.trigger);
  await new Promise((resolve) => setTimeout(resolve, 0));
  assert.equal(modal.trigger.focused, false);

  modal.dialog.dispatch("click", modal.closeButton);
  assert.equal(modal.dialog.open, false);
  assert.equal(modal.trigger.focused, true, "the close event restores focus to the trigger");
});

test("the fragment endpoint and the page share one preview", () => {
  const device = { id: "device-1", nickname: "Sam's phone", timezone: "UTC" };
  const snapshot = {
    observed_at: "2026-12-05T18:00:00Z",
    expires_at: "2026-12-06T18:00:00Z",
    screen_text: "Dinner at seven",
    snapshot: { width: 100, height: 200, nodes: [] },
  };
  const fragment = screenSnapshotFragment({ device, snapshot, snapshotHref: SNAPSHOT_URL });
  assert.match(fragment, /^<article class="screen-snapshot">/);
  assert.doesNotMatch(fragment, /<dialog\b/i);
  assert.doesNotMatch(fragment, /data-snapshot-close/);
  // The shell, not the fragment, is what supplies the close control.
  assert.match(snapshotModal(), /data-snapshot-close/);
});