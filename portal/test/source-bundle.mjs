// @ts-check
// The portal's source as text, for the tests that pin wiring rather than behaviour.
//
// `src/index.js` starts a server at import time and cannot be imported, and the
// renderers are spread over `src/views/` since the Wave 03 split. These helpers are the
// one place that knows where the source lives, so a move is a change here rather than a
// change in every test.
//
// `route()` is the important one: a test that used to slice `app.get("/x", (c) => {` out
// of index.js now resolves the registration to the handler and returns the handler's own
// text, wherever it lives. The contract ("this route's handler contains X") is unchanged.
import { readFileSync, readdirSync } from "node:fs";
import { join, relative } from "node:path";

const ROOT = new URL("..", import.meta.url).pathname;

/** Every `.js` under `src/`, in a stable order. @param {string} [sub] */
function walk(sub = "src") {
  const out = [];
  for (const entry of readdirSync(join(ROOT, sub), { withFileTypes: true })) {
    const path = join(sub, entry.name);
    if (entry.isDirectory()) out.push(...walk(path));
    else if (entry.name.endsWith(".js")) out.push(path);
  }
  return out.sort();
}

/** Every `.js` under `src/`, in a stable order. @param {string} [sub] */
export function walkSourceFiles(sub = "src") {
  return walk(sub);
}

/** One file's text. @param {string} path relative to portal/ */
export function readSource(path) {
  return readFileSync(join(ROOT, path), "utf8");
}

/** All of `src/`, marked per file so a slice cannot silently cross modules. */
export function bundle() {
  return walk()
    .map((path) => `// ==== ${path} ====\n${readSource(path)}`)
    .join("\n");
}

/** The request half: the composition root and the route modules, where handlers live. */
export function handlersBundle() {
  return walk()
    .filter((path) => path === "src/index.js" || path.startsWith("src/routes/"))
    .map((path) => `// ==== ${path} ====\n${readSource(path)}`)
    .join("\n");
}

/** The rendering half: the barrel, the page modules, and the stylesheet sources. */
export function viewsBundle() {
  return walk()
    .filter((path) => path === "src/views.js" || path.startsWith("src/views/") || path.startsWith("src/styles/"))
    .map((path) => `// ==== ${path} ====\n${readSource(path)}`)
    .join("\n");
}

/** `src/index.js` alone — registrations and the middlewares stay here. */
export function indexSource() {
  return readSource("src/index.js");
}

const REGISTRATION = /^app\.(get|post|put|patch|delete|use)\("([^"]+)",\s*(.*)$/;

/**
 * Every route the app registers, with its handler's text.
 * @returns {Array<{method: string, path: string, handler: string | null, body: string}>}
 */
export function routes() {
  const source = indexSource();
  const lines = source.split("\n");
  const out = [];
  for (let i = 0; i < lines.length; i++) {
    const match = REGISTRATION.exec(lines[i]);
    if (!match) continue;
    const [, method, path, rest] = match;
    const named = /^([A-Za-z_$][\w$]*)\s*\);?\s*$/.exec(rest);
    if (named) {
      out.push({ method, path, handler: named[1], body: functionSource(named[1]) });
      continue;
    }
    let end = i;
    while (end < lines.length && lines[end] !== "});") end++;
    out.push({ method, path, handler: null, body: lines.slice(i, end + 1).join("\n") });
  }
  return out;
}

/**
 * The text of one exported handler, from its declaration to the next top-level one.
 * @param {string} name
 */
export function functionSource(name) {
  // Scoped to the request half: a route handler can share a name with a query helper
  // (`getDevice` is both), and the first match in the whole tree would be the wrong one.
  const all = handlersBundle();
  const start = all.search(new RegExp(`^export (?:async )?function ${name}\\(`, "m"));
  if (start < 0) return "";
  const rest = all.slice(start + 1);
  const next = rest.search(/\n(?:export |\/\/ ==== )/);
  return next < 0 ? all.slice(start) : all.slice(start, start + 1 + next);
}

/**
 * One route's handler text. Throws when the route is not registered, so a typo in a test
 * fails loudly instead of asserting against the empty string.
 * @param {string} path
 * @param {"get" | "post"} [method]
 */
export function route(path, method = "get") {
  const found = routes().find((r) => r.method === method && r.path === path);
  if (!found) throw new Error(`no ${method.toUpperCase()} ${path} in src/index.js`);
  return found.body;
}

/** Relative path from the portal directory, for messages. @param {string} path */
export function rel(path) {
  return relative(ROOT, join(ROOT, path));
}
