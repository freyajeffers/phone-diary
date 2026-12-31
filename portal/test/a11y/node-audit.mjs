// @ts-check

const VOID_ELEMENTS = new Set([
  "area",
  "base",
  "br",
  "col",
  "embed",
  "hr",
  "img",
  "input",
  "link",
  "meta",
  "param",
  "source",
  "track",
  "wbr",
]);
const RAW_ELEMENTS = /<(script|style)\b[\s\S]*?<\/\1\s*>/gi;
const COMMENT = /<!--[\s\S]*?-->/g;
const ATTR_NAME = /^[A-Za-z_:][A-Za-z0-9:_.-]*/;
const HEADING = /^h([1-6])$/;
const CONTROL_TAGS = new Set(["button", "input", "select", "textarea"]);
const INPUT_NAME_TYPES = new Set(["button", "reset", "submit"]);

/** @typedef {{name: string, value: string|null}} Attribute */
/** @typedef {{name: string, value: string|null, start: number, end: number, closing: boolean, selfClosing: boolean, closeStart: number}} HtmlTag */
/** @typedef {{source: string, rule: string, message: string, offset: number, line: number}} Finding */

/**
 * Keep offsets stable while removing markup that is not rendered as document content.
 * The scanner is intentionally not a browser parser: it only needs deterministic checks
 * that can run from a clean Node install without a browser or network access.
 *
 * @param {string} html
 */
function analysisSource(html) {
  return html
    .replace(RAW_ELEMENTS, (match) => match.replace(/[^\n]/g, " "))
    .replace(COMMENT, (match) => match.replace(/[^\n]/g, " "));
}

/** @param {string} value @returns {Attribute[]} */
function parseAttributes(value) {
  /** @type {Attribute[]} */
  const attributes = [];
  let cursor = 0;
  while (cursor < value.length) {
    while (/\s/.test(value[cursor] ?? "")) cursor += 1;
    if (value[cursor] === "/") {
      cursor += 1;
      continue;
    }
    const nameMatch = ATTR_NAME.exec(value.slice(cursor));
    if (!nameMatch) {
      cursor += 1;
      continue;
    }
    const name = nameMatch[0].toLowerCase();
    cursor += nameMatch[0].length;
    while (/\s/.test(value[cursor] ?? "")) cursor += 1;
    let attributeValue = null;
    if (value[cursor] === "=") {
      cursor += 1;
      while (/\s/.test(value[cursor] ?? "")) cursor += 1;
      const quote = value[cursor];
      if (quote === "'" || quote === '"') {
        cursor += 1;
        const start = cursor;
        while (cursor < value.length && value[cursor] !== quote) cursor += 1;
        attributeValue = value.slice(start, cursor);
        if (value[cursor] === quote) cursor += 1;
      } else {
        const start = cursor;
        while (cursor < value.length && !/[\s>]/.test(value[cursor])) cursor += 1;
        attributeValue = value.slice(start, cursor);
      }
    }
    attributes.push({ name, value: attributeValue });
  }
  return attributes;
}

/** @param {HtmlTag} tag @param {string} name @returns {string|null} */
function attribute(tag, name) {
  return tag.attributes?.find((item) => item.name === name)?.value ?? null;
}

/** @param {HtmlTag} tag @param {string} name */
function hasAttribute(tag, name) {
  return Boolean(tag.attributes?.some((item) => item.name === name));
}

/**
 * Parse only start/end tags. Finding the tag terminator is quote-aware so an attribute
 * containing `>` does not shift every later finding.
 *
 * @param {string} html
 * @returns {(HtmlTag & {attributes: Attribute[]})[]}
 */
function parseTags(html) {
  /** @type {(HtmlTag & {attributes: Attribute[]})[]} */
  const tags = [];
  let cursor = 0;
  while (cursor < html.length) {
    const start = html.indexOf("<", cursor);
    if (start < 0) break;
    if (html.startsWith("<!--", start)) {
      const endComment = html.indexOf("-->", start + 4);
      cursor = endComment < 0 ? html.length : endComment + 3;
      continue;
    }
    let end = start + 1;
    let quote = null;
    while (end < html.length) {
      const character = html[end];
      if (quote) {
        if (character === quote) quote = null;
      } else if (character === '"' || character === "'") {
        quote = character;
      } else if (character === ">") {
        break;
      }
      end += 1;
    }
    if (end >= html.length) break;
    const raw = html.slice(start, end + 1);
    const match = /^<\s*(\/?)\s*([A-Za-z][A-Za-z0-9:.-]*)([\s\S]*?)\s*(\/?)>$/.exec(raw);
    cursor = end + 1;
    if (!match) continue;
    const closing = match[1] === "/";
    const name = match[2].toLowerCase();
    const body = match[3] ?? "";
    const selfClosing = !closing && (match[4] === "/" || VOID_ELEMENTS.has(name));
    tags.push({
      name,
      value: null,
      start,
      end: end + 1,
      closing,
      selfClosing,
      closeStart: html.length,
      attributes: closing ? [] : parseAttributes(body),
    });
  }
  return tags;
}

/** @param {string} value */
export function decodeText(value) {
  // Decode each entity exactly once. Chaining replacements would turn `&amp;lt;` into
  // `<`, so encoded text could be interpreted as markup by a later consumer.
  return value.replace(/&(?:nbsp|amp|lt|gt|quot|#39|#x[0-9a-f]+|#[0-9]+);/gi, (entity) => {
    const normalized = entity.toLowerCase();
    if (normalized === "&nbsp;") return " ";
    if (normalized === "&amp;") return "&";
    if (normalized === "&lt;") return "<";
    if (normalized === "&gt;") return ">";
    if (normalized === "&quot;") return '"';
    if (normalized === "&#39;") return "'";
    if (normalized.startsWith("&#x")) {
      return String.fromCodePoint(Number.parseInt(normalized.slice(3, -1), 16));
    }
    return String.fromCodePoint(Number.parseInt(normalized.slice(2, -1), 10));
  });
}

/** @param {string} html @param {number} start @param {number} end */
function textContent(html, start, end) {
  return decodeText(html.slice(start, end).replace(/<[^>]*>/g, " "))
    .replace(/\s+/g, " ")
    .trim();
}

/** @param {string} html @param {number} offset */
function lineAt(html, offset) {
  let line = 1;
  for (let cursor = 0; cursor < offset; cursor += 1) {
    if (html[cursor] === "\n") line += 1;
  }
  return line;
}

/** @param {string} html @param {string} source */
export function auditHtml(html, { source = "document" } = {}) {
  const input = analysisSource(html);
  const tags = parseTags(input);
  const starts = tags.filter((tag) => !tag.closing);
  const stack = [];
  for (const tag of tags) {
    if (tag.closing) {
      for (let index = stack.length - 1; index >= 0; index -= 1) {
        const open = stack[index];
        if (open.name !== tag.name) continue;
        open.closeStart = tag.start;
        stack.splice(index, 1);
        break;
      }
    } else if (!tag.selfClosing) {
      stack.push(tag);
    }
  }

  /** @type {Finding[]} */
  const findings = [];
  const add = (rule, message, offset) => {
    findings.push({ source, rule, message, offset, line: lineAt(html, offset) });
  };

  const htmlTag = starts.find((tag) => tag.name === "html");
  if (!htmlTag || !attribute(htmlTag, "lang")?.trim()) {
    add("missing-lang", "the document must declare a non-empty <html lang>", htmlTag?.start ?? 0);
  }

  for (const tag of starts) {
    if (tag.name === "img" || tag.name === "area") {
      if (!tag.attributes.some((item) => item.name === "alt")) {
        add("missing-alt", `<${tag.name}> must declare alt (use alt="" for decorative artwork)`, tag.start);
      }
    }
  }

  let previousHeading = 0;
  for (const tag of starts) {
    const heading = HEADING.exec(tag.name);
    if (!heading || hasAttribute(tag, "hidden") || attribute(tag, "aria-hidden") === "true") continue;
    const level = Number(heading[1]);
    if (previousHeading > 0 && level > previousHeading + 1) {
      add("heading-level", `heading jumps from h${previousHeading} to h${level}`, tag.start);
    }
    previousHeading = level;
  }

  /** @type {Map<string, (HtmlTag & {attributes: Attribute[]})[]>} */
  const ids = new Map();
  for (const tag of starts) {
    const id = attribute(tag, "id")?.trim();
    if (!id) continue;
    const matches = ids.get(id) ?? [];
    matches.push(tag);
    ids.set(id, matches);
  }
  for (const [id, matches] of ids) {
    for (const tag of matches.slice(1)) {
      add("duplicate-id", `id="${id}" appears more than once`, tag.start);
    }
  }

  const labels = starts
    .filter((tag) => tag.name === "label")
    .map((tag) => ({
      tag,
      forId: attribute(tag, "for")?.trim() ?? "",
      text: textContent(input, tag.end, tag.closeStart),
    }));
  const idTags = new Map();
  for (const tag of starts) {
    const id = attribute(tag, "id")?.trim();
    if (id) idTags.set(id, tag);
  }
  const hasName = (tag) => {
    const ariaLabel = attribute(tag, "aria-label")?.trim();
    if (ariaLabel) return true;
    const title = attribute(tag, "title")?.trim();
    if (title) return true;
    const labelledBy = attribute(tag, "aria-labelledby")?.trim();
    if (labelledBy) {
      const references = labelledBy.split(/\s+/).filter(Boolean);
      if (references.length > 0 && references.every((id) => {
        const referenced = idTags.get(id);
        return referenced && textContent(input, referenced.end, referenced.closeStart);
      })) return true;
    }
    const id = attribute(tag, "id")?.trim();
    if (id && labels.some((label) => label.forId === id && label.text)) return true;
    if (labels.some((label) => tag.start > label.tag.start && tag.start < label.tag.closeStart && label.text)) return true;
    if (tag.name === "button") return Boolean(textContent(input, tag.end, tag.closeStart));
    if (tag.name === "input") {
      const type = (attribute(tag, "type") ?? "text").toLowerCase();
      if (type === "hidden") return true;
      if (INPUT_NAME_TYPES.has(type)) return Boolean(attribute(tag, "value")?.trim());
      if (type === "image") return Boolean(attribute(tag, "alt")?.trim());
    }
    return false;
  };

  for (const tag of starts) {
    if (!CONTROL_TAGS.has(tag.name)) continue;
    if (hasAttribute(tag, "hidden") || attribute(tag, "aria-hidden") === "true") continue;
    if (!hasName(tag)) {
      add("unlabelled-control", `<${tag.name}> must have an accessible name`, tag.start);
    }
  }

  return findings.sort((left, right) => left.offset - right.offset || left.rule.localeCompare(right.rule));
}

/** @param {Finding[]} findings */
export function formatFindings(findings) {
  return findings
    .map((finding) => `${finding.source}: ${finding.rule} (line ${finding.line}): ${finding.message}`)
    .join("\n");
}
