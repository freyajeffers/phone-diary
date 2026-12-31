// @ts-check
import { readFile } from "node:fs/promises";
import { basename, resolve } from "node:path";

import { auditHtml, formatFindings } from "./node-audit.mjs";

/** @typedef {{source: string, html: string}} Document */

/** @param {string[]} args @returns {string[]} */
function fixturePaths(args) {
  /** @type {string[]} */
  const paths = [];
  for (let index = 0; index < args.length; index += 1) {
    if (args[index] !== "--fixture") {
      throw new Error(`unknown argument: ${args[index]}`);
    }
    const path = args[index + 1];
    if (!path || path.startsWith("--")) {
      throw new Error("--fixture requires an HTML file path");
    }
    paths.push(resolve(path));
    index += 1;
  }
  return paths;
}

/** @returns {Promise<Document[]>} */
async function defaultDocuments() {
  // Keep this import out of fixture mode. A fixture audit is a pure Node/stdlib check and
  // never loads the Portal runtime, a browser, or a package that could trigger a download.
  const [{ RENDERS }, { documentFor }] = await Promise.all([
    import("./pages.mjs"),
    import("./serve.mjs"),
  ]);
  return RENDERS.map((render) => ({ source: render.name, html: documentFor(render) }));
}

/** @returns {Promise<number>} */
async function main() {
  const paths = fixturePaths(process.argv.slice(2));
  /** @type {Document[]} */
  const documents = paths.length > 0
    ? await Promise.all(paths.map(async (path) => ({ source: basename(path), html: await readFile(path, "utf8") })))
    : await defaultDocuments();
  const findings = documents.flatMap((document) => auditHtml(document.html, { source: document.source }));
  if (findings.length > 0) {
    console.error(`A11Y NODE: FAIL (${findings.length} finding(s))`);
    console.error(formatFindings(findings));
    return 1;
  }
  console.log(`A11Y NODE: PASS (${documents.length} document(s))`);
  return 0;
}

main()
  .then((status) => {
    process.exitCode = status;
  })
  .catch((error) => {
    console.error(`A11Y NODE: ERROR: ${error instanceof Error ? error.message : String(error)}`);
    process.exitCode = 2;
  });
