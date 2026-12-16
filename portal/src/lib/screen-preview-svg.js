import { escapeHtml } from "./format.js";

/**
 * Render the bounded, monochrome structural screen preview sent by a phone.
 *
 * The input is deliberately treated as data rather than as markup.  Android sends a
 * small pd.xml document, but accepting the object-shaped form here makes the renderer
 * useful to SSR callers that have already decoded the snapshot envelope.
 */

const XML_ATTR = /([:\w-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')/g;
const TAG = /<\/?([:\w-]+)([^>]*?)(\/?)>/g;
const VOID_TAGS = new Set(["br", "img", "input"]);

function safe(value) {
  return escapeHtml(value == null ? "" : String(value));
}

function number(value, fallback = 0) {
  const n = Number.parseFloat(value);
  return Number.isFinite(n) ? n : fallback;
}

function attr(attrs, ...names) {
  for (const name of names) {
    if (attrs[name] !== undefined) return attrs[name];
  }
  return "";
}

function attrsOf(source) {
  if (source && typeof source === "object" && !Array.isArray(source)) {
    return Object.fromEntries(Object.entries(source).map(([key, value]) => [key, String(value ?? "")]));
  }
  const result = {};
  const text = String(source ?? "");
  XML_ATTR.lastIndex = 0;
  let match;
  while ((match = XML_ATTR.exec(text))) result[match[1]] = match[2] ?? match[3] ?? "";
  return result;
}

function parseXml(xml) {
  const root = { attrs: {}, children: [], parent: null, index: 0 };
  const stack = [root];
  TAG.lastIndex = 0;
  let cursor = 0;
  let match;
  while ((match = TAG.exec(String(xml ?? "")))) {
    const between = String(xml ?? "").slice(cursor, match.index);
    if (between.trim() && stack.length) stack.at(-1).text = (stack.at(-1).text ?? "") + between;
    cursor = TAG.lastIndex;
    const name = match[1].toLowerCase();
    if (name.startsWith("?") || name.startsWith("!")) continue;
    const closing = String(match[0]).startsWith("</");
    if (closing) {
      if (stack.length > 1) stack.pop();
      continue;
    }
    const node = { name, attrs: attrsOf(match[2]), children: [], parent: stack.at(-1), index: stack.at(-1).children.length };
    stack.at(-1).children.push(node);
    if (!match[3] && !VOID_TAGS.has(name)) stack.push(node);
  }
  const tail = String(xml ?? "").slice(cursor);
  if (tail.trim() && stack.length) stack.at(-1).text = (stack.at(-1).text ?? "") + tail;
  return root.children[0] ?? root;
}

function childrenOf(snapshot) {
  if (Array.isArray(snapshot?.nodes)) return { name: "root", attrs: attrsOf(snapshot), children: snapshot.nodes };
  if (Array.isArray(snapshot?.elements)) return { name: "root", attrs: attrsOf(snapshot), children: snapshot.elements };
  const xml = snapshot?.pd_xml ?? snapshot?.pdXml ?? snapshot?.xml ?? snapshot?.layout_xml ?? snapshot?.layoutXml ?? snapshot;
  if (typeof xml === "string") return parseXml(xml);
  return { name: "root", attrs: attrsOf(snapshot), children: [] };
}

function allNodes(node, out = []) {
  if (!node || typeof node !== "object") return out;
  if (node !== node.parent) out.push(node);
  for (const child of Array.isArray(node.children) ? node.children : []) allNodes(child, out);
  return out;
}

function geometry(node, parent) {
  const a = attrsOf(node.attrs ?? node);
  const x = number(attr(a, "x", "left", "l"));
  const y = number(attr(a, "y", "top", "t"));
  const w = Math.max(0, number(attr(a, "w", "width"), number(attr(a, "r")) - x));
  const explicitHeight = attr(a, "height", "h");
  const h = Math.max(0, explicitHeight !== "" ? number(explicitHeight) : number(attr(a, "b", "bottom")) - y);
  const p = parent ? geometry(parent, null) : null;
  return { x, y, w, h, p };
}

function kind(node) {
  const a = attrsOf(node.attrs ?? node);
  return `${node?.name ?? ""} ${attr(a, "type", "class", "role", "c", "name", "view")}`.toLowerCase();
}

function decodeXml(value) {
  return String(value ?? "")
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">")
    .replace(/&quot;/g, '"')
    .replace(/&#39;/g, "'")
    .replace(/&amp;/g, "&");
}

function textOf(node) {
  const a = attrsOf(node.attrs ?? node);
  return decodeXml(attr(a, "text", "label", "value", "content") || String(node.text ?? "").trim());
}

function isWeb(node) {
  const k = kind(node);
  return k.includes("webview") || k.trim() === "web" || attr(attrsOf(node.attrs ?? node), "web", "inWeb") === "true";
}

function isPainted(node) {
  const k = kind(node);
  const a = attrsOf(node.attrs ?? node);
  return /btn|button|fab|click|card|image|switch|checkbox|edittext|input/.test(k) || attr(a, "isClk", "clickable") === "true";
}

function overlap(a, b) {
  return a.x < b.x + b.w && a.x + a.w > b.x && a.y < b.y + b.h && a.y + a.h > b.y;
}

function svgText(text, x, y, className, extra = "") {
  return `<text class="${safe(className)}" x="${safe(x)}" y="${safe(y)}"${extra}>${safe(text)}</text>`;
}

function gapMarkup(node, g, { showGaps, rtl, inWeb }) {
  if (!showGaps || rtl || inWeb) return "";
  const a = attrsOf(node.attrs ?? node);
  const dp = Math.max(0.01, number(attr(a, "dp", "density"), 1));
  const leading = number(attr(a, "leadingGap", "leftGap", "gap"));
  const right = number(attr(a, "rightGap"));
  const rowH = number(attr(a, "rowH", "lineHeight", "h"), g.h);
  if (leading < 18 * dp || leading > 72 * dp || right <= 24 * dp || leading > rowH * 1.4) return "";
  return `<path class="screen-preview-chat-gap" d="M${safe(g.x)} ${safe(g.y + g.h / 2)}h-${safe(leading)}" aria-hidden="true"/>`;
}

/** @param {unknown} snapshot @param {{mode?: string, showGaps?: boolean, labels?: object}} options */
export function renderScreenPreviewSvg(snapshot, { mode = "schematic", showGaps = true, labels = {} } = {}) {
  const root = childrenOf(snapshot);
  const rootAttrs = attrsOf(root.attrs ?? {});
  const width = Math.max(1, number(attr(rootAttrs, "width", "screen_width_px", "w"), 360));
  const height = Math.max(1, number(attr(rootAttrs, "height", "screen_height_px", "h"), 720));
  const theme = String(attr(rootAttrs, "theme", "appearance", "palette") || snapshot?.theme || "light").toLowerCase();
  const rtl = String(attr(rootAttrs, "direction", "dir", "localeDirection") || snapshot?.direction || "").toLowerCase() === "rtl";
  const nodes = allNodes(root).filter((node) => node !== root);
  const clipDefs = [];
  const body = [];
  const painted = [];
  const paintedGeometries = nodes.filter(isPainted).map((node) => ({ node, g: geometry(node, node.parent) }));
  let clipNo = 0;
  let webNo = 0;
  let textNo = 0;

  for (const node of nodes) {
    const a = attrsOf(node.attrs ?? node);
    const g = geometry(node, node.parent);
    if (!g.w || !g.h) continue;
    const k = kind(node);
    const web = isWeb(node);
    const clipped = /(^|[ ,])(?:scr|list)(?:$|[ ,])/.test(`${attr(a, "cl", "container", "scrollClass")} ${k}`) || attr(a, "subClip", "clip") === "true";
    const clipId = `sp-clip-${clipNo++}`;
    const label = textOf(node);
    const type = k.includes("password") || attr(a, "inputType", "type") === "password" ? "password" : "";
    const clickablePaint = /btn|fab|click/.test(k) || attr(a, "isClk", "clickable") === "true";
    const siblingOverlap = paintedGeometries.some((entry) => entry.node !== node && overlap(entry.g, g));
    if (siblingOverlap && clickablePaint) {
      body.push(`<rect class="screen-preview-canvas-halo" x="${safe(g.x - 1.5)}" y="${safe(g.y - 1.5)}" width="${safe(g.w + 3)}" height="${safe(g.h + 3)}" rx="${safe(Math.min(8, g.h / 3))}" aria-hidden="true"/>`);
      body.push(`<rect class="screen-preview-overlap-fill" x="${safe(g.x)}" y="${safe(g.y)}" width="${safe(g.w)}" height="${safe(g.h)}" rx="${safe(Math.min(8, g.h / 3))}" aria-hidden="true"/>`);
    }
    if (web) {
      const id = `sp-web-clip-${webNo++}`;
      clipDefs.push(`<clipPath id="${safe(id)}"><rect x="${safe(g.x)}" y="${safe(g.y)}" width="${safe(g.w)}" height="${safe(g.h)}"/></clipPath>`);
      body.push(`<g class="screen-preview-webview" clip-path="url(#${safe(id)})">`);
      if (label) body.push(svgText(label, g.x + 6, g.y + 18, "screen-preview-web-text"));
      else body.push(`<rect class="screen-preview-webview-placeholder" fill="url(#sp-webview-hatch)" x="${safe(g.x)}" y="${safe(g.y)}" width="${safe(g.w)}" height="${safe(g.h)}"/>`);
      body.push(svgText(labels.web ?? "WEB", g.x + 6, g.y + 14, "screen-preview-web-tag"));
      body.push("</g>");
      continue;
    }
    const clickable = /click|card/.test(k) || attr(a, "isClk", "clickable") === "true";
    const card = clickable && number(attr(a, "paddedSides", "paddingSides")) >= 3 && (number(attr(a, "parentRatio", "ratio"), g.p ? g.w / Math.max(1, g.p.w) : 1) < 0.85);
    const className = ["screen-preview-node", /btn|button|fab/.test(k) ? "screen-preview-control" : "", card ? "screen-preview-clickable-card" : ""].filter(Boolean).join(" ");
    const metadata = ` data-node-id="${safe(attr(a, "id"))}" data-package="${safe(attr(a, "pkg", "package"))}" data-event="${safe(attr(a, "e", "event"))}"`;
    body.push(`<rect class="${safe(className)}" x="${safe(g.x)}" y="${safe(g.y)}" width="${safe(g.w)}" height="${safe(g.h)}" rx="${safe(Math.min(8, g.h / 3))}"${metadata}${card ? ` aria-label="${safe(label || labels.card || "Open")}"` : ""}/>`);
    body.push(gapMarkup(node, g, { showGaps, rtl, inWeb: false }));
    if (clipped) {
      clipDefs.push(`<clipPath id="${safe(clipId)}"><rect x="${safe(g.x)}" y="${safe(g.y)}" width="${safe(g.w)}" height="${safe(g.h)}"/></clipPath>`);
      body.push(`<g class="screen-preview-clipped-text" clip-path="url(#${safe(clipId)})">`);
      body.push(svgText(type ? "••••••" : label, g.x + 4, g.y + Math.min(g.h - 2, 16), "screen-preview-text screen-preview-font-floor", ` data-font-floor="${safe(0.85)}"`));
      body.push("</g>");
      body.push(`<path class="screen-preview-scroll-track" d="M${safe(g.x + g.w - 2)} ${safe(g.y + 2)}v${safe(Math.max(0, g.h - 4))}" aria-hidden="true"/>`);
      body.push(`<path class="screen-preview-truncation-footer" d="M${safe(g.x)} ${safe(g.y + g.h - 1)}h${safe(g.w)}" aria-label="${safe(labels.truncated ?? "Truncated")}"/>`);
    } else if (label || type) {
      body.push(svgText(type ? "••••••" : label, g.x + 4, g.y + Math.min(g.h - 2, 16), "screen-preview-text"));
    }
    if (isPainted(node)) painted.push({ g, node });
    textNo += label.length;
  }

  const title = labels.title ?? snapshot?.title ?? "Screen preview";
  const desc = labels.description ?? snapshot?.description ?? "Monochrome structural screen preview";
  const pattern = `<pattern id="sp-webview-hatch" width="8" height="8" patternUnits="userSpaceOnUse"><path class="screen-preview-hatch-line" d="M-2 2L2-2M0 8L8 0M6 10L10 6"/></pattern>`;
  return `<svg class="screen-preview-svg screen-preview-${safe(mode)} screen-preview-${safe(theme)}" xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${safe(width)} ${safe(height)}" role="img" aria-labelledby="screen-preview-title screen-preview-description"><title id="screen-preview-title">${safe(title)}</title><desc id="screen-preview-description">${safe(desc)}</desc><defs>${pattern}${clipDefs.join("")}</defs>${body.join("")}</svg>`;
}
