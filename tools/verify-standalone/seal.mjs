#!/usr/bin/env node
// @ts-check
// Seal `verify.html`'s inline CSP hashes.
//
//   node tools/verify-standalone/seal.mjs          rewrite the meta tag's hashes
//   node tools/verify-standalone/seal.mjs --check  fail if they have drifted
//
// The standalone verifier is one file a parent opens from a folder: no server, no
// dependencies. Its strict CSP (`default-src 'none'`) allows exactly its own inline style and
// script by SHA-256 hash. Editing the script without resealing leaves a page whose browser
// refuses to run the verifier — a blank page that looks like a broken tool rather than a
// policy. The test suite runs `--check`, and CI runs the test suite.

import { createHash } from "node:crypto";
import { readFileSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
const TARGET = join(HERE, "verify.html");
const META = /(<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'sha256-)[^']+('; style-src 'sha256-)[^']+(';)/;

/** @param {string} text */
function sha256Base64(text) {
  return createHash("sha256").update(text, "utf8").digest("base64");
}

/** @param {string} html @param {string} tag */
export function block(html, tag) {
  const match = html.match(new RegExp(`<${tag}>([\\s\\S]*?)<\\/${tag}>`));
  if (!match) throw new Error(`verify.html has no inline <${tag}> block`);
  return match[1];
}

/** @returns {{sealed: string, script: string, style: string}} */
export function seal() {
  const html = readFileSync(TARGET, "utf8");
  const script = sha256Base64(block(html, "script"));
  const style = sha256Base64(block(html, "style"));
  if (!META.test(html)) throw new Error("verify.html has no strict CSP meta tag to seal");
  const sealed = html.replace(META, `$1${script}$2${style}$3`);
  return { sealed, script, style };
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) {
  const { sealed, script, style } = seal();
  const current = readFileSync(TARGET, "utf8");
  if (process.argv.includes("--check")) {
    if (current !== sealed) {
      console.error("verify.html CSP hashes are stale: run `node tools/verify-standalone/seal.mjs`");
      process.exit(1);
    }
    console.log(`sealed: script ${script.slice(0, 12)}… style ${style.slice(0, 12)}…`);
  } else {
    writeFileSync(TARGET, sealed, "utf8");
    console.log(`sealed: script ${script.slice(0, 12)}… style ${style.slice(0, 12)}…`);
  }
}
