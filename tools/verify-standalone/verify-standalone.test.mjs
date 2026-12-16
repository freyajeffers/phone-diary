// Structural and parity tests for the standalone verifier (KB-W12-02G).
//
//   node --test tools/verify-standalone/verify-standalone.test.mjs
//
// The browser gate (`portal/test/verify/verify-standalone.spec.mjs`) drives the shipped
// page in Chromium. These are the cheap checks that run anywhere Node is installed: the
// file is one unminified auditable page under the line budget, its CSP hashes match its
// own inline blocks, it never touches `innerHTML`, and the wordlist compiled into it is
// the same 256-word list the shared module and the published SAS vectors use.

import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

import { SAS_WORDS } from "../../supabase/functions/sign-policy/operation-sas.mjs";
import { seal } from "./seal.mjs";

const HERE = dirname(fileURLToPath(import.meta.url));
const HTML = readFileSync(join(HERE, "verify.html"), "utf8");
const VECTORS = JSON.parse(readFileSync(join(HERE, "..", "signing", "operation-sas-vectors.json"), "utf8"));

test("the standalone verifier is one readable file under the 500-line budget", () => {
  assert.ok(HTML.split("\n").length <= 500, `verify.html has ${HTML.split("\n").length} lines`);
  assert.match(HTML, /^<!doctype html>/i);
  assert.match(HTML, /<meta http-equiv="Content-Security-Policy"/);
});

test("its CSP hashes match its own inline script and style", () => {
  const { sealed } = seal();
  assert.equal(HTML, sealed, "run node tools/verify-standalone/seal.mjs after editing the page");
});

test("the strict CSP allows nothing from the network", () => {
  const meta = HTML.match(/content="([^"]*default-src[^"]*)"/)[1];
  assert.match(meta, /default-src 'none'/);
  assert.match(meta, /connect-src 'none'/);
  assert.match(meta, /script-src 'sha256-[A-Za-z0-9+/=]+'/);
  assert.match(meta, /style-src 'sha256-[A-Za-z0-9+/=]+'/);
  assert.ok(!/script-src[^;]*unsafe-inline/.test(meta));
  assert.ok(!/https?:\/\//.test(meta.replace(/search\.sigstore\.dev/g, "")));
});

test("the page does not fetch anything and does not write markup through innerHTML", () => {
  for (const forbidden of ["innerHTML", "outerHTML", "insertAdjacentHTML", "document.write", "eval(", "fetch(", "XMLHttpRequest", "WebSocket", "sendBeacon"]) {
    assert.equal(HTML.includes(forbidden), false, `verify.html must not use ${forbidden}`);
  }
});

test("every external reference in the page is a clickable Sigstore Rekor link", () => {
  const urls = HTML.match(/https?:\/\/[^\s"'<>]+/g) ?? [];
  for (const url of urls) {
    assert.ok(
      new URL(url).origin === "https://search.sigstore.dev",
      `only Sigstore Rekor links may appear as URLs, found ${url}`,
    );
  }
});

test("the compiled wordlist is the same 256 words as the shared module", () => {
  const block = HTML.match(/const SAS_WORDS = \[([\s\S]*?)\];/)[1];
  const words = JSON.parse(`[${block.replace(/,\s*$/, "")}]`);
  assert.deepEqual(words, [...SAS_WORDS]);
  assert.equal(
    createHash("sha256").update(words.join(",")).digest("hex"),
    VECTORS.words_checksum_sha256,
  );
});

test("the page uses WebCrypto algorithms only (no hand-written crypto)", () => {
  for (const algorithm of ['crypto.subtle.digest("SHA-256"', 'crypto.subtle.importKey', 'crypto.subtle.verify', 'crypto.subtle.deriveBits', '"PBKDF2"', '"Ed25519"', '"ECDSA"']) {
    assert.ok(HTML.includes(algorithm), `verify.html should use ${algorithm}`);
  }
  const pbkdf2 = HTML.match(/const SAS_ITERATIONS = (\d+);/);
  assert.ok(Number(pbkdf2[1]) >= 200000, "the SAS KDF floor is 200,000 iterations");
});
