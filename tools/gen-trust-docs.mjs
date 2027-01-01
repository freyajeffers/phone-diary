#!/usr/bin/env node
// Generates portal trust pages, Android offline raw notices, and PRIVACY.md from one
// canonical structured source (`docs/trust-docs.md`).
//
// Usage:
//   node tools/gen-trust-docs.mjs          # regenerate all outputs
//   node tools/gen-trust-docs.mjs --check  # exit 1 if any output drifted from docs/trust-docs.md
//
// Zero external dependencies: uses only built-in Node modules.

import { mkdir, readFile, writeFile } from "node:fs/promises";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
export const REPO_ROOT = resolve(here, "..");
export const CANONICAL_SOURCE = join(REPO_ROOT, "docs", "trust-docs.md");

const REQUIRED_SECTIONS = [
  "en/privacy",
  "en/privacy_repo_extras",
  "es/privacy",
  "en/security",
  "es/security",
];

/** @param {string} text */
export function escapeHtml(text) {
  return String(text)
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;");
}

/**
 * Parse `docs/trust-docs.md` into a map of section key -> markdown body.
 * Sections are delimited by `<!-- section: key -->` comments.
 *
 * @param {string} source
 * @returns {Map<string, string>}
 */
export function parseTrustDocs(source) {
  const normalized = source.replace(/\r\n/g, "\n");
  const marker = /^<!--\s*section:\s*([a-z0-9_/-]+)\s*-->$/gm;
  /** @type {{ key: string, bodyStart: number, markerStart: number }[]} */
  const matches = [];
  for (const match of normalized.matchAll(marker)) {
    matches.push({
      key: match[1],
      markerStart: match.index ?? 0,
      bodyStart: (match.index ?? 0) + match[0].length,
    });
  }
  /** @type {Map<string, string>} */
  const sections = new Map();
  for (let i = 0; i < matches.length; i += 1) {
    const current = matches[i];
    const nextStart = i + 1 < matches.length ? matches[i + 1].markerStart : normalized.length;
    const body = normalized.slice(current.bodyStart, nextStart).trim();
    if (sections.has(current.key)) {
      throw new Error(`duplicate section in docs/trust-docs.md: ${current.key}`);
    }
    sections.set(current.key, body);
  }
  for (const key of REQUIRED_SECTIONS) {
    if (!sections.has(key) || !sections.get(key)) {
      throw new Error(`missing required section in docs/trust-docs.md: ${key}`);
    }
  }
  return sections;
}

/**
 * Split a Markdown table row `| a | b |` into trimmed cell strings.
 * @param {string} line
 * @returns {string[]}
 */
function parseTableRow(line) {
  return line
    .trim()
    .replace(/^\|/, "")
    .replace(/\|$/, "")
    .split("|")
    .map((cell) => cell.trim());
}

/** @param {string} line */
function isTableSeparator(line) {
  const trimmed = line.trim();
  if (!trimmed.startsWith("|")) return false;
  return parseTableRow(trimmed).every((cell) => /^:?-{3,}:?$/.test(cell));
}

/**
 * Parse a Markdown section into block AST nodes.
 * @param {string} markdown
 * @returns {{ title: string, blocks: Array<
 *   | { type: "heading", level: number, text: string }
 *   | { type: "paragraph", text: string }
 *   | { type: "list", ordered: boolean, items: string[] }
 *   | { type: "table", headers: string[], rows: string[][] }
 * > }}
 */
function parseBlocks(markdown) {
  const lines = markdown.replace(/\r\n/g, "\n").split("\n");
  let title = "";
  /** @type {Array<any>} */
  const blocks = [];
  let i = 0;

  while (i < lines.length) {
    const raw = lines[i];
    const trimmed = raw.trim();
    if (trimmed === "") {
      i += 1;
      continue;
    }

    const heading = /^(#{1,3})\s+(.+)$/.exec(trimmed);
    if (heading) {
      const level = heading[1].length;
      const text = heading[2].trim();
      if (level === 1 && !title) {
        title = text;
      } else {
        blocks.push({ type: "heading", level, text });
      }
      i += 1;
      continue;
    }

    if (trimmed.startsWith("|") && i + 1 < lines.length && isTableSeparator(lines[i + 1])) {
      const headers = parseTableRow(trimmed);
      i += 2;
      /** @type {string[][]} */
      const rows = [];
      while (i < lines.length && lines[i].trim().startsWith("|")) {
        rows.push(parseTableRow(lines[i]));
        i += 1;
      }
      blocks.push({ type: "table", headers, rows });
      continue;
    }

    if (/^-\s+/.test(trimmed)) {
      /** @type {string[]} */
      const items = [];
      while (i < lines.length && /^-\s+/.test(lines[i].trim())) {
        items.push(lines[i].trim().replace(/^-\s+/, ""));
        i += 1;
      }
      blocks.push({ type: "list", ordered: false, items });
      continue;
    }

    if (/^\d+\.\s+/.test(trimmed)) {
      /** @type {string[]} */
      const items = [];
      while (i < lines.length && /^\d+\.\s+/.test(lines[i].trim())) {
        items.push(lines[i].trim().replace(/^\d+\.\s+/, ""));
        i += 1;
      }
      blocks.push({ type: "list", ordered: true, items });
      continue;
    }

    /** @type {string[]} */
    const paragraphLines = [];
    while (
      i < lines.length &&
      lines[i].trim() !== "" &&
      !/^#{1,3}\s+/.test(lines[i].trim()) &&
      !/^-\s+/.test(lines[i].trim()) &&
      !/^\d+\.\s+/.test(lines[i].trim()) &&
      !(lines[i].trim().startsWith("|") && i + 1 < lines.length && isTableSeparator(lines[i + 1]))
    ) {
      paragraphLines.push(lines[i].trim());
      i += 1;
    }
    blocks.push({ type: "paragraph", text: paragraphLines.join(" ") });
  }

  return { title, blocks };
}

/**
 * Render inline Markdown (`code`, **bold**, *italic*, [label](/path)) to safe escaped HTML.
 * Only relative portal paths starting with `/` (and not `//`) become anchors.
 *
 * @param {string} text
 * @returns {string}
 */
function renderInlineHtml(text) {
  const tokenPattern = /(`[^`]+`|\*\*[^*]+\*\*|\*[^*]+\*|\[[^\]]+\]\([^)]+\))/g;
  let result = "";
  let lastIndex = 0;

  for (const match of text.matchAll(tokenPattern)) {
    const start = match.index ?? 0;
    if (start > lastIndex) {
      result += escapeHtml(text.slice(lastIndex, start));
    }
    const token = match[0];
    if (token.startsWith("`") && token.endsWith("`")) {
      result += `<code>${escapeHtml(token.slice(1, -1))}</code>`;
    } else if (token.startsWith("**") && token.endsWith("**")) {
      result += `<strong>${escapeHtml(token.slice(2, -2))}</strong>`;
    } else if (token.startsWith("*") && token.endsWith("*")) {
      result += `<em>${escapeHtml(token.slice(1, -1))}</em>`;
    } else {
      const link = /^\[([^\]]+)\]\(([^)]+)\)$/.exec(token);
      if (link) {
        const label = escapeHtml(link[1]);
        const href = link[2].trim();
        if (href.startsWith("/") && !href.startsWith("//")) {
          result += `<a href="${escapeHtml(href)}">${label}</a>`;
        } else {
          result += label;
        }
      } else {
        result += escapeHtml(token);
      }
    }
    lastIndex = start + token.length;
  }

  if (lastIndex < text.length) {
    result += escapeHtml(text.slice(lastIndex));
  }
  return result;
}

/**
 * Strip inline Markdown markers into clean plain text for Android raw resources.
 * @param {string} text
 * @returns {string}
 */
function renderInlinePlain(text) {
  return text
    .replace(/\[([^\]]+)\]\(([^)]+)\)/g, "$1")
    .replace(/\*\*([^*]+)\*\*/g, "$1")
    .replace(/\*([^*]+)\*/g, "$1")
    .replace(/`([^`]+)`/g, "$1");
}

/**
 * Render one Markdown section to safe static HTML for the portal.
 * @param {string} markdown
 * @returns {{ title: string, html: string }}
 */
export function renderHtml(markdown) {
  const { title, blocks } = parseBlocks(markdown);
  /** @type {string[]} */
  const parts = [`<h1>${escapeHtml(title)}</h1>`];
  let firstParagraph = true;

  for (const block of blocks) {
    if (block.type === "heading") {
      const tag = block.level === 2 ? "h2" : "h3";
      parts.push(`<${tag}>${renderInlineHtml(block.text)}</${tag}>`);
      firstParagraph = false;
    } else if (block.type === "paragraph") {
      const cls = firstParagraph ? ' class="lede"' : "";
      parts.push(`<p${cls}>${renderInlineHtml(block.text)}</p>`);
      firstParagraph = false;
    } else if (block.type === "list") {
      const tag = block.ordered ? "ol" : "ul";
      const items = block.items.map((item) => `  <li>${renderInlineHtml(item)}</li>`).join("\n");
      parts.push(`<${tag}>\n${items}\n</${tag}>`);
      firstParagraph = false;
    } else if (block.type === "table") {
      const head = block.headers
        .map((header) => `<th scope="col">${renderInlineHtml(header)}</th>`)
        .join("");
      const body = block.rows
        .map((row) => {
          const cells = row
            .map((cell, index) => {
              const label = block.headers[index] ? ` data-label="${escapeHtml(renderInlinePlain(block.headers[index]))}"` : "";
              return `<td${label}>${renderInlineHtml(cell)}</td>`;
            })
            .join("");
          return `    <tr>${cells}</tr>`;
        })
        .join("\n");
      parts.push(
        `<table class="table-cards">\n  <thead><tr>${head}</tr></thead>\n  <tbody>\n${body}\n  </tbody>\n</table>`,
      );
      firstParagraph = false;
    }
  }

  return { title, html: parts.join("\n") };
}

/**
 * Render one Markdown section to plain text for Android offline `res/raw/` display.
 * @param {string} markdown
 * @returns {string}
 */
export function renderPlainText(markdown) {
  const { title, blocks } = parseBlocks(markdown);
  /** @type {string[]} */
  const parts = [];
  if (title) {
    parts.push(`${title.toUpperCase()}\n${"=".repeat(title.length)}`);
  }

  for (const block of blocks) {
    if (block.type === "heading") {
      parts.push(`${renderInlinePlain(block.text)}\n${"-".repeat(renderInlinePlain(block.text).length)}`);
    } else if (block.type === "paragraph") {
      parts.push(renderInlinePlain(block.text));
    } else if (block.type === "list") {
      const lines = block.items.map((item, idx) =>
        block.ordered ? `${idx + 1}. ${renderInlinePlain(item)}` : `• ${renderInlinePlain(item)}`,
      );
      parts.push(lines.join("\n"));
    } else if (block.type === "table") {
      const lines = block.rows.map((row) => {
        const cleaned = row.map((cell) => renderInlinePlain(cell));
        if (cleaned.length >= 3) {
          return `• ${cleaned[0]}: ${cleaned[1]} (${cleaned[2]})`;
        }
        return `• ${cleaned.join(" — ")}`;
      });
      parts.push(lines.join("\n"));
    }
  }

  return parts.join("\n\n");
}

/**
 * Build the generated portal JS module source.
 * @param {Map<string, string>} sections
 * @returns {string}
 */
function buildPortalModule(sections) {
  const pages = {
    privacy: {
      en: renderHtml(sections.get("en/privacy") ?? ""),
      es: renderHtml(sections.get("es/privacy") ?? ""),
    },
    security: {
      en: renderHtml(sections.get("en/security") ?? ""),
      es: renderHtml(sections.get("es/security") ?? ""),
    },
  };
  return (
    "// @ts-check\n" +
    "// Generated by tools/gen-trust-docs.mjs from docs/trust-docs.md. Do not edit directly.\n" +
    "\n" +
    "/** @type {Record<'privacy' | 'security', Record<'en' | 'es', { title: string, html: string }>>} */\n" +
    `export const TRUST_DOCS = Object.freeze(${JSON.stringify(pages, null, 2)});\n`
  );
}

/**
 * Build the generated repository PRIVACY.md.
 * @param {Map<string, string>} sections
 * @returns {string}
 */
function buildRepoPrivacyMd(sections) {
  const privacy = sections.get("en/privacy") ?? "";
  const extras = sections.get("en/privacy_repo_extras") ?? "";
  return (
    "<!-- Generated by tools/gen-trust-docs.mjs from docs/trust-docs.md. Do not edit directly. -->\n" +
    `${privacy}\n\n${extras}\n`
  );
}

/**
 * Build an Android res/raw plain-text notice combining privacy, security, and honest limits.
 * @param {string} privacyMd
 * @param {string} securityMd
 * @returns {string}
 */
function buildAndroidNotice(privacyMd, securityMd) {
  return `${renderPlainText(privacyMd)}\n\n\n${renderPlainText(securityMd)}\n`;
}

/**
 * Generate every expected artifact as an absolute-path -> content map.
 * @param {string} sourceMarkdown
 * @param {string} [root]
 * @returns {Map<string, string>}
 */
export function generateFiles(sourceMarkdown, root = REPO_ROOT) {
  const sections = parseTrustDocs(sourceMarkdown);
  /** @type {Map<string, string>} */
  const files = new Map();
  files.set(join(root, "portal", "src", "lib", "trust-docs-generated.js"), buildPortalModule(sections));
  files.set(
    join(root, "android", "app", "src", "main", "res", "raw", "trust_notice.txt"),
    buildAndroidNotice(sections.get("en/privacy") ?? "", sections.get("en/security") ?? ""),
  );
  files.set(
    join(root, "android", "app", "src", "main", "res", "raw-es", "trust_notice.txt"),
    buildAndroidNotice(sections.get("es/privacy") ?? "", sections.get("es/security") ?? ""),
  );
  files.set(join(root, "PRIVACY.md"), buildRepoPrivacyMd(sections));
  return files;
}

/**
 * Compare expected generated outputs against files currently on disk.
 * @param {Map<string, string>} files
 * @param {string} [root]
 * @returns {Promise<string[]>} relative paths that differ or are missing
 */
export async function findDriftedFiles(files, root = REPO_ROOT) {
  /** @type {string[]} */
  const drifted = [];
  for (const [filePath, expected] of files) {
    let current = "";
    try {
      current = await readFile(filePath, "utf8");
    } catch {
      current = "";
    }
    if (current !== expected) {
      drifted.push(filePath.slice(root.length + 1));
    }
  }
  return drifted;
}

async function main() {
  const check = process.argv.includes("--check");
  const source = await readFile(CANONICAL_SOURCE, "utf8");
  const files = generateFiles(source, REPO_ROOT);

  if (check) {
    const drifted = await findDriftedFiles(files, REPO_ROOT);
    if (drifted.length > 0) {
      process.stderr.write(
        `trust docs drifted from docs/trust-docs.md (${drifted.length}):\n  ${drifted.join("\n  ")}\n` +
          "run `node tools/gen-trust-docs.mjs`\n",
      );
      return 1;
    }
    process.stdout.write(`trust docs match docs/trust-docs.md (${files.size} files)\n`);
    return 0;
  }

  for (const [filePath, content] of files) {
    await mkdir(dirname(filePath), { recursive: true });
    await writeFile(filePath, content, "utf8");
  }
  process.stdout.write(`wrote ${files.size} trust doc artifacts from docs/trust-docs.md\n`);
  return 0;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().then((code) => process.exit(code));
}
