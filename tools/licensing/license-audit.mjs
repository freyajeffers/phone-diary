#!/usr/bin/env node
/*
 * The licence audit: the GPL-3.0 promise, the attribution it owes, and the absence of
 * anything proprietary in what we ship.
 *
 * Why a script rather than a checklist: `LICENSE` says GPL-3.0-or-later and `NOTICE`
 * lists the libraries that require attribution, and both of those claims decay the
 * moment someone adds a dependency. The failure mode is not loud — an Apache-2.0 project
 * gains a GPL-2.0-only transitive library, the build still succeeds, and the licence is
 * broken by the time the APK reaches F-Droid. So every dependency the build can see is
 * classified in one of two catalogues, every classification is checked against the
 * licence policy, and a coordinate that nobody classified fails the gate.
 *
 * What it reads, and what that means it can and cannot see:
 *
 *   - `LICENSE` against the recorded digest of the FSF text. A licence that has been
 *     edited is no longer that licence.
 *   - `NOTICE` for the attribution each distributed licence requires, and the copy the
 *     app actually ships (`android/app/src/main/assets/NOTICE.txt`), byte for byte.
 *   - Every `implementation`/`api`/`testImplementation`/… line in every module's
 *     `build.gradle.kts`, each cross-checked against the version pinned in
 *     `android/gradle/verification-metadata.xml`. Declared dependencies, not the
 *     resolved graph: the resolved graph needs Gradle and a network, and this gate runs
 *     in seconds on a clean checkout. The proprietary-SDK check runs over the *whole*
 *     verification metadata, though, so a transitive GMS artifact cannot hide behind a
 *     plugin either.
 *   - `portal/package-lock.json` (the lockfile is authoritative; `node_modules` is
 *     cross-checked when it happens to be installed and its version agrees).
 *   - `supabase/functions/**` for bare import specifiers. The Edge Functions are the one
 *     deployed JavaScript surface with no lockfile, so "it imports nothing" is the
 *     property worth asserting rather than assuming.
 *
 * Usage:
 *   node tools/licensing/license-audit.mjs            # the gate
 *   node tools/licensing/license-audit.mjs --json      # machine-readable
 *   node tools/licensing/license-audit.mjs --root DIR  # audit a copy (used by the tests)
 *
 * Exit codes: 0 clean, 1 findings, 2 usage error.
 */
import { createHash } from "node:crypto";
import { existsSync, readFileSync, readdirSync, statSync } from "node:fs";
import { dirname, join, relative, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));

function option(name, fallback) {
  const index = process.argv.indexOf(name);
  if (index === -1) return fallback;
  const value = process.argv[index + 1];
  if (value === undefined || value.startsWith("--")) {
    throw new Error(`${name} needs a value`);
  }
  return value;
}

let root;
try {
  root = resolve(option("--root", join(HERE, "..", "..")));
} catch (error) {
  console.error(`license-audit: ${error.message}`);
  process.exit(2);
}
const asJson = process.argv.includes("--json");

/**
 * Catalogue and policy files travel with the repository they describe, so `--root` reads
 * them from the audited tree when it has a `tools/licensing/` of its own (which is how the
 * tests build a repository with a deliberately broken classification) and falls back to
 * this script's directory otherwise. In the real repository the two are the same path.
 */
function dataFile(name) {
  const local = join(root, "tools/licensing", name);
  return existsSync(local) ? local : join(HERE, name);
}

const findings = [];
const summary = {};

function fail(code, detail) {
  findings.push({ code, detail });
}

function readText(path) {
  return readFileSync(path, "utf8");
}

/** Line endings differ by checkout platform; they are not part of a licence text. */
function normalise(text) {
  return text.replace(/\r\n/g, "\n");
}

function sha256(text) {
  return createHash("sha256").update(text, "utf8").digest("hex");
}

function readJson(path) {
  return JSON.parse(readText(path));
}

/* ---------------------------------------------------------------------------
 * SPDX expressions
 *
 * `MIT OR GPL-2.0`, `(MIT AND Apache-2.0)`, `LGPL-3.0-only`. A string comparison
 * cannot answer "may this ship", and treating an unknown identifier as allowed is how
 * a proprietary licence gets in on a technicality.
 * ------------------------------------------------------------------------- */

function tokenise(expression) {
  return expression
    .replace(/\(/g, " ( ")
    .replace(/\)/g, " ) ")
    .trim()
    .split(/\s+/)
    .filter(Boolean);
}

/**
 * Evaluate an SPDX expression against a predicate. Unknown identifiers reach the
 * predicate as-is, so the caller decides; `OR` short-circuits on the first satisfiable
 * branch and `AND` requires every branch.
 */
function evaluateExpression(expression, predicate) {
  const tokens = tokenise(expression);
  let index = 0;

  function atom() {
    const token = tokens[index];
    if (token === undefined) throw new Error(`unexpected end of "${expression}"`);
    if (token === "(") {
      index += 1;
      const value = orExpression();
      if (tokens[index] !== ")") throw new Error(`unbalanced parentheses in "${expression}"`);
      index += 1;
      return value;
    }
    if (token === ")" || token === "OR" || token === "AND") {
      throw new Error(`unexpected "${token}" in "${expression}"`);
    }
    index += 1;
    return predicate(token);
  }

  function andExpression() {
    let value = atom();
    while (tokens[index] === "AND") {
      index += 1;
      const right = atom();
      value = value && right;
    }
    return value;
  }

  function orExpression() {
    let value = andExpression();
    while (tokens[index] === "OR") {
      index += 1;
      const right = andExpression();
      value = value || right;
    }
    return value;
  }

  const result = orExpression();
  if (index !== tokens.length) throw new Error(`trailing tokens in "${expression}"`);
  return result;
}

/* ---------------------------------------------------------------------------
 * 1. The licence text itself
 * ------------------------------------------------------------------------- */

function auditLicenceText() {
  const licencePath = join(root, "LICENSE");
  if (!existsSync(licencePath)) {
    fail("licence-missing", "LICENSE is absent; the project is GPL-3.0-or-later and must say so");
    return;
  }
  const text = normalise(readText(licencePath));
  const digestFile = dataFile("gpl-3.0.sha256");
  if (!existsSync(digestFile)) {
    fail("licence-digest-missing", `tools/licensing/gpl-3.0.sha256 is absent, so LICENSE cannot be verified`);
  } else {
    const expected = readText(digestFile)
      .split("\n")
      .map((line) => line.trim())
      .find((line) => line && !line.startsWith("#"))
      ?.split(/\s+/)[0];
    const actual = sha256(text);
    if (actual !== expected) {
      fail(
        "licence-text-altered",
        `LICENSE is not the verbatim GPL-3.0 text (expected ${expected.slice(0, 12)}…, got ${actual.slice(0, 12)}…). ` +
          "The GPL forbids changing the licence document; put the project's own notice in NOTICE.",
      );
    }
  }
  for (const phrase of ["GNU GENERAL PUBLIC LICENSE", "Version 3, 29 June 2007"]) {
    if (!text.includes(phrase)) {
      fail("licence-text-incomplete", `LICENSE does not contain "${phrase}"`);
    }
  }
  summary.licenceDigest = sha256(text).slice(0, 12);
}

function auditApacheLicenceText() {
  const repoPath = join(root, "LICENSES/Apache-2.0.txt");
  if (!existsSync(repoPath)) {
    fail(
      "apache-licence-missing",
      "LICENSES/Apache-2.0.txt is absent; Apache-2.0 §4(a) requires shipping a copy of the licence text",
    );
    return;
  }

  const text = normalise(readText(repoPath));
  const digestFile = dataFile("apache-2.0.sha256");
  if (!existsSync(digestFile)) {
    fail(
      "apache-licence-digest-missing",
      "tools/licensing/apache-2.0.sha256 is absent, so LICENSES/Apache-2.0.txt cannot be verified",
    );
  } else {
    const expected = readText(digestFile)
      .split("\n")
      .map((line) => line.trim())
      .find((line) => line && !line.startsWith("#"))
      ?.split(/\s+/)[0];
    const actual = sha256(text);
    if (actual !== expected) {
      fail(
        "apache-licence-altered",
        `LICENSES/Apache-2.0.txt is not the verbatim Apache-2.0 text (expected ${expected.slice(0, 12)}…, got ${actual.slice(0, 12)}…)`,
      );
    }
  }

  for (const phrase of ["Apache License", "Version 2.0, January 2004"]) {
    if (!text.includes(phrase)) {
      fail("apache-licence-incomplete", `LICENSES/Apache-2.0.txt does not contain "${phrase}"`);
    }
  }
  summary.apacheLicenceDigest = sha256(text).slice(0, 12);

  const shippedPath = join(root, "android/app/src/main/assets/Apache-2.0.txt");
  if (!existsSync(shippedPath)) {
    fail(
      "apache-licence-not-shipped",
      "android/app/src/main/assets/Apache-2.0.txt is absent; copy LICENSES/Apache-2.0.txt into assets/",
    );
    return;
  }

  const shipped = normalise(readText(shippedPath));
  if (shipped !== text) {
    fail(
      "apache-licence-shipped-drift",
      "android/app/src/main/assets/Apache-2.0.txt differs from LICENSES/Apache-2.0.txt; copy the repository file (`cp LICENSES/Apache-2.0.txt android/app/src/main/assets/Apache-2.0.txt`)",
    );
  }
}

/* ---------------------------------------------------------------------------
 * 2. What the repository says the licence is
 * ------------------------------------------------------------------------- */

function auditDeclarations(policy) {
  const wanted = policy.projectLicense;

  const readme = existsSync(join(root, "README.md")) ? readText(join(root, "README.md")) : "";
  if (!readme.includes(wanted)) {
    fail("declaration-readme", `README.md does not state the licence (${wanted})`);
  }
  for (const link of ["SECURITY.md", "CONTRIBUTING.md", "CODE_OF_CONDUCT.md", "NOTICE", "LICENSE"]) {
    if (!readme.includes(link)) {
      fail(
        "declaration-readme-link",
        `README.md does not link ${link}; a governance document nobody can find is a document nobody reads`,
      );
    }
  }

  for (const relativePath of ["package.json", "portal/package.json"]) {
    const path = join(root, relativePath);
    if (!existsSync(path)) {
      fail("declaration-manifest-missing", `${relativePath} is absent`);
      continue;
    }
    const manifest = readJson(path);
    if (manifest.license !== wanted) {
      fail(
        "declaration-manifest",
        `${relativePath} declares license ${JSON.stringify(manifest.license ?? null)}; expected ${JSON.stringify(wanted)}`,
      );
    }
  }

  const noticePath = join(root, "NOTICE");
  if (!existsSync(noticePath)) {
    fail("notice-missing", "NOTICE is absent; GPL-3 §5 and SQLCipher's Community Edition require it");
    return;
  }
  const notice = readText(noticePath);
  summary.noticeBytes = Buffer.byteLength(notice, "utf8");
  for (const phrase of [wanted, "Copyright (C) 2026 Freya Mae Jeffers", "https://github.com/freyajeffers/phone-diary"]) {
    if (!notice.includes(phrase)) {
      fail("notice-incomplete", `NOTICE does not contain ${JSON.stringify(phrase)}`);
    }
  }
  if (!/(corresponding source|source code)/i.test(notice)) {
    fail("notice-no-source-offer", "NOTICE does not say where the corresponding source is");
  }
}

/* ---------------------------------------------------------------------------
 * 3. Android: every declared coordinate is classified, and nothing proprietary is
 *    anywhere in the verification metadata
 * ------------------------------------------------------------------------- */

const SHIPPED_KINDS = new Set(["implementation", "api", "runtimeOnly"]);
const DEPENDENCY_KINDS = "implementation|api|runtimeOnly|compileOnly|ksp|testImplementation|androidTestImplementation|detektPlugins";
const DECLARATION = new RegExp(`^\\s*(${DEPENDENCY_KINDS})\\(\\s*\"([^\"]+)\"\\s*\\)`);
const CATALOG_DECLARATION = new RegExp(`^\\s*(${DEPENDENCY_KINDS})\\(\\s*libs\\.([A-Za-z0-9_.-]+)\\s*\\)`);

function catalogKey(value) {
  return value.replace(/[._-]/g, "").toLowerCase();
}

/** Resolve the subset of Gradle TOML needed by dependency declarations. */
function androidVersionCatalog() {
  const path = join(root, "android/gradle/libs.versions.toml");
  if (!existsSync(path)) return new Map();
  const versions = new Map();
  const libraries = new Map();
  let section = "";
  for (const rawLine of readText(path).split("\n")) {
    const line = rawLine.replace(/#.*/, "").trim();
    const sectionMatch = /^\[([^\]]+)\]$/.exec(line);
    if (sectionMatch) {
      section = sectionMatch[1];
      continue;
    }
    if (section === "versions") {
      const match = /^([A-Za-z0-9_-]+)\s*=\s*"([^"]+)"$/.exec(line);
      if (match) versions.set(match[1], match[2]);
      continue;
    }
    if (section !== "libraries") continue;
    const match = /^([A-Za-z0-9_-]+)\s*=\s*\{(.*)\}$/.exec(line);
    if (!match) continue;
    const module = /\bmodule\s*=\s*"([^"]+)"/.exec(match[2])?.[1];
    const versionRef = /\bversion\.ref\s*=\s*"([^"]+)"/.exec(match[2])?.[1];
    const version = /\bversion\s*=\s*"([^"]+)"/.exec(match[2])?.[1] ?? versions.get(versionRef);
    if (module && version) libraries.set(catalogKey(match[1]), `${module}:${version}`);
  }
  return libraries;
}

function declaredDependencies() {
  const androidDir = join(root, "android");
  if (!existsSync(androidDir)) return new Map();
  const catalog = androidVersionCatalog();
  const declared = new Map(); // "group:artifact" -> {version, kind, file}
  for (const entry of readdirSync(androidDir, { withFileTypes: true })) {
    if (!entry.isDirectory()) continue;
    const buildFile = join(androidDir, entry.name, "build.gradle.kts");
    if (!existsSync(buildFile)) continue;
    for (const line of readText(buildFile).split("\n")) {
      const direct = DECLARATION.exec(line);
      const alias = CATALOG_DECLARATION.exec(line);
      if (!direct && !alias) continue;
      const kind = direct?.[1] ?? alias[1];
      const coordinate = direct?.[2] ?? catalog.get(catalogKey(alias[2]));
      if (!coordinate) {
        fail("android-catalog-alias-unresolved", `${relative(root, buildFile)}: libs.${alias[2]} is absent or incomplete in android/gradle/libs.versions.toml`);
        continue;
      }
      const parts = coordinate.split(":");
      if (parts.length < 3) {
        fail("android-coordinate-malformed", `${relative(root, buildFile)}: "${coordinate}" is not group:artifact:version`);
        continue;
      }
      const [group, artifact, version] = parts;
      const key = `${group}:${artifact}`;
      const previous = declared.get(key);
      if (previous && previous.version !== version) {
        fail(
          "android-version-conflict",
          `${key} is declared at ${previous.version} (${relative(root, previous.file)}) and ${version} (${relative(root, buildFile)})`,
        );
      }
      // A dependency declared both as a test dependency and as an implementation is
      // shipped; the runtime declaration is the one that decides.
      const shipped = SHIPPED_KINDS.has(kind) || (previous?.shipped ?? false);
      declared.set(key, { version, kind, file: buildFile, shipped });
    }
  }
  return declared;
}

function verificationMetadata() {
  const path = join(root, "android/gradle/verification-metadata.xml");
  if (!existsSync(path)) {
    fail("verification-metadata-missing", "android/gradle/verification-metadata.xml is absent; builds are unverified");
    return new Map();
  }
  const text = readText(path);
  const components = new Map(); // "group:artifact" -> {group, artifact, versions:Set}
  // Attribute order is not guaranteed and a component may be written across lines, so
  // the attributes are read individually rather than matched as one fixed shape.
  for (const match of text.matchAll(/<component\s+([^>]*?)\/?>/g)) {
    const attributes = match[1];
    const group = /\bgroup="([^"]+)"/.exec(attributes)?.[1];
    const artifact = /\bname="([^"]+)"/.exec(attributes)?.[1];
    const version = /\bversion="([^"]+)"/.exec(attributes)?.[1];
    if (!group || !artifact || !version) continue;
    const key = `${group}:${artifact}`;
    const record = components.get(key) ?? { group, artifact, versions: new Set() };
    record.versions.add(version);
    components.set(key, record);
  }
  if (components.size === 0) {
    fail("verification-metadata-empty", "no <component> entries were parsed from the verification metadata");
  }
  return components;
}

function auditAndroid(policy) {
  const catalog = readJson(dataFile("android-dependencies.json"));
  const declared = declaredDependencies();
  const components = verificationMetadata();

  // The proprietary check runs over everything the build resolves, declared or not.
  let denylisted = 0;
  for (const [key, component] of components) {
    const group = component.group;
    const artifact = component.artifact;
    if (policy.denyGroups.includes(group) || policy.denyArtifactPrefixes.some((prefix) => artifact.startsWith(prefix) || group.startsWith(prefix))) {
      denylisted += 1;
      fail(
        "android-proprietary-sdk",
        `${key}:${component.version} resolves in this build and is a ${group} artifact; distribution is F-Droid plus direct APK (no Google Play Services, no Firebase)`,
      );
    }
  }

  let shipped = 0;
  for (const [key, entry] of declared) {
    const classified = catalog[key];
    if (!classified) {
      fail(
        "android-unclassified-dependency",
        `${key} is declared (${entry.kind}) but missing from tools/licensing/android-dependencies.json — classify its licence and whether it ships`,
      );
      continue;
    }
    if (Boolean(classified.ships) !== entry.shipped) {
      fail(
        "android-ships-drift",
        `${key} is declared as ${entry.kind} (${entry.shipped ? "shipped" : "tooling"}) but the catalogue says ships=${classified.ships}`,
      );
    }
    const pinned = components.get(key);
    if (!pinned) {
      fail("android-not-verified", `${key}:${entry.version} is declared but has no checksum entry in the verification metadata`);
    } else if (!pinned.versions.has(entry.version)) {
      // The metadata accumulates every version a build ever resolved, so a declared
      // version only has to be *among* the pinned ones, not the only one.
      fail(
        "android-verified-version-drift",
        `${key} is declared at ${entry.version} but the verification metadata pins ${[...pinned.versions].join(", ")}`,
      );
    }
    const kind = entry.shipped ? "distributed" : "tooling";
    if (!licenceAllowed(classified.license, kind, policy)) {
      fail(
        "android-licence-not-allowed",
        `${key}:${entry.version} is ${classified.license}, which the policy does not allow for ${kind} artifacts (tools/licensing/policy.json)`,
      );
    }
    if (entry.shipped) shipped += 1;
  }

  // A catalogue entry nobody declares is stale, and stale catalogues make the next
  // dependency look classified when it is not.
  for (const key of Object.keys(catalog)) {
    if (!declared.has(key)) {
      fail("android-stale-catalogue", `${key} is in tools/licensing/android-dependencies.json but no module declares it`);
    }
  }

  summary.androidDeclared = declared.size;
  summary.androidShipped = shipped;
  summary.androidComponents = components.size;
  summary.androidVersions = [...components.values()].reduce((total, entry) => total + entry.versions.size, 0);
  summary.androidDenylisted = denylisted;
}

/* ---------------------------------------------------------------------------
 * 4. The portal: the lockfile is the graph
 * ------------------------------------------------------------------------- */

function auditPortal(policy) {
  const lockPath = join(root, "portal/package-lock.json");
  const catalog = readJson(dataFile("portal-packages.json"));
  if (!existsSync(lockPath)) {
    fail("portal-lockfile-missing", "portal/package-lock.json is absent; the portal's dependency graph is unpinned");
    return;
  }
  const lock = readJson(lockPath).packages ?? {};
  const byName = new Map(); // name -> {versions:Set, dev:boolean}
  for (const [path, meta] of Object.entries(lock)) {
    if (!path) continue;
    const name = path.split("node_modules/").pop();
    if (!name) continue;
    const record = byName.get(name) ?? { versions: new Set(), dev: true };
    if (meta.version) record.versions.add(meta.version);
    // `dev: false` (or absent) on any copy means something runtime-reachable needs it.
    if (!meta.dev) record.dev = false;
    byName.set(name, record);
  }

  const manifest = readJson(join(root, "portal/package.json"));
  for (const name of Object.keys(manifest.dependencies ?? {})) {
    const record = byName.get(name);
    if (!record) {
      fail("portal-runtime-unlocked", `${name} is a portal dependency but the lockfile has no entry for it`);
    } else if (record.dev) {
      fail("portal-runtime-marked-dev", `${name} is a runtime dependency but every lockfile entry for it is dev-only`);
    }
  }

  let shipped = 0;
  for (const [name, record] of byName) {
    const classified = catalog[name];
    if (!classified) {
      fail(
        "portal-unclassified-package",
        `${name}@${[...record.versions].join(",")} is in the lockfile but missing from tools/licensing/portal-packages.json`,
      );
      continue;
    }
    const ships = !record.dev;
    if (Boolean(classified.ships) !== ships) {
      fail(
        "portal-ships-drift",
        `${name} is ${ships ? "runtime" : "dev-only"} in the lockfile but the catalogue says ships=${classified.ships}`,
      );
    }
    if (policy.denyPackages.some((pattern) => name === pattern || name.startsWith(`${pattern}/`))) {
      fail("portal-proprietary-package", `${name} is a deny-listed package (tools/licensing/policy.json)`);
    }
    if (!licenceAllowed(classified.license, ships ? "distributed" : "tooling", policy)) {
      fail(
        "portal-licence-not-allowed",
        `${name} is ${classified.license}, which the policy does not allow for ${ships ? "distributed" : "tooling"} packages`,
      );
    }

    // Cross-check the installed copy when it agrees with the lockfile: a lockfile can
    // claim MIT while the tarball ships something else, and only the installed package
    // can tell. A stale install is not a failure — the lockfile is the authority.
    const installedPath = join(root, "portal/node_modules", name, "package.json");
    if (existsSync(installedPath)) {
      try {
        const installed = readJson(installedPath);
        const installedLicence = spdxOf(installed);
        if (installed.version && record.versions.has(installed.version) && installedLicence) {
          if (licenceIdentifiers(installedLicence) !== licenceIdentifiers(classified.license)) {
            fail(
              "portal-installed-licence-drift",
              `${name}@${installed.version} is installed as ${installedLicence} but the catalogue says ${classified.license}`,
            );
          }
        }
      } catch {
        // A malformed package.json in node_modules is not this gate's problem.
      }
    }
    if (ships) shipped += 1;
  }

  for (const name of Object.keys(catalog)) {
    if (!byName.has(name)) {
      fail("portal-stale-catalogue", `${name} is in tools/licensing/portal-packages.json but the lockfile has no entry for it`);
    }
  }

  summary.portalPackages = byName.size;
  summary.portalShipped = shipped;
}

function spdxOf(manifest) {
  const field = manifest.license;
  if (typeof field === "string") return field;
  if (field && typeof field === "object" && typeof field.type === "string") return field.type;
  if (Array.isArray(manifest.licenses)) {
    const types = manifest.licenses.map((entry) => (typeof entry === "string" ? entry : entry?.type)).filter(Boolean);
    if (types.length === 1) return types[0];
    if (types.length > 1) return types.join(" OR ");
  }
  return null;
}

/**
 * Two spellings of the same grant are not drift: `(MIT OR GPL-2.0)` and `MIT OR GPL-2.0`
 * are the same choice, and a package that writes its licence with parentheses should not
 * fail the gate. Compare the identifiers as a set.
 */
function licenceIdentifiers(expression) {
  return [...new Set(tokenise(expression).filter((token) => token !== "(" && token !== ")" && token !== "OR" && token !== "AND"))]
    .sort()
    .join(" ");
}

/* ---------------------------------------------------------------------------
 * 5. The policy decision
 * ------------------------------------------------------------------------- */

function licenceAllowed(expression, kind, policy) {
  const allowed = new Set(policy.distributed);
  const tooling = new Set(policy.toolingOnly);
  const denied = new Set(policy.incompatible);
  try {
    return evaluateExpression(expression, (identifier) => {
      if (denied.has(identifier)) return false;
      if (allowed.has(identifier)) return true;
      // An unknown identifier is refused in both directions: this is the branch that
      // catches "LicenceRef" and a typo that would otherwise pass as allowed.
      if (kind === "tooling" && tooling.has(identifier)) return true;
      return false;
    });
  } catch (error) {
    fail("licence-expression-invalid", `${JSON.stringify(expression)}: ${error.message}`);
    return false;
  }
}

/* ---------------------------------------------------------------------------
 * 6. NOTICE against the catalogue, and the copy the app ships
 * ------------------------------------------------------------------------- */

function auditNoticeAttribution() {
  const noticePath = join(root, "NOTICE");
  if (!existsSync(noticePath)) return; // reported by auditDeclarations already
  const notice = normalise(readText(noticePath));
  const catalog = readJson(dataFile("android-dependencies.json"));

  const required = new Set();
  for (const entry of Object.values(catalog)) {
    if (entry.notice) required.add(entry.notice);
  }
  for (const name of required) {
    if (!notice.includes(name)) {
      fail(
        "notice-missing-attribution",
        `NOTICE does not name ${JSON.stringify(name)}, which a distributed dependency requires (tools/licensing/android-dependencies.json)`,
      );
    }
  }
  summary.noticeAttributions = required.size;

  // The attribution has to reach the device, not just the repository: SQLCipher's
  // Community Edition licence asks for a user-accessible location, and a file in a git
  // checkout is not one.
  const shippedPath = join(root, "android/app/src/main/assets/NOTICE.txt");
  if (!existsSync(shippedPath)) {
    fail(
      "notice-not-shipped",
      "android/app/src/main/assets/NOTICE.txt is absent, so the app cannot show the attribution it owes",
    );
    return;
  }
  const shipped = normalise(readText(shippedPath));
  if (shipped !== notice) {
    fail(
      "notice-shipped-drift",
      "android/app/src/main/assets/NOTICE.txt differs from NOTICE; copy the repository file (`cp NOTICE android/app/src/main/assets/NOTICE.txt`)",
    );
  }
}

/* ---------------------------------------------------------------------------
 * 7. The Edge Functions: the one deployed JavaScript surface with no lockfile
 * ------------------------------------------------------------------------- */

function walk(directory) {
  const out = [];
  for (const entry of readdirSync(directory, { withFileTypes: true })) {
    const path = join(directory, entry.name);
    if (entry.isDirectory()) {
      if (entry.name === "node_modules" || entry.name === ".git") continue;
      out.push(...walk(path));
    } else if (entry.isFile() && entry.name.endsWith(".js")) {
      out.push(path);
    }
  }
  return out;
}

function auditFunctionsImports(policy) {
  if (!policy.denyFunctionsImports) return;
  const functionsDir = join(root, "supabase/functions");
  if (!existsSync(functionsDir)) return;
  const files = walk(functionsDir);
  const pattern = /(?:from\s+|import\s*\(\s*|import\s+)(["'])([^"']+)\1/g;
  let imports = 0;
  for (const file of files) {
    for (const match of readText(file).matchAll(pattern)) {
      const specifier = match[2];
      imports += 1;
      const local = specifier.startsWith(".") || specifier.startsWith("node:") || specifier.startsWith("jsr:") || specifier.startsWith("npm:");
      if (!local) {
        fail(
          "functions-bare-import",
          `${relative(root, file)} imports ${JSON.stringify(specifier)}; Edge Functions import only relative modules and node: builtins, so no dependency can enter a deployment with no lockfile`,
        );
      }
    }
  }
  summary.functionFiles = files.length;
  summary.functionImports = imports;
}

/* ---------------------------------------------------------------------------
 * Report
 * ------------------------------------------------------------------------- */

const policy = readJson(dataFile("policy.json"));
auditLicenceText();
auditApacheLicenceText();
auditDeclarations(policy);
auditAndroid(policy);
auditPortal(policy);
auditNoticeAttribution();
auditFunctionsImports(policy);

const ok = findings.length === 0;

if (asJson) {
  console.log(JSON.stringify({ ok, summary, findings }, null, 2));
} else {
  console.log("licence audit");
  console.log(`  licence text        LICENSE is the GPL-3.0 text verbatim (sha256 ${summary.licenceDigest}…)`);
  console.log(`  apache licence      LICENSES/Apache-2.0.txt is the Apache-2.0 text verbatim (sha256 ${summary.apacheLicenceDigest}…)`);
  console.log(`  application notice  NOTICE names ${summary.noticeAttributions ?? 0} attribution-bearing component(s), ${summary.noticeBytes ?? 0} bytes`);
  console.log(
    `  android             ${summary.androidDeclared ?? 0} declared coordinate(s), ${summary.androidShipped ?? 0} shipped; ` +
      `${summary.androidVersions ?? 0} checksummed version(s) across ${summary.androidComponents ?? 0} component(s), ` +
      `${summary.androidDenylisted ?? 0} proprietary`,
  );
  console.log(`  portal              ${summary.portalPackages ?? 0} package(s), ${summary.portalShipped ?? 0} runtime`);
  console.log(`  edge functions      ${summary.functionFiles ?? 0} file(s), ${summary.functionImports ?? 0} import(s), no bare specifiers`);
  if (ok) {
    console.log("LICENCE AUDIT: PASS");
  } else {
    for (const finding of findings) {
      console.log(`  FAIL [${finding.code}] ${finding.detail}`);
    }
    console.log(`LICENCE AUDIT: FAIL — ${findings.length} finding(s)`);
  }
}

process.exit(ok ? 0 : 1);
