import test from "node:test";
import assert from "node:assert/strict";
import { renderScreenPreviewSvg } from "../src/lib/screen-preview-svg.js";

test("renders a named monochrome SVG without scripts or inline styles", () => {
  const svg = renderScreenPreviewSvg({
    width: 360,
    height: 720,
    nodes: [
      { name: "button", attrs: { x: 10, y: 20, w: 80, h: 40, text: "Save" } },
      { name: "edittext", attrs: { x: 10, y: 80, w: 180, h: 40, text: "label" } },
    ],
  });
  assert.match(svg, /^<svg[^>]+role="img"/);
  assert.match(svg, /Save/);
  assert.doesNotMatch(svg, /style\s*=/i);
  assert.doesNotMatch(svg, /<script/i);
});

test("escapes hostile labels and attributes", () => {
  const svg = renderScreenPreviewSvg({
    nodes: [{ name: "button", attrs: { x: 0, y: 0, w: 50, h: 30, text: '<script>alert(1)</script>', id: '"><img onerror=1>' } }],
  });
  assert.doesNotMatch(svg, /<script>alert/);
  assert.match(svg, /&lt;script&gt;alert\(1\)&lt;\/script&gt;/);
  assert.doesNotMatch(svg, /<img\s/i);
});

test("clips scrollable text and shows the font floor", () => {
  const svg = renderScreenPreviewSvg({
    nodes: [{ name: "scr", attrs: { x: 0, y: 0, w: 200, h: 300, cl: "scr", text: "row" } }],
  });
  assert.match(svg, /clip-path=/);
  assert.match(svg, /data-font-floor="0\.85"/);
});

test("renders WebView clip, tag, and empty hatched fallback", () => {
  const svg = renderScreenPreviewSvg({ nodes: [{ name: "webview", attrs: { x: 0, y: 0, w: 200, h: 120 } }] });
  assert.match(svg, /screen-preview-webview/);
  assert.match(svg, /WEB/);
  assert.match(svg, /screen-preview-webview-placeholder/);
  assert.match(svg, /clip-path=/);
});

test("suppresses synthetic chat gaps for RTL and right-aligned rows", () => {
  const svg = renderScreenPreviewSvg({
    direction: "rtl",
    nodes: [{ name: "text", attrs: { x: 100, y: 20, w: 80, h: 20, leftGap: 30, rightGap: 5, rowH: 20 } }],
  });
  assert.doesNotMatch(svg, /screen-preview-chat-gap/);
});

test("password nodes render bullets instead of cleartext", () => {
  const svg = renderScreenPreviewSvg({
    nodes: [{ name: "edittext", attrs: { x: 0, y: 0, w: 100, h: 30, type: "password", text: "secret-value" } }],
  });
  assert.match(svg, /••••••/);
  assert.doesNotMatch(svg, /secret-value/);
});

test("overlapping clickable nodes get opaque fill and halo", () => {
  const svg = renderScreenPreviewSvg({
    nodes: [
      { name: "list", attrs: { x: 0, y: 0, w: 200, h: 200 } },
      { name: "fab", attrs: { x: 160, y: 160, w: 40, h: 40, clickable: "true" } },
    ],
  });
  assert.match(svg, /screen-preview-overlap-fill/);
  assert.match(svg, /screen-preview-canvas-halo/);
});
