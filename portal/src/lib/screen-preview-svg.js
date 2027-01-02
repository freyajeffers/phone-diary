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
    // Nested values (a b rect, an attrs sub-object) stay objects: geometry reads them.
    return Object.fromEntries(Object.entries(source).map(([key, value]) => [key, value ?? ""]));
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

function withParents(node, parent = null) {
  if (!node || typeof node !== "object") return node;
  const copy = { ...node, parent };
  copy.children = Array.isArray(node.children)
    ? node.children.map((child) => withParents(child, copy))
    : [];
  return copy;
}

function childrenOf(snapshot) {
  if (Array.isArray(snapshot?.nodes)) {
    return withParents({ name: "root", attrs: attrsOf(snapshot), children: snapshot.nodes });
  }
  if (Array.isArray(snapshot?.elements)) {
    return withParents({ name: "root", attrs: attrsOf(snapshot), children: snapshot.elements });
  }
  if (Array.isArray(snapshot?.windows)) {
    // The v1 wire document: one entry per accessibility window. The active app window
    // defines the frame; metadata-only sys and ime windows render as inset bands.
    const win = snapshot.windows.find((entry) => entry && entry.root) ?? snapshot.windows[0] ?? {};
    const bounds = win.b && typeof win.b === "object" ? win.b : {};
    const originX = number(bounds.l);
    const originY = number(bounds.t);
    const bands = snapshot.windows
      .filter((entry) => entry && !entry.root && (entry.t === "sys" || entry.t === "ime") && entry.b && typeof entry.b === "object")
      .map((entry) => ({ name: entry.t, attrs: { role: entry.t, b: entry.b }, children: [] }));
    const children = [...(win.root ? [win.root] : []), ...bands];
    return withParents({
      name: "root",
      attrs: {
        width: String(Math.max(1, number(bounds.r) - originX)),
        height: String(Math.max(1, number(bounds.b) - originY)),
        originX: String(originX),
        originY: String(originY),
      },
      children,
    });
  }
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
  // b is either a {l,t,r,b} rect object or a bottom edge, depending on the shape.
  const rect = a.b && typeof a.b === "object" && !Array.isArray(a.b) ? attrsOf(a.b) : {};
  const hasRect = Object.keys(rect).length > 0;
  const x = number(attr(a, "x", "left", "l"), number(attr(rect, "l", "left")));
  const y = number(attr(a, "y", "top", "t"), number(attr(rect, "t", "top")));
  const w = Math.max(0, number(attr(a, "w", "width"), number(attr(a, "r"), number(attr(rect, "r", "right"))) - x));
  const explicitHeight = attr(a, "height", hasRect ? "" : "h");
  const h = Math.max(0, explicitHeight !== "" ? number(explicitHeight) : number(attr(a, "b", "bottom"), number(attr(rect, "b", "bottom"))) - y);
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

function isPasswordNode(node) {
  if (!node || typeof node !== "object") return false;
  const a = attrsOf(node.attrs ?? node);
  const k = kind(node);
  return (
    k.includes("password") ||
    String(attr(a, "inputType", "type")).toLowerCase() === "password" ||
    (number(attr(a, "f", "flags")) & 0x80) !== 0 ||
    String(attr(a, "pw", "password", "isPassword")).toLowerCase() === "true"
  );
}

function textOf(node) {
  if (isPasswordNode(node)) return "";
  const a = attrsOf(node.attrs ?? node);
  // t/d are the compact wire aliases (v1 uses d for the description and desc/err in JSON);
  // hint is the JSON name for the same field the Android side calls hint.
  const text = attr(a, "text", "label", "value", "content", "t", "d", "desc", "hint", "err") || String(node.text ?? "").trim();
  // `h` is the compact alias for both height and hint. Geometry claims it when it is a
  // number, so it is read as hint text only when it is not one.
  const h = attr(a, "h");
  return decodeXml(text || (h && !Number.isFinite(Number.parseFloat(h)) ? h : ""));
}

/** The first non-empty text in this subtree, so a WebView with only text children reads as populated. */
function firstText(node) {
  if (!node || typeof node !== "object") return "";
  const own = textOf(node);
  if (own) return own;
  for (const child of Array.isArray(node.children) ? node.children : []) {
    const found = firstText(child);
    if (found) return found;
  }
  return "";
}

/** Normalize text for parent/child deduplication inside WebViews. */
function normText(value) {
  return String(value ?? "").replace(/\s+/g, " ").trim().toLowerCase();
}

/** Collect non-empty text strings from visible, in-clip descendants (excluding the node itself). */
function descendantTexts(node, clipRect, rootX, rootY, scale, out = []) {
  for (const child of Array.isArray(node?.children) ? node.children : []) {
    const raw = geometry(child, null);
    const cw = raw ? raw.w * scale : 0;
    const ch = raw ? raw.h * scale : 0;
    const cx = raw ? (raw.x - rootX) * scale : 0;
    const cy = raw ? (raw.y - rootY) * scale : 0;
    const visible =
      cw > 0 &&
      ch > 0 &&
      (!clipRect ||
        (cx < clipRect.x + clipRect.w &&
          cx + cw > clipRect.x &&
          cy < clipRect.y + clipRect.h &&
          cy + ch > clipRect.y));
    if (visible) {
      const t = textOf(child);
      if (t) out.push(t);
    }
    descendantTexts(child, clipRect, rootX, rootY, scale, out);
  }
  return out;
}

/**
 * True when a WebView container's own label/contentDescription merely repeats
 * text already rendered by its visible, in-clip descendant nodes.
 */
function isRedundantWebParentText(node, label, clipRect, rootX, rootY, scale) {
  if (!label || !Array.isArray(node?.children) || node.children.length === 0) return false;
  const normLabel = normText(label);
  if (!normLabel) return false;
  const kids = descendantTexts(node, clipRect, rootX, rootY, scale);
  if (kids.length === 0) return false;
  if (kids.some((k) => normText(k) === normLabel)) return true;
  const joined = normText(kids.join(" "));
  return containsCompletePhrase(joined, normLabel);
}

/**
 * Match `needle` inside `haystack` only on non-word boundaries so short parent labels
 * (e.g. "Off") are not suppressed by unrelated longer descendant words (e.g. "Office").
 */
function containsCompletePhrase(haystack, needle) {
  if (haystack === needle) return true;
  if (haystack.length < needle.length) return false;
  let from = 0;
  while (from <= haystack.length - needle.length) {
    const idx = haystack.indexOf(needle, from);
    if (idx === -1) return false;
    const before = idx === 0 ? "" : haystack[idx - 1];
    const after = idx + needle.length === haystack.length ? "" : haystack[idx + needle.length];
    const leftOk = !before || !/[\p{L}\p{N}_]/u.test(before);
    const rightOk = !after || !/[\p{L}\p{N}_]/u.test(after);
    if (leftOk && rightOk) return true;
    from = idx + 1;
  }
  return false;
}

/**
 * Compute a viewBox-proportional font size (SVG presentation attribute, never inline CSS)
 * so physical-pixel snapshots (e.g. 1080x2400) remain legible when scaled down in the portal.
 */
function scaledFontAttrs(viewScale, nodeHeight, base = 11) {
  if (viewScale <= 1) return { size: base, attr: "" };
  const clamped = Math.round(Math.max(9 * viewScale, Math.min(18 * viewScale, nodeHeight * 0.58)) * 100) / 100;
  return { size: clamped, attr: ` font-size="${safe(clamped)}"` };
}

function isWeb(node) {
  const k = kind(node);
  return k.includes("webview") || k.trim() === "web" || attr(attrsOf(node.attrs ?? node), "web", "inWeb") === "true";
}

/** True for a node whose own marker says it is web content, or that sits inside a WebView. */
function isInsideWeb(node) {
  const a = attrsOf(node.attrs ?? node);
  if (attr(a, "inWeb", "web") === "true") return true;
  for (let parent = node.parent; parent; parent = parent.parent) {
    if (isWeb(parent)) return true;
  }
  return false;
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

/** True when this node, not just the screen, reads right to left. */
function isRtl(node) {
  const a = attrsOf(node.attrs ?? node);
  if (attr(a, "rtl") === "true") return true;
  return ["rtl", "right-to-left"].includes(String(attr(a, "dir", "direction")).toLowerCase());
}

function gapMarkup(node, g, { showGaps, rtl, inWeb, scale = 1 }) {
  if (!showGaps || rtl || inWeb) return "";
  const a = attrsOf(node.attrs ?? node);
  const dp = Math.max(0.01, number(attr(a, "dp", "density"), 1));
  // Gaps arrive in physical pixels like every other attribute; g is already scaled.
  const leading = number(attr(a, "leadingGap", "leftGap", "gap")) * scale;
  const right = number(attr(a, "rightGap")) * scale;
  const rowH = number(attr(a, "rowH", "lineHeight"), g.h) * (attr(a, "rowH", "lineHeight") !== undefined ? scale : 1);
  // Only a real chat indent is drawn: too small is a margin, too large is a layout column,
  // a tight right edge means the row is full, and a tall row is not a bubble line.
  if (leading < 18 * dp || leading > 72 * dp || right <= 24 * dp || leading > rowH * 1.4) return "";
  return `<path class="screen-preview-chat-gap" d="M${safe(g.x)} ${safe(g.y + g.h / 2)}h-${safe(leading)}" aria-hidden="true"/>`;
}

/** @param {unknown} snapshot @param {{mode?: string, showGaps?: boolean, labels?: object, width?: number|string, height?: number|string}} options */
export function renderScreenPreviewSvg(snapshot, { mode = "schematic", showGaps = true, labels = {}, width: sourceWidth, height: sourceHeight } = {}) {
  const root = childrenOf(snapshot);
  const rootAttrs = attrsOf(root.attrs ?? {});
  const rootBounds = attrsOf(attr(rootAttrs, "b", "bounds"));
  const rootX = number(attr(rootAttrs, "originX"), number(attr(rootBounds, "l", "left", "x")));
  const rootY = number(attr(rootAttrs, "originY"), number(attr(rootBounds, "t", "top", "y")));
  // Keep the source screenshot's physical pixel coordinate space. The bounds are part of
  // the recorded payload, so scaling them into a logical 360-unit canvas would change the
  // meaning of every coordinate and stretch/crop the preview when it is consumed as SVG.
  const rawWidth = Math.max(1, number(sourceWidth, number(attr(rootAttrs, "width", "screen_width_px", "w"), number(attr(rootBounds, "r", "right")) - rootX || 360)));
  const rawHeight = Math.max(1, number(sourceHeight, number(attr(rootAttrs, "height", "screen_height_px", "h"), number(attr(rootBounds, "b", "bottom")) - rootY || 720)));
  const scale = 1;
  const round2 = (v) => Math.round(v * 100) / 100;
  const width = round2(rawWidth);
  const height = round2(rawHeight);
  const viewScale = Math.max(1, round2(width / 360));
  const theme = String(attr(rootAttrs, "theme", "appearance", "palette") || snapshot?.theme || "light").toLowerCase();
  const rtl = String(attr(rootAttrs, "direction", "dir", "localeDirection") || snapshot?.direction || "").toLowerCase() === "rtl";
  const nodes = allNodes(root).filter((node) => node !== root);
  const clipDefs = [];
  const body = [];
  const painted = [];
  const fontSizes = nodes
    .map((node) => number(attr(attrsOf(node.attrs ?? node), "fs", "fontSize", "textSize"), 0))
    .filter((size) => size > 0)
    .sort((left, right) => left - right);
  // The clip floor is relative to the snapshot's own type scale, so a dense list keeps its
  // hierarchy and a sparse one is never shrunk past readability.
  const medianFs = fontSizes.length
    ? fontSizes.length % 2
      ? fontSizes[(fontSizes.length - 1) / 2]
      : (fontSizes[fontSizes.length / 2 - 1] + fontSizes[fontSizes.length / 2]) / 2
    : 12;
  const fontFloor = Math.round(medianFs * 0.85 * 100) / 100;
  let clipNo = 0;
  let webNo = 0;
  let textNo = 0;
  const webClipByNode = new WeakMap();
  const webBoundsByNode = new WeakMap();
  const webTextNodes = [];
  const flushWebText = () => {
    if (webTextNodes.length > 0) {
      body.push(...webTextNodes);
      webTextNodes.length = 0;
    }
  };

  for (const node of nodes) {
    const a = attrsOf(node.attrs ?? node);
    const raw = geometry(node, node.parent);
    const g = {
      x: round2((raw.x - rootX) * scale),
      y: round2((raw.y - rootY) * scale),
      w: round2(raw.w * scale),
      h: round2(raw.h * scale),
      p: raw.p ? {
        x: round2((raw.p.x - rootX) * scale),
        y: round2((raw.p.y - rootY) * scale),
        w: round2(raw.p.w * scale),
        h: round2(raw.p.h * scale),
      } : null,
    };
    if (!g.w || !g.h) continue;
    const k = kind(node);
    if (node.name === "sys" || node.name === "ime") {
      const bandClass = node.name === "ime" ? "screen-preview-band-ime" : "screen-preview-band-sys";
      const bandLabel = node.name === "ime" ? (labels.ime ?? "KEYBOARD") : (labels.sys ?? "SYSTEM");
      // A name on a shape needs a role that permits one: a bare <rect> is a graphics
      // element with no role, and axe reports aria-label there as prohibited. The root
      // is a single image, but each labelled band is still a named region for callers
      // that walk the tree, so it says what it is.
      flushWebText();
      body.push(`<rect class="screen-preview-band ${bandClass}" x="${safe(g.x)}" y="${safe(g.y)}" width="${safe(g.w)}" height="${safe(g.h)}" role="img" aria-label="${safe(bandLabel)}"/>`);
      if (g.h >= 12) body.push(svgText(bandLabel, round2(g.x + 6), round2(g.y + Math.min(g.h - 3, 13)), "screen-preview-band-label"));
      continue;
    }
    const web = isWeb(node);
    const inWeb = isInsideWeb(node);
    const password = isPasswordNode(node);
    const label = textOf(node);
    if (inWeb && !web) {
      // Web content is clipped to its ancestor WebView: draw subtle card containers for
      // bounded multi-child blocks, and deduplicate container text already shown by children.
      let ancestorClip = "";
      let webBounds = null;
      for (let p = node.parent; p; p = p.parent) {
        if (webClipByNode.has(p)) {
          ancestorClip = webClipByNode.get(p);
          webBounds = webBoundsByNode.get(p) ?? null;
          break;
        }
      }
      const clipExtra = ancestorClip ? ` clip-path="url(#${safe(ancestorClip)})"` : "";
      if (password) {
        const pwLabel = labels.password ?? "PASSWORD";
        body.push(`<rect class="screen-preview-band screen-preview-band-password" x="${safe(g.x)}" y="${safe(g.y)}" width="${safe(g.w)}" height="${safe(g.h)}" role="img" aria-label="${safe(pwLabel)}"${clipExtra}/>`);
        if (g.h >= 12) {
          const { size: fs, attr: fsAttr } = scaledFontAttrs(viewScale, g.h, 9);
          const baseY = viewScale > 1
            ? round2(g.y + Math.min(g.h - 2 * viewScale, Math.max(fs, Math.round(fs * 1.15))))
            : round2(g.y + Math.min(g.h - 3, 13));
          webTextNodes.push(svgText(pwLabel, round2(g.x + 6 * viewScale), baseY, "screen-preview-band-label", `${clipExtra}${fsAttr}`));
        }
        continue;
      }
      const hasKids = Array.isArray(node.children) && node.children.length > 0;
      const isWebCard =
        hasKids &&
        webBounds &&
        g.w >= 48 * viewScale &&
        g.h >= 24 * viewScale &&
        g.w <= webBounds.w * 0.96 &&
        g.h <= webBounds.h * 0.85 &&
        (node.children.length >= 2 || /card|article|section|item|row|list/.test(k) || attr(a, "isClk", "clickable") === "true");
      if (isWebCard) {
        const cardRx = round2(Math.min(8 * viewScale, g.h / 4));
        body.push(`<rect class="screen-preview-web-card" x="${safe(g.x)}" y="${safe(g.y)}" width="${safe(g.w)}" height="${safe(g.h)}" rx="${safe(cardRx)}"${clipExtra} aria-hidden="true"/>`);
      }
      if (label && !isRedundantWebParentText(node, label, webBounds, rootX, rootY, scale)) {
        const { size: fs, attr: fsAttr } = scaledFontAttrs(viewScale, g.h, 11);
        const padX = round2(4 * viewScale);
        const baseY = round2(g.y + Math.min(g.h - 2 * viewScale, Math.max(fs, Math.round(fs * 1.15))));
        webTextNodes.push(svgText(label, round2(g.x + padX), baseY, "screen-preview-web-text", `${clipExtra}${fsAttr}`));
      }
      continue;
    }
    flushWebText();
    if (password) {
      const pwLabel = labels.password ?? "PASSWORD";
      body.push(`<rect class="screen-preview-band screen-preview-band-password" x="${safe(g.x)}" y="${safe(g.y)}" width="${safe(g.w)}" height="${safe(g.h)}" role="img" aria-label="${safe(pwLabel)}"/>`);
      if (g.h >= 12) {
        const { size: fs, attr: fsAttr } = scaledFontAttrs(viewScale, g.h, 9);
        const baseY = viewScale > 1
          ? round2(g.y + Math.min(g.h - 2 * viewScale, Math.max(fs, Math.round(fs * 1.15))))
          : round2(g.y + Math.min(g.h - 3, 13));
        body.push(svgText(pwLabel, round2(g.x + 6 * viewScale), baseY, "screen-preview-band-label", fsAttr));
      }
      continue;
    }
    const clipped = /(^|[ ,])(?:scr|list)(?:$|[ ,])/.test(`${attr(a, "cl", "container", "scrollClass")} ${k}`) || attr(a, "subClip", "clip") === "true";
    const clipId = `sp-clip-${clipNo++}`;
    const clickablePaint = /btn|fab|click/.test(k) || attr(a, "isClk", "clickable") === "true";
    // Only already-painted siblings can be covered: a later node overlapping an earlier one
    // is the case the halo exists for, and an earlier node must not be haloed retroactively.
    const siblingOverlap = painted.some((entry) => overlap(entry.g, g));
    if (siblingOverlap && clickablePaint) {
      const halo = 1.5 * Math.max(0.01, number(attr(a, "dp", "density"), 1));
      body.push(`<rect class="screen-preview-canvas-halo" x="${safe(g.x - halo)}" y="${safe(g.y - halo)}" width="${safe(g.w + halo * 2)}" height="${safe(g.h + halo * 2)}" rx="${safe(Math.min(8, g.h / 3))}" aria-hidden="true"/>`);
      body.push(`<rect class="screen-preview-overlap-fill" x="${safe(g.x)}" y="${safe(g.y)}" width="${safe(g.w)}" height="${safe(g.h)}" rx="${safe(Math.min(8, g.h / 3))}" aria-hidden="true"/>`);
    }
    if (isPainted(node)) painted.push({ g, node });
    if (web) {
      const id = `sp-web-clip-${webNo++}`;
      webClipByNode.set(node, id);
      webBoundsByNode.set(node, { x: g.x, y: g.y, w: g.w, h: g.h });
      clipDefs.push(`<clipPath id="${safe(id)}"><rect x="${safe(g.x)}" y="${safe(g.y)}" width="${safe(g.w)}" height="${safe(g.h)}"/></clipPath>`);
      body.push(`<g class="screen-preview-webview" clip-path="url(#${safe(id)})">`);
      const hasChildText = Array.isArray(node.children) && node.children.some((child) => Boolean(firstText(child)));
      const webLabel = label || firstText(node);
      if (webLabel) {
        body.push(`<rect class="screen-preview-webview-surface" x="${safe(g.x)}" y="${safe(g.y)}" width="${safe(g.w)}" height="${safe(g.h)}"/>`);
        // An explicit label is the WebView's own; suppress only a fallback that a child
        // already renders, so "Unique page title" is not lost to "Distinct page body".
        if (!hasChildText || label) {
          const webLabelFs = scaledFontAttrs(viewScale, g.h, 11);
          const webLabelX = round2(g.x + 6 * viewScale);
          const webLabelY = viewScale > 1
            ? round2(g.y + 13 * viewScale + Math.round(webLabelFs.size * 1.25))
            : round2(g.y + 28);
          body.push(svgText(webLabel, webLabelX, webLabelY, "screen-preview-web-text", webLabelFs.attr));
        }
      } else {
        body.push(`<rect class="screen-preview-webview-placeholder" fill="url(#sp-webview-hatch)" x="${safe(g.x)}" y="${safe(g.y)}" width="${safe(g.w)}" height="${safe(g.h)}"/>`);
      }
      const webTagFs = scaledFontAttrs(viewScale, 14 * viewScale, 10);
      body.push(svgText(labels.web ?? "WEB", round2(g.x + 6 * viewScale), round2(g.y + 13 * viewScale), "screen-preview-web-tag", webTagFs.attr));
      body.push("</g>");
      continue;
    }
    const clickable = /click|card/.test(k) || attr(a, "isClk", "clickable") === "true";
    const isButton = /btn|button|fab/.test(k);
    // The card surface is a hit target drawn only for a genuinely inset card: a control is
    // already a control, and a full-width or unpadded card is the row itself.
    const ratio = g.p && g.p.w > 0 ? g.w / g.p.w : number(attr(a, "parentRatio", "ratio"), 1);
    const card = clickable && !isButton && number(attr(a, "paddedSides", "paddingSides")) >= 3 && ratio < 0.85;
    const className = ["screen-preview-node", isButton ? "screen-preview-control" : "", card ? "screen-preview-clickable-card" : ""].filter(Boolean).join(" ");
    const metadata = ` data-node-id="${safe(attr(a, "id"))}" data-package="${safe(attr(a, "pkg", "package"))}" data-event="${safe(attr(a, "e", "event"))}"`;
    // The same rule for a named card: the label is the accessible name, so the shape
    // must carry the role that allows one (role="img" on a static diagram, not
    // role="button", which would promise an action the preview does not perform).
    body.push(`<rect class="${safe(className)}" x="${safe(g.x)}" y="${safe(g.y)}" width="${safe(g.w)}" height="${safe(g.h)}" rx="${safe(Math.min(8, g.h / 3))}"${metadata}${card ? ` role="img" aria-label="${safe(label || labels.card || "Open")}"` : ""}/>`);
    body.push(gapMarkup(node, g, { showGaps, rtl: rtl || isRtl(node), inWeb, scale }));
    if (clipped) {
      clipDefs.push(`<clipPath id="${safe(clipId)}"><rect x="${safe(g.x)}" y="${safe(g.y)}" width="${safe(g.w)}" height="${safe(g.h)}"/></clipPath>`);
      body.push(`<g class="screen-preview-clipped-text" clip-path="url(#${safe(clipId)})">`);
      body.push(svgText(label, g.x + 4, g.y + Math.min(g.h - 2, 16), "screen-preview-text screen-preview-font-floor", ` data-font-floor="${safe(fontFloor)}"`));
      body.push("</g>");
      body.push(`<path class="screen-preview-scroll-track" d="M${safe(g.x + g.w - 2)} ${safe(g.y + 2)}v${safe(Math.max(0, g.h - 4))}" aria-hidden="true"/>`);
      body.push(`<path class="screen-preview-truncation-footer" d="M${safe(g.x)} ${safe(g.y + g.h - 1)}h${safe(g.w)}" role="img" aria-label="${safe(labels.truncated ?? "Truncated")}"/>`);
    } else if (label) {
      const txtClip = `sp-txt-clip-${clipNo++}`;
      const { size: fs, attr: fsAttr } = scaledFontAttrs(viewScale, g.h, 11);
      const padX = round2(4 * viewScale);
      const baseY = viewScale > 1
        ? round2(g.y + Math.min(g.h - 2 * viewScale, Math.max(fs, Math.round(fs * 1.15))))
        : round2(g.y + Math.min(g.h - 2, 14));
      clipDefs.push(`<clipPath id="${safe(txtClip)}"><rect x="${safe(g.x)}" y="${safe(g.y)}" width="${safe(g.w)}" height="${safe(g.h)}"/></clipPath>`);
      body.push(svgText(label, round2(g.x + padX), baseY, "screen-preview-text", ` clip-path="url(#${safe(txtClip)})"${fsAttr}`));
    }
    textNo += label.length;
  }
  flushWebText();

  const title = labels.title ?? snapshot?.title ?? "Screen preview";
  const desc = labels.description ?? snapshot?.description ?? "Monochrome structural screen preview";
  const pattern = `<pattern id="sp-webview-hatch" width="8" height="8" patternUnits="userSpaceOnUse"><path class="screen-preview-hatch-line" d="M-2 2L2-2M0 8L8 0M6 10L10 6"/></pattern>`;
  return `<svg class="screen-preview-svg screen-preview-${safe(mode)} screen-preview-${safe(theme)}" xmlns="http://www.w3.org/2000/svg" width="${safe(width)}" height="${safe(height)}" viewBox="0 0 ${safe(width)} ${safe(height)}" role="img" aria-labelledby="screen-preview-title screen-preview-description"><title id="screen-preview-title">${safe(title)}</title><desc id="screen-preview-description">${safe(desc)}</desc><defs>${pattern}${clipDefs.join("")}</defs>${body.join("")}</svg>`;
}
