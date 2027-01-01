// @ts-check
import assert from "node:assert/strict";
import { mkdtemp, mkdir, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import test from "node:test";

import {
  CANONICAL_SOURCE,
  REPO_ROOT,
  findDriftedFiles,
  generateFiles,
} from "../../tools/gen-trust-docs.mjs";
import { runWithLocale } from "../src/i18n/index.js";
import { TRUST_DOCS } from "../src/lib/trust-docs-generated.js";
import { getPrivacy, getSecurity } from "../src/routes/public.js";
import { accountPage, layout, privacyPage, securityPage, signInPage } from "../src/views.js";

const FORBIDDEN_JARGON = [
  "ADV-7",
  "ADV-8",
  "ADV-9",
  "ECDSA P-256",
  "WITNESS_ABSENT",
  "RELEASE_UNREPORTED",
  "WORM",
];

/** Minimal Hono-like context for testing public GET /privacy and GET /security handlers. */
function makeContext() {
  /** @type {{ body: string, status: number }} */
  const res = { body: "", status: 0 };
  return {
    res,
    c: {
      get: (/** @type {string} */ key) => (key === "theme" ? "system" : undefined),
      html: (/** @type {string} */ body, status = 200) => {
        res.body = body;
        res.status = status;
        return res;
      },
    },
  };
}

test("generated trust docs match docs/trust-docs.md and are deterministic across repeated runs", async () => {
  const source = await readFile(CANONICAL_SOURCE, "utf8");
  const first = generateFiles(source, REPO_ROOT);
  const second = generateFiles(source, REPO_ROOT);
  assert.deepEqual([...first.entries()], [...second.entries()], "repeated generation must be deterministic");

  const drifted = await findDriftedFiles(first, REPO_ROOT);
  assert.deepEqual(drifted, [], "committed artifacts must match docs/trust-docs.md");
});

test("drift verification fails when a generated file is edited without updating docs/trust-docs.md", async () => {
  const source = await readFile(CANONICAL_SOURCE, "utf8");
  const tempRoot = await mkdtemp(join(tmpdir(), "pd-trust-docs-"));
  try {
    const files = generateFiles(source, tempRoot);
    for (const [filePath, content] of files) {
      await mkdir(dirname(filePath), { recursive: true });
      await writeFile(filePath, content, "utf8");
    }
    assert.deepEqual(await findDriftedFiles(files, tempRoot), []);

    // Tamper with one generated output (PRIVACY.md) and confirm drift is caught.
    const privacyPath = join(tempRoot, "PRIVACY.md");
    await writeFile(privacyPath, `${files.get(privacyPath)}\n<!-- drifted -->\n`, "utf8");
    const drifted = await findDriftedFiles(files, tempRoot);
    assert.deepEqual(drifted, ["PRIVACY.md"]);
  } finally {
    await rm(tempRoot, { recursive: true, force: true });
  }
});

test("generated portal and Android artifacts use plain family language with zero inline scripts", async () => {
  for (const kind of /** @type {const} */ (["privacy", "security"])) {
    for (const locale of /** @type {const} */ (["en", "es"])) {
      const doc = TRUST_DOCS[kind][locale];
      assert.ok(doc.title.length > 0, `${kind}.${locale} has a title`);
      assert.ok(!/<script\b/i.test(doc.html), `${kind}.${locale} contains no <script>`);
      assert.ok(!/\son[a-z]+\s*=/i.test(doc.html), `${kind}.${locale} contains no inline event handler`);
      assert.ok(!/\sstyle\s*=/i.test(doc.html), `${kind}.${locale} contains no inline style`);
      for (const jargon of FORBIDDEN_JARGON) {
        assert.ok(!doc.html.includes(jargon), `${kind}.${locale} should not expose raw jargon ${jargon}`);
      }
    }
  }

  for (const rel of [
    "android/app/src/main/res/raw/trust_notice.txt",
    "android/app/src/main/res/raw-es/trust_notice.txt",
  ]) {
    const text = await readFile(join(REPO_ROOT, rel), "utf8");
    assert.ok(text.trim().length > 200, `${rel} is populated`);
    for (const jargon of FORBIDDEN_JARGON) {
      assert.ok(!text.includes(jargon), `${rel} should not expose raw jargon ${jargon}`);
    }
  }
});

test("GET /privacy and GET /security return HTTP 200 in en and es locales", () => {
  for (const [locale, expectedPrivacy, expectedSecurity] of [
    ["en", "Privacy notice", "Security and honest limits"],
    ["es", "Aviso de privacidad", "Seguridad y límites honestos"],
  ]) {
    const privacy = makeContext();
    runWithLocale(locale, () => getPrivacy(privacy.c));
    assert.equal(privacy.res.status, 200);
    assert.ok(privacy.res.body.includes(`<h1>${expectedPrivacy}</h1>`), `/privacy in ${locale}`);
    assert.ok(privacy.res.body.includes(`lang="${locale}"`), `/privacy html lang=${locale}`);

    const security = makeContext();
    runWithLocale(locale, () => getSecurity(security.c));
    assert.equal(security.res.status, 200);
    assert.ok(security.res.body.includes(`<h1>${expectedSecurity}</h1>`), `/security in ${locale}`);
    assert.ok(security.res.body.includes(`lang="${locale}"`), `/security html lang=${locale}`);
  }
});

test("footer, sign-in page, and account page all link to /privacy and /security", () => {
  const frameHtml = layout({ title: "Test", body: "<h1>Test</h1>" });
  assert.ok(frameHtml.includes('href="/privacy"'), "footer links to /privacy");
  assert.ok(frameHtml.includes('href="/security"'), "footer links to /security");

  const signInHtml = signInPage({ csrf: "tok" });
  assert.ok(signInHtml.includes('href="/privacy"'), "sign-in page links to /privacy");
  assert.ok(signInHtml.includes('href="/security"'), "sign-in page links to /security");

  const accountHtml = accountPage({ email: "parent@example.com" });
  assert.ok(accountHtml.includes('href="/privacy"'), "account page links to /privacy");
  assert.ok(accountHtml.includes('href="/security"'), "account page links to /security");

  assert.ok(privacyPage().includes('href="/security"'), "privacy page cross-links to /security");
  assert.ok(securityPage().includes('href="/privacy"'), "security page cross-links to /privacy");
});
