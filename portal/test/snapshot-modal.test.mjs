import assert from "node:assert/strict";
import test from "node:test";
import vm from "node:vm";

import { SNAPSHOT_MODAL_JS } from "../src/assets/snapshot-modal.js";
import { CSS, diaryPage } from "../src/views.js";
import { screenSnapshotFragment, screenSnapshotModal, screenSnapshotPage, snapshotModal } from "../src/lib/diary-view.js";

const family = { id: "family-1" };
const device = { id: "device-1", nickname: "Sam's phone", timezone: "UTC" };
const snapshot = {
  observed_at: "2026-12-05T18:00:00Z",
  expires_at: "2026-12-06T18:00:00Z",
  screen_text: "Dinner at seven",
  snapshot: { width: 100, height: 200, nodes: [] },
};

const SNAPSHOT_URL = "/f/family-1/devices/device-1/diary/event-1/snapshot";

/** Every rule body in the stylesheet whose selector list contains `selector` exactly. */
function rules(selector) {
  return [...CSS.matchAll(/([^{}]+)\{([^{}]*)\}/g)]
    .filter(([, selectors]) => selectors.split(",").some((one) => one.trim() === selector))
    .map(([, , body]) => body);
}

/** Let the modal's fetch chain (and the handlers awaiting it) run to completion. */
const settle = () => new Promise((resolve) => setTimeout(resolve, 0));

/**
 * A Scheme/Bounds link as the fragment renders it: it carries the fragment href and
 * the `data-snapshot-open` hook, and it can be clicked.
 */
function makeLink(name, href) {
  const node = {
    name,
    getAttribute: (attribute) => (attribute === "href" ? href : null),
    closest: (selector) => (selector === "[data-snapshot-open]" ? node : null),
    focus: () => (node.focused = true),
  };
  return node;
}

/**
 * Run the served overlay script the way a browser does. The script is a string the
 * browser executes, so a test that only regexes its source cannot tell whether it runs
 * at all; this gives it the smallest DOM it touches, a fetch that records its calls,
 * and a DOMParser that hands back the next fragment.
 */
function runModal({ ok = true } = {}) {
  /** @type {{url: string, options: any}[]} */
  const fetchCalls = [];
  /** @type {any[]} */
  const focusLog = [];
  const documentListeners = [];
  const dialogListeners = [];

  const element = (tag) => ({
    tag,
    dataset: {},
    attributes: {},
    textContent: "",
    className: "",
    type: "",
    setAttribute(name, value) {
      this.attributes[name] = value;
    },
    getAttribute(name) {
      return this.attributes[name] ?? null;
    },
    focus() {
      focusLog.push(this);
    },
  });

  const dialog = {
    open: false,
    dataset: { loadingLabel: "Loading", errorLabel: "Unavailable", closeLabel: "Close" },
    children: [],
    attributes: {},
    contains: (node) => node.inDialog === true,
    setAttribute(name, value) {
      dialog.attributes[name] = value;
    },
    getAttribute: (name) => dialog.attributes[name] ?? null,
    querySelector: () => null,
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

  const titleNode = { id: "" };
  const parsedBody = {
    childNodes: [titleNode, { textContent: "screen-preview-bounds" }],
    querySelector: (selector) => (selector === "h1" ? titleNode : element("button")),
  };

  const sandbox = {
    document: {
      documentElement: { classList: { added: [], add(name) { this.added.push(name); } } },
      readyState: "complete",
      activeElement: null,
      contains: (node) => node.opener === true || dialog.children.includes(node),
      querySelector: (selector) => (selector === "dialog.snapshot-modal" ? dialog : null),
      createElement: element,
      addEventListener(type, handler) {
        documentListeners.push({ type, handler });
      },
    },
    DOMParser: class {
      parseFromString() {
        return { body: parsedBody };
      }
    },
    fetch: async (url, options) => {
      fetchCalls.push({ url, options });
      return { ok, text: async () => "<dialog></dialog>" };
    },
    AbortController,
    setTimeout: () => 0,
    clearTimeout: () => {},
    console,
  };

  vm.runInNewContext(SNAPSHOT_MODAL_JS, sandbox);

  const click = (target) => {
    for (const { handler } of documentListeners.filter((one) => one.type === "click")) {
      handler({ type: "click", target, preventDefault() {} });
    }
  };

  return { dialog, fetchCalls, focusLog, click, sandbox };
}

test("diary ships an accessible dialog shell and a no-script details fallback", () => {
  const html = diaryPage({
    family,
    device,
    entries: [],
    activity: [{ event_type: "SCREEN_TEXT", event_id: "event-1", has_snapshot: true, text: "Dinner" }],
  });
  assert.match(html, /<dialog class="snapshot-modal" aria-modal="true"/);
  assert.match(html, /data-snapshot-open/);
  assert.match(html, /data-snapshot-url="\/f\/family-1\/devices\/device-1\/diary\/event-1\/snapshot\?fragment=1"/);
  // The shell owns the close control and the content area: the fragment is content-only,
  // so a modal built from the fragment alone would have no way to dismiss itself.
  assert.match(html, /<div class="snapshot-modal-panel">/);
  assert.match(html, /data-snapshot-close/);
  assert.match(html, /data-snapshot-body/);
  assert.match(html, /id="snapshot-modal-title"/);
  assert.match(html, /data-snapshot-title-placeholder/);
  // The preview control is an anchor: its href is the no-JS target and the overlay
  // upgrades the click to the modal, so a reader without scripts still has a way in.
  assert.match(html, /<a class="link-button" href="\/f\/family-1\/devices\/device-1\/diary\/event-1\/snapshot" data-snapshot-open/);
  assert.match(html, /<details class="snapshot-fallback">/);
  assert.doesNotMatch(html, /\son(click|change|submit)=/i);
  assert.doesNotMatch(html, /\sstyle="/i);
});

test("snapshot fragment contains the SSR SVG, schematic details, and close control", () => {
  const html = screenSnapshotModal({ device, snapshot, snapshotHref: "/snapshot" });
  assert.match(html, /^<dialog class="snapshot-modal"/);
  assert.match(html, /aria-modal="true"/);
  assert.match(html, /data-snapshot-close/);
  assert.match(html, /data-snapshot-open/);
  assert.match(html, /fragment=1&amp;mode=schematic/);
  assert.match(html, /screen-preview-svg/);
  assert.match(html, /Screen layout \(JSON\)/);
  assert.doesNotMatch(html, /style="/i);
});

test("the fragment view is the page content without a shell or a back link", () => {
  const page = screenSnapshotPage({ device, snapshot, backHref: "/diary", snapshotHref: SNAPSHOT_URL });
  const fragment = screenSnapshotFragment({ device, snapshot, snapshotHref: SNAPSHOT_URL });

  assert.match(fragment, /^<article class="screen-snapshot">/);
  assert.doesNotMatch(fragment, /<\/?(?:html|head|body|dialog)\b/i);
  assert.doesNotMatch(fragment, /class="back-link"/);
  assert.match(fragment, /screen-preview-svg/);
  assert.match(fragment, /<details open>/);
  assert.match(fragment, /Screen layout \(JSON\)/);
  assert.ok(fragment.includes("Dinner at seven"));

  // The overlay must not show a different preview than the page: the same SVG and the
  // same recorded text, rendered by the same partial.
  const pageSvg = page.match(/<svg[\s\S]*?<\/svg>/)?.[0] ?? "";
  const fragmentSvg = fragment.match(/<svg[\s\S]*?<\/svg>/)?.[0] ?? "";
  assert.ok(pageSvg.length > 0, "the page renders an SVG");
  assert.equal(pageSvg, fragmentSvg, "the fragment carries the page's SVG");
  assert.ok(fragment.includes("Dinner at seven"));
});

test("only the fragment's schematic/bounds links open the modal in place", () => {
  const page = screenSnapshotPage({ device, snapshot, backHref: "/diary", snapshotHref: SNAPSHOT_URL });
  const fragment = screenSnapshotFragment({ device, snapshot, snapshotHref: SNAPSHOT_URL });

  // On the page the switches are ordinary navigation; inside the modal they swap the
  // content, and each still keeps the full-page href for a no-JS reader.
  assert.doesNotMatch(page, /data-snapshot-open/);
  assert.match(page, /href="\/f\/family-1\/devices\/device-1\/diary\/event-1\/snapshot\?mode=bounds"/);
  assert.match(fragment, /data-snapshot-open data-snapshot-url="\/f\/family-1\/devices\/device-1\/diary\/event-1\/snapshot\?fragment=1&amp;mode=bounds"/);
  assert.match(fragment, /href="\/f\/family-1\/devices\/device-1\/diary\/event-1\/snapshot\?mode=bounds"/);
});

test("overlay client is external CSP-safe code with focus and Escape handling", () => {
  assert.match(SNAPSHOT_MODAL_JS, /showModal\(\)/);
  assert.match(SNAPSHOT_MODAL_JS, /event\.key !== "Tab"/);
  assert.match(SNAPSHOT_MODAL_JS, /event\.preventDefault\(\);/);
  assert.match(SNAPSHOT_MODAL_JS, /addEventListener\("cancel"/);
  assert.match(SNAPSHOT_MODAL_JS, /returnFocus\.focus\(\)/);
  assert.doesNotMatch(SNAPSHOT_MODAL_JS, /on(click|keydown|close)=/i);
  assert.doesNotMatch(SNAPSHOT_MODAL_JS, /innerHTML/);
});

test("the served modal script is JavaScript the browser can parse", () => {
  // Regexes over the source pass on a script no browser can run: an unescaped quote in
  // the template literal once shipped "SyntaxError: missing ) after argument list" and
  // the modal enhancement never initialized. Parse the exact served string instead.
  assert.doesNotThrow(() => new vm.Script(SNAPSHOT_MODAL_JS));
});

test("Schematic/Bounds inside the open modal swaps the fragment in place", async () => {
  const { dialog, fetchCalls, click } = runModal();
  dialog.open = true;
  const bounds = makeLink("Bounds", `${SNAPSHOT_URL}?fragment=1&mode=bounds`);
  bounds.inDialog = true;

  click(bounds);
  await settle();

  assert.deepEqual(fetchCalls.map((call) => call.url), [`${SNAPSHOT_URL}?fragment=1&mode=bounds`]);
  assert.equal(dialog.open, true, "the dialog stays open across the swap");
  assert.ok(
    dialog.children.some((child) => String(child?.textContent ?? "").includes("screen-preview-bounds")),
    "the fragment content is injected into the open dialog",
  );
  assert.equal(dialog.getAttribute("aria-labelledby"), "snapshot-modal-title");
});

test("a mode link outside the dialog opens it and closing returns focus to it", async () => {
  const { dialog, fetchCalls, click } = runModal();
  const opener = makeLink("Schematic", `${SNAPSHOT_URL}?fragment=1&mode=schematic`);
  opener.opener = true;

  click(opener);
  await settle();
  assert.equal(dialog.open, true);
  assert.equal(fetchCalls.length, 1);

  dialog.close();
  assert.equal(opener.focused, true, "closing returns focus to the link that opened it");
});

test("a failed fragment fetch leaves a readable error", async () => {
  const { dialog, click } = runModal({ ok: false });
  dialog.open = true;
  const bounds = makeLink("Bounds", `${SNAPSHOT_URL}?fragment=1&mode=bounds`);
  bounds.inDialog = true;

  click(bounds);
  await settle();

  assert.equal(dialog.children[0]?.getAttribute("role"), "alert");
  assert.match(dialog.children[0].textContent, /Unavailable/);
  // The close control is the dialog shell's, not the fragment's; the shell-preserving
  // error path is covered in snapshot-modal-shell.test.mjs.
});

test("bounds mode paints a hollow dashed wireframe the schematic mode does not", () => {
  const bounds = rules(".screen-preview-svg.screen-preview-bounds .screen-preview-node");
  const shared = rules(".screen-preview-svg .screen-preview-node");
  assert.ok(bounds.length >= 1, "bounds mode needs its own node rule");
  assert.ok(shared.length >= 1, "the shared node rule still paints the schematic mode");
  assert.match(bounds.join(" "), /fill:\s*none/);
  assert.match(bounds.join(" "), /stroke-dasharray:/);
  assert.doesNotMatch(shared.join(" "), /fill:\s*none/);
  assert.doesNotMatch(shared.join(" "), /stroke-dasharray:/);
});

test("schematic mode has no CSS of its own, so the default rendering is untouched", () => {
  const schematicRules = [...CSS.matchAll(/([^{}]+)\{/g)]
    .map(([, selectors]) => selectors)
    .filter((selectors) => selectors.includes("screen-preview-schematic"));
  assert.deepEqual(schematicRules, []);
});
