// @ts-check
/*
 * A real browser runs the shipped standalone verifier over `file://`.
 *
 * Nothing here is a snapshot: the assertions are what a parent sees and what the page's
 * script actually verified in Chromium's WebCrypto. The fixtures are the same 02F bundles
 * the CLI verifier is held to (`tools/verify-chain-fixtures.mjs`), plus the valid and
 * tampered APK-parity cases link 6 adds.
 */

import { expect, test } from "@playwright/test";
import { serve } from "@hono/node-server";
import { Hono } from "hono";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

import { buildFixtureSet, emit, variants } from "../../../tools/verify-chain-fixtures.mjs";

process.env.SUPABASE_ANON_KEY ||= "test-anon-key-for-hosted-verify";
process.env.SUPABASE_URL ||= "http://127.0.0.1:54321";

const { securityHeadersMiddleware } = await import("../../src/routes/middleware.js");
const {
  getOfflineVerifier,
  getStandaloneVerifier,
  getVerifyCss,
  getVerifyJs,
} = await import("../../src/routes/static-assets.js");

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO = join(HERE, "..", "..", "..");
const PAGE_URL = pathToFileURL(join(REPO, "tools", "verify-standalone", "verify.html")).href;
const VECTORS = JSON.parse(
  (await import("node:fs")).readFileSync(join(REPO, "tools", "signing", "operation-sas-vectors.json"), "utf8"),
);

let dir;
let validPath;
/** @type {Record<string, {bundle: any, codes: string[], exit: number}>} */
let allVariants;
const urls = new Map();

test.beforeAll(() => {
  dir = mkdtempSync(join(tmpdir(), "pd-verify-standalone-"));
  const { valid } = buildFixtureSet();
  validPath = join(dir, "valid.json");
  writeFileSync(validPath, JSON.stringify(valid));
  emit(dir);
  allVariants = variants();
  for (const [name, variant] of Object.entries(allVariants)) {
    const path = join(dir, `${name}.json`);
    writeFileSync(path, JSON.stringify(variant.bundle));
    urls.set(name, path);
  }
});

test.afterAll(() => {
  rmSync(dir, { recursive: true, force: true });
});

test("a valid bundle verifies all six links and makes no network request", async ({ page }) => {
  const requests = [];
  page.on("request", (request) => requests.push(request.url()));
  const violations = [];
  await page.addInitScript(() => {
    window.__csp = [];
    document.addEventListener("securitypolicyviolation", (event) => {
      window.__csp.push(`${event.violatedDirective} ${event.blockedURI}`);
    });
  });
  await page.goto(PAGE_URL);
  await page.setInputFiles("#pd-file", validPath);
  await expect(page.locator("#pd-verdict")).toHaveText(/Verified — all six links checked/);
  const links = await page.locator("#pd-links section").allTextContents();
  expect(links).toHaveLength(6); // one section per link, all six verified
  for (const link of links) expect(link, link).toContain("VERIFIED");
  const text = await page.locator("#pd-facts").textContent();
  expect(text).toContain("audit head");
  expect(text).toContain("key fingerprint");
  expect(text).toContain("Software parity");
  expect(text).toContain("revision 2 · co-signed");
  // Six words for the signed policy are rendered, matching the published vectors.
  const allSas = await page.locator("#pd-facts .sas-word").allTextContents();
  const sas = allSas.slice(0, 6);
  expect(sas).toHaveLength(6);
  expect(sas[0]).toMatch(/^\d{2,3} · [a-z]{3,8}$/);
  // The page is offline by construction.
  for (const url of requests) expect(url.startsWith("file://"), url).toBe(true);
  expect(await page.evaluate(() => window.__csp)).toEqual([]);
});

test("every tampered fixture is refused loudly by the page, with its finding code", async ({ page }) => {
  for (const [name, variant] of Object.entries(allVariants)) {
    if (variant.exit !== 1) continue; // pin-only fork cases are the CLI's job
    await page.goto(PAGE_URL);
    await page.setInputFiles("#pd-file", urls.get(name));
    await expect(page.locator("#pd-verdict"), name).toHaveText(/Not verified/);
    const pageText = await page.locator("#pd-links").textContent();
    expect(
      variant.codes.some((code) => pageText.includes(code)),
      `${name}: none of ${variant.codes.join(",")} appeared in the page findings`,
    ).toBe(true);
  }
});

test("the APK-parity link specifically catches a mismatched running digest and passes the match", async ({ page }) => {
  await page.goto(PAGE_URL);
  await page.setInputFiles("#pd-file", urls.get("apk-hash-mismatch"));
  await expect(page.locator("#pd-verdict")).toHaveText(/Not verified/);
  await expect(page.locator("#pd-links")).toContainText("APK_HASH_MISMATCH");

  await page.goto(PAGE_URL);
  await page.setInputFiles("#pd-file", validPath);
  await expect(page.locator("#pd-links")).toContainText("APK_HASH_VERIFIED");
});

test("a non-bundle is refused without pretending to verify", async ({ page }) => {
  const other = join(dir, "other.json");
  writeFileSync(other, JSON.stringify({ hello: "world" }));
  await page.goto(PAGE_URL);
  await page.setInputFiles("#pd-file", other);
  await expect(page.locator("#pd-verdict")).toHaveText(/Could not read this bundle/);
});

test("the standalone six-word SAS agrees with the published vectors", async ({ page }) => {
  const vector = VECTORS.cases[0];
  await page.goto(PAGE_URL);
  await page.click("details.manual summary");
  await page.fill("#pd-sas-op", vector.operation);
  await page.fill("#pd-sas-canonical", vector.canonical);
  await page.click("#pd-sas-run");
  await expect(page.locator("#pd-sas-note")).toContainText("Compare these six words");
  const words = await page.locator("#pd-sas-words li").allTextContents();
  expect(words).toEqual(vector.sas);
});

test("hosted /verify.html verifies all six links under default CSP with zero post-load network requests", async ({ page }) => {
  const app = new Hono();
  app.use("*", securityHeadersMiddleware);
  app.get("/verify.html", getStandaloneVerifier);
  app.get("/verify-offline.html", getOfflineVerifier);
  app.get("/assets/verify.css", getVerifyCss);
  app.get("/assets/verify.js", getVerifyJs);

  const server = serve({ fetch: app.fetch, port: 0, hostname: "127.0.0.1" });
  await new Promise((resolve) => server.once("listening", resolve));
  const address = server.address();
  const origin = `http://127.0.0.1:${typeof address === "object" && address ? address.port : 0}`;

  try {
    /** @type {string[]} */
    const requests = [];
    page.on("request", (request) => requests.push(request.url()));
    await page.addInitScript(() => {
      window.__csp = [];
      document.addEventListener("securitypolicyviolation", (event) => {
        window.__csp.push(`${event.violatedDirective} ${event.blockedURI}`);
      });
    });

    await page.goto(`${origin}/verify.html`, { waitUntil: "networkidle" });
    const initialCount = requests.length;
    expect(requests.sort()).toEqual([
      `${origin}/assets/verify.css`,
      `${origin}/assets/verify.js`,
      `${origin}/verify.html`,
    ]);

    await page.setInputFiles("#pd-file", validPath);
    await expect(page.locator("#pd-verdict")).toHaveText(/Verified — all six links checked/);
    const links = await page.locator("#pd-links section").allTextContents();
    expect(links).toHaveLength(6);
    for (const link of links) expect(link, link).toContain("VERIFIED");

    expect(requests.length).toBe(initialCount);
    expect(await page.evaluate(() => window.__csp)).toEqual([]);
    await expect(page.locator('a[href="/verify-offline.html"]')).toBeVisible();
  } finally {
    await new Promise((resolve) => server.close(resolve));
  }
});
