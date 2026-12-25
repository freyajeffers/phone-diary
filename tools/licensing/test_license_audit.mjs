/*
 * Self-tests for the licence audit.
 *
 * A gate that cannot fail is decoration, so every rule is exercised twice: once on a
 * repository built to pass (the positive control, which also proves the fixture itself is
 * not what makes the real audit green) and once on a copy broken in exactly the way the
 * rule exists to catch.
 *
 * Run: node --test tools/licensing/test_license_audit.mjs
 */
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { cpSync, mkdirSync, mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = join(HERE, "..", "..");
const AUDIT = join(HERE, "license-audit.mjs");
const SCRATCH = process.env.TMPDIR ?? "/tmp";

const BASE_ANDROID = {
  "androidx.core:core-ktx": { license: "Apache-2.0", ships: true, notice: "The Android Open Source Project" },
  "junit:junit": { license: "EPL-1.0", ships: false },
};

const BASE_PORTAL = {
  hono: { license: "MIT", ships: true },
};

const BASE_POLICY = JSON.parse(readFileSync(join(HERE, "policy.json"), "utf8"));

const NOTICE_HEAD = [
  "Phone Diary",
  "Copyright (C) 2026 Freya Mae Jeffers",
  // REUSE-IgnoreStart
  "SPDX-License-Identifier: GPL-3.0-or-later",
  // REUSE-IgnoreEnd
  "",
  "This program is free software under the GNU General Public License, version 3 or later (GPL-3.0-or-later).",
  "Corresponding source: https://github.com/freyajeffers/phone-diary",
  "",
].join("\n");

/**
 * Build a minimal repository that the audit accepts, with the pieces a test wants to
 * break injected. Returns its path.
 */
function makeRepo({
  android = BASE_ANDROID,
  portal = BASE_PORTAL,
  policy = BASE_POLICY,
  declarations = ['implementation("androidx.core:core-ktx:1.19.1")', 'testImplementation("junit:junit:4.13.2")'],
  catalog = null,
  metadata = [
    { group: "androidx.core", name: "core-ktx", versions: ["1.19.1"] },
    { group: "junit", name: "junit", versions: ["4.13.2"] },
  ],
  lock = { hono: { version: "4.13.23", dev: false } },
  portalDependencies = { hono: "^4.13.23" },
  notice = null,
  licence = null,
  readme = null,
  functionImport = "./local.js",
  assetsNotice = null,
  apacheLicence = null,
  assetsApacheLicence = null,
} = {}) {
  const dir = mkdtempSync(join(SCRATCH, "pd-licence-"));
  mkdirSync(join(dir, "tools/licensing"), { recursive: true });
  mkdirSync(join(dir, "LICENSES"), { recursive: true });
  mkdirSync(join(dir, "android/app/src/main/assets"), { recursive: true });
  mkdirSync(join(dir, "android/gradle"), { recursive: true });
  mkdirSync(join(dir, "portal"), { recursive: true });
  mkdirSync(join(dir, "supabase/functions/demo"), { recursive: true });

  writeFileSync(join(dir, "LICENSE"), licence ?? readFileSync(join(ROOT, "LICENSE"), "utf8"));
  cpSync(join(HERE, "gpl-3.0.sha256"), join(dir, "tools/licensing/gpl-3.0.sha256"));
  const apacheText = apacheLicence ?? readFileSync(join(ROOT, "LICENSES/Apache-2.0.txt"), "utf8");
  writeFileSync(join(dir, "LICENSES/Apache-2.0.txt"), apacheText);
  writeFileSync(join(dir, "android/app/src/main/assets/Apache-2.0.txt"), assetsApacheLicence ?? apacheText);
  cpSync(join(HERE, "apache-2.0.sha256"), join(dir, "tools/licensing/apache-2.0.sha256"));
  writeFileSync(join(dir, "tools/licensing/policy.json"), JSON.stringify(policy, null, 2));
  writeFileSync(join(dir, "tools/licensing/android-dependencies.json"), JSON.stringify(android, null, 2));
  writeFileSync(join(dir, "tools/licensing/portal-packages.json"), JSON.stringify(portal, null, 2));

  const attribution = Object.values(android)
    .filter((entry) => entry.notice)
    .map((entry) => `${entry.notice} — Apache-2.0.`)
    .join("\n");
  const noticeText = notice ?? `${NOTICE_HEAD}\n${attribution}\n`;
  writeFileSync(join(dir, "NOTICE"), noticeText);
  writeFileSync(join(dir, "android/app/src/main/assets/NOTICE.txt"), assetsNotice ?? noticeText);

  writeFileSync(
    join(dir, "README.md"),
    readme ??
      [
        "# Fixture",
        "",
        "Licence: GPL-3.0-or-later. See LICENSE, NOTICE, CONTRIBUTING.md, CODE_OF_CONDUCT.md and SECURITY.md.",
        "",
      ].join("\n"),
  );
  writeFileSync(join(dir, "package.json"), JSON.stringify({ name: "fixture", license: "GPL-3.0-or-later" }, null, 2));
  writeFileSync(
    join(dir, "portal/package.json"),
    JSON.stringify({ name: "fixture-portal", version: "0.0.0", private: true, license: "GPL-3.0-or-later", dependencies: portalDependencies }, null, 2),
  );

  writeFileSync(join(dir, "android/app/build.gradle.kts"), `dependencies {\n${declarations.map((line) => `    ${line}`).join("\n")}\n}\n`);
  if (catalog !== null) writeFileSync(join(dir, "android/gradle/libs.versions.toml"), catalog);
  writeFileSync(
    join(dir, "android/gradle/verification-metadata.xml"),
    [
      '<?xml version="1.0" encoding="UTF-8"?>',
      "<verification-metadata>",
      "   <components>",
      ...metadata.map(
        (component) =>
          `      <component group="${component.group}" name="${component.name}" version="${component.versions[0]}">\n` +
          `         <artifact name="${component.name}.jar"><sha256 value="00"/></artifact>\n` +
          "      </component>",
      ),
      "   </components>",
      "</verification-metadata>",
      "",
    ].join("\n"),
  );

  writeFileSync(
    join(dir, "portal/package-lock.json"),
    JSON.stringify(
      {
        name: "fixture-portal",
        lockfileVersion: 3,
        packages: {
          "": { name: "fixture-portal", version: "0.0.0", dependencies: portalDependencies },
          ...Object.fromEntries(
            Object.entries(lock).map(([name, meta]) => [
              `node_modules/${name}`,
              { version: meta.version, ...(meta.dev ? { dev: true } : {}) },
            ]),
          ),
        },
      },
      null,
      2,
    ),
  );

  writeFileSync(join(dir, "supabase/functions/demo/index.js"), `import { thing } from "${functionImport}";\nexport const value = thing;\n`);
  writeFileSync(join(dir, "supabase/functions/demo/local.js"), "export const thing = 1;\n");

  return dir;
}

function run(root) {
  const result = spawnSync(process.execPath, [AUDIT, "--root", root, "--json"], { encoding: "utf8" });
  let report = null;
  try {
    report = JSON.parse(result.stdout);
  } catch {
    throw new Error(`audit did not print JSON (exit ${result.status}):\n${result.stdout}\n${result.stderr}`);
  }
  return { status: result.status, report, codes: report.findings.map((finding) => finding.code) };
}

test("the real repository passes", () => {
  const result = spawnSync(process.execPath, [AUDIT], { encoding: "utf8" });
  assert.equal(result.status, 0, `${result.stdout}\n${result.stderr}`);
  assert.match(result.stdout, /LICENCE AUDIT: PASS/);
});

test("the fixture repository passes (positive control)", () => {
  const { status, report } = run(makeRepo());
  assert.equal(status, 0, JSON.stringify(report.findings));
  assert.equal(report.ok, true);
  assert.deepEqual(report.findings, []);
});

test("a Gradle version-catalog alias is resolved and audited", () => {
  const repo = makeRepo({
    declarations: ["implementation(libs.androidx.core.ktx)", 'testImplementation("junit:junit:4.13.2")'],
    catalog: [
      "[versions]",
      'androidxCore = "1.19.1"',
      "",
      "[libraries]",
      'androidx-core-ktx = { module = "androidx.core:core-ktx", version.ref = "androidxCore" }',
      "",
    ].join("\n"),
  });
  const { status, report } = run(repo);
  assert.equal(status, 0, JSON.stringify(report.findings));
  assert.equal(report.summary.androidDeclared, 2);
});

test("an unclassified Android dependency is a finding", () => {
  const repo = makeRepo({
    declarations: ['implementation("androidx.core:core-ktx:1.19.1")', 'implementation("com.example:unlisted:1.0")'],
    metadata: [
      { group: "androidx.core", name: "core-ktx", versions: ["1.19.1"] },
      { group: "com.example", name: "unlisted", versions: ["1.0"] },
    ],
  });
  const { status, codes } = run(repo);
  assert.equal(status, 1);
  assert.ok(codes.includes("android-unclassified-dependency"), codes.join(","));
});

test("a Google Play Services artifact anywhere in the graph is a finding", () => {
  const repo = makeRepo({
    metadata: [
      { group: "androidx.core", name: "core-ktx", versions: ["1.19.1"] },
      { group: "junit", name: "junit", versions: ["4.13.2"] },
      { group: "com.google.android.gms", name: "play-services-basement", versions: ["18.0.0"] },
    ],
  });
  const { status, codes, report } = run(repo);
  assert.equal(status, 1);
  assert.ok(codes.includes("android-proprietary-sdk"), codes.join(","));
  assert.match(report.findings.find((f) => f.code === "android-proprietary-sdk").detail, /play-services-basement/);
});

test("a GPL-2.0-only licence may not ship", () => {
  const android = {
    ...BASE_ANDROID,
    "com.example:copyleft": { license: "GPL-2.0-only", ships: true },
  };
  const repo = makeRepo({
    android,
    declarations: ['implementation("androidx.core:core-ktx:1.19.1")', 'implementation("com.example:copyleft:2.0")'],
    metadata: [
      { group: "androidx.core", name: "core-ktx", versions: ["1.19.1"] },
      { group: "com.example", name: "copyleft", versions: ["2.0"] },
    ],
  });
  const { status, codes } = run(repo);
  assert.equal(status, 1);
  assert.ok(codes.includes("android-licence-not-allowed"), codes.join(","));
});

test("the same licence is allowed for tooling that never ships", () => {
  const android = {
    ...BASE_ANDROID,
    "com.example:copyleft": { license: "GPL-2.0-only", ships: false },
  };
  const repo = makeRepo({
    android,
    declarations: ['implementation("androidx.core:core-ktx:1.19.1")', 'testImplementation("junit:junit:4.13.2")', 'testImplementation("com.example:copyleft:2.0")'],
    metadata: [
      { group: "androidx.core", name: "core-ktx", versions: ["1.19.1"] },
      { group: "junit", name: "junit", versions: ["4.13.2"] },
      { group: "com.example", name: "copyleft", versions: ["2.0"] },
    ],
  });
  const { status, report } = run(repo);
  assert.equal(status, 0, JSON.stringify(report.findings));
});

test("an SPDX expression with a satisfiable branch ships; an unsatisfiable one does not", () => {
  const dual = {
    ...BASE_ANDROID,
    "com.example:dual": { license: "MIT OR GPL-2.0-only", ships: true },
  };
  const okRepo = makeRepo({
    android: dual,
    declarations: ['implementation("androidx.core:core-ktx:1.19.1")', 'testImplementation("junit:junit:4.13.2")', 'implementation("com.example:dual:1.0")'],
    metadata: [
      { group: "androidx.core", name: "core-ktx", versions: ["1.19.1"] },
      { group: "junit", name: "junit", versions: ["4.13.2"] },
      { group: "com.example", name: "dual", versions: ["1.0"] },
    ],
  });
  const ok = run(okRepo);
  assert.equal(ok.status, 0, JSON.stringify(ok.report.findings));

  const andRepo = makeRepo({
    android: { ...BASE_ANDROID, "com.example:both": { license: "MIT AND GPL-2.0-only", ships: true } },
    declarations: ['implementation("androidx.core:core-ktx:1.19.1")', 'testImplementation("junit:junit:4.13.2")', 'implementation("com.example:both:1.0")'],
    metadata: [
      { group: "androidx.core", name: "core-ktx", versions: ["1.19.1"] },
      { group: "junit", name: "junit", versions: ["4.13.2"] },
      { group: "com.example", name: "both", versions: ["1.0"] },
    ],
  });
  const { status, codes } = run(andRepo);
  assert.equal(status, 1);
  assert.ok(codes.includes("android-licence-not-allowed"), codes.join(","));
});

test("a catalogue that disagrees with how a dependency is declared is a finding", () => {
  const repo = makeRepo({ android: { ...BASE_ANDROID, "androidx.core:core-ktx": { license: "Apache-2.0", ships: false } } });
  const { status, codes } = run(repo);
  assert.equal(status, 1);
  assert.ok(codes.includes("android-ships-drift"), codes.join(","));
});

test("a declared version missing from the verification metadata is a finding", () => {
  const repo = makeRepo({
    metadata: [
      { group: "androidx.core", name: "core-ktx", versions: ["1.18.0"] },
      { group: "junit", name: "junit", versions: ["4.13.2"] },
    ],
  });
  const { status, codes } = run(repo);
  assert.equal(status, 1);
  assert.ok(codes.includes("android-verified-version-drift"), codes.join(","));
});

test("a stale catalogue entry (nothing declares it) is a finding", () => {
  const repo = makeRepo({ android: { ...BASE_ANDROID, "com.example:ghost": { license: "MIT", ships: false } } });
  const { status, codes } = run(repo);
  assert.equal(status, 1);
  assert.ok(codes.includes("android-stale-catalogue"), codes.join(","));
});

test("an edited LICENSE is a finding", () => {
  const tampered = readFileSync(join(ROOT, "LICENSE"), "utf8").replace("Version 3, 29 June 2007", "Version 3, 29 June 2008");
  const repo = makeRepo({ licence: tampered });
  const { status, codes } = run(repo);
  assert.equal(status, 1);
  assert.ok(codes.includes("licence-text-altered"), codes.join(","));
});

test("NOTICE missing an attribution-bearing component is a finding", () => {
  const repo = makeRepo({ notice: `${NOTICE_HEAD}\nApache-2.0 components are listed in the repository.\n`, assetsNotice: `${NOTICE_HEAD}\nApache-2.0 components are listed in the repository.\n` });
  const { status, codes } = run(repo);
  assert.equal(status, 1);
  assert.ok(codes.includes("notice-missing-attribution"), codes.join(","));
});

test("a NOTICE the app ships that differs from the repository's is a finding", () => {
  const repo = makeRepo({ assetsNotice: `${NOTICE_HEAD}\nThe Android Open Source Project — Apache-2.0.\n(older copy)\n` });
  const { status, codes } = run(repo);
  assert.equal(status, 1);
  assert.ok(codes.includes("notice-shipped-drift"), codes.join(","));
});

test("an unclassified portal package is a finding", () => {
  const repo = makeRepo({ lock: { hono: { version: "4.13.23", dev: false }, leftpad: { version: "1.0.0", dev: false } } });
  const { status, codes } = run(repo);
  assert.equal(status, 1);
  assert.ok(codes.includes("portal-unclassified-package"), codes.join(","));
});

test("a portal package classified as dev-only while the lockfile ships it is a finding", () => {
  const repo = makeRepo({ portal: { hono: { license: "MIT", ships: false } } });
  const { status, codes } = run(repo);
  assert.equal(status, 1);
  assert.ok(codes.includes("portal-ships-drift"), codes.join(","));
});

test("a deny-listed portal package is a finding", () => {
  const repo = makeRepo({
    lock: { hono: { version: "4.13.23", dev: false }, firebase: { version: "10.0.0", dev: false } },
    portalDependencies: { hono: "^4.13.23", firebase: "^10.0.0" },
    portal: { hono: { license: "MIT", ships: true }, firebase: { license: "Apache-2.0", ships: true } },
  });
  const { status, codes } = run(repo);
  assert.equal(status, 1);
  assert.ok(codes.includes("portal-proprietary-package"), codes.join(","));
});

test("a bare import in an Edge Function is a finding", () => {
  const repo = makeRepo({ functionImport: "https://esm.sh/left-pad" });
  const { status, codes } = run(repo);
  assert.equal(status, 1);
  assert.ok(codes.includes("functions-bare-import"), codes.join(","));
});

test("a README that does not link the governance documents is a finding", () => {
  const repo = makeRepo({ readme: "# Fixture\n\nLicence: GPL-3.0-or-later.\n" });
  const { status, codes } = run(repo);
  assert.equal(status, 1);
  assert.ok(codes.includes("declaration-readme-link"), codes.join(","));
});

test("an unknown licence identifier is refused rather than assumed allowed", () => {
  const repo = makeRepo({ android: { ...BASE_ANDROID, "androidx.core:core-ktx": { license: "LicenceRef", ships: true } } });
  const { status, codes } = run(repo);
  assert.equal(status, 1);
  assert.ok(codes.includes("android-licence-not-allowed"), codes.join(","));
});

test("an edited Apache-2.0.txt is a finding", () => {
  const repo = makeRepo({ apacheLicence: "Apache License\nVersion 2.0, January 2004\nedited\n" });
  const { status, codes } = run(repo);
  assert.equal(status, 1);
  assert.ok(codes.includes("apache-licence-altered"), codes.join(","));
});

test("a shipped Apache-2.0.txt that differs from LICENSES/Apache-2.0.txt is a finding", () => {
  const repo = makeRepo({ assetsApacheLicence: "stale copy\n" });
  const { status, codes } = run(repo);
  assert.equal(status, 1);
  assert.ok(codes.includes("apache-licence-shipped-drift"), codes.join(","));
});
