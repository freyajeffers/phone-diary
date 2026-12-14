#!/usr/bin/env node
// The governance promise, checked as files instead of trusted as prose.
//
// `tools/licensing/license-audit.mjs` answers "may this licence ship?". This answers the
// other half of an open-source release: are the documents a stranger needs actually there,
// do they say the things that make them useful (where to report a vulnerability privately,
// what the SLAs are, which DCO line a commit carries), and do they agree with each other —
// a README that links a missing file, a code of conduct with no version, an issue chooser
// that offers a public form for a security report, a storefront that overruns F-Droid's
// limits, or a devcontainer that pins a JDK the build cannot use are each a small lie that
// only a reader notices, and readers are the one resource an open-source project cannot
// renew.
//
// Every rule is a pure function of a path→text map, so `--self-test` can hand it a tree
// that passes and then break one rule at a time. A rule without a case that makes it fail
// is a rule nobody has proved.
//
// Usage:
//   node tools/governance/check-docs.mjs              # check this repository
//   node tools/governance/check-docs.mjs --self-test  # prove each rule can fail
//
// Exit codes: 0 every rule holds, 1 a finding (listed with its rule id), 2 usage error.
import { existsSync, readFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";

const ROOT = resolve(import.meta.dirname, "../..");

const ISSUE_FORMS = [
  ".github/ISSUE_TEMPLATE/bug_report.yml",
  ".github/ISSUE_TEMPLATE/enforcement_report.yml",
  ".github/ISSUE_TEMPLATE/feature_request.yml",
  ".github/ISSUE_TEMPLATE/oem_quirk.yml",
  ".github/ISSUE_TEMPLATE/config.yml",
];

const GOVERNANCE_FILES = [
  "SECURITY.md",
  "CONTRIBUTING.md",
  "CODE_OF_CONDUCT.md",
  "PRIVACY.md",
  "NOTICE",
  "LICENSE",
  ".github/PULL_REQUEST_TEMPLATE.md",
  ...ISSUE_FORMS,
  ".devcontainer/Dockerfile",
  ".devcontainer/devcontainer.json",
  "fastlane/metadata/android/en-US/title.txt",
  "fastlane/metadata/android/en-US/short_description.txt",
  "fastlane/metadata/android/en-US/full_description.txt",
  // The app ships the notice, so the governance claim and the packaged file are the same
  // artifact; tools/licensing/license-audit.mjs compares the bytes, this file only has to
  // exist for the comparison to be meaningful.
  "android/app/src/main/assets/NOTICE.txt",
  // Not a document to publish, but the source of the permission list the privacy notice
  // has to disclose (rule G10).
  "android/app/src/main/AndroidManifest.xml",
];

// Files the README has to link: the documents whose whole purpose is to be found by
// someone who has just arrived, rather than by someone who knows the tree.
const LINKED_FROM_README = [
  "SECURITY.md",
  "CONTRIBUTING.md",
  "CODE_OF_CONDUCT.md",
  "PRIVACY.md",
  "NOTICE",
  "docs/15-threat-model.md",
];

// F-Droid's own limits for fastlane metadata. Overrunning one is not a style problem: the
// storefront tool refuses the text, or truncates the sentence that says what the app does.
const STOREFRONT_LIMITS = new Map([
  ["fastlane/metadata/android/en-US/title.txt", 30],
  ["fastlane/metadata/android/en-US/short_description.txt", 80],
  ["fastlane/metadata/android/en-US/full_description.txt", 4000],
]);

function readTree(root) {
  const tree = new Map();
  for (const path of GOVERNANCE_FILES) {
    const full = join(root, path);
    tree.set(path, existsSync(full) ? readFileSync(full, "utf8") : null);
  }
  tree.set("README.md", existsSync(join(root, "README.md")) ? readFileSync(join(root, "README.md"), "utf8") : null);
  return tree;
}

function text(tree, path) {
  return tree.has(path) ? (tree.get(path) ?? "") : "";
}

function findMissing(tree) {
  return GOVERNANCE_FILES.filter((path) => {
    const value = tree.get(path);
    return typeof value !== "string" || value.trim() === "";
  }).map((path) => ({ rule: "G1", path, problem: "required governance file is absent or empty" }));
}

function findUnlinked(tree) {
  const readme = text(tree, "README.md");
  if (readme.trim() === "") {
    return [{ rule: "G2", path: "README.md", problem: "README.md is absent, so nothing is linked from it" }];
  }
  return LINKED_FROM_README.filter((target) => !readme.includes(`](${target})`)).map((target) => ({
    rule: "G2",
    path: "README.md",
    problem: `README does not link ${target}`,
  }));
}

// The security policy is only a policy if a reader can act on it: the private channel, the
// three severity tiers, and the embargo length are the parts that change what they do next.
function findSecurityGaps(tree) {
  const file = text(tree, "SECURITY.md");
  const required = [
    ["security/advisories/new", "does not name GitHub private vulnerability reporting"],
    ["P0", "does not define a P0 tier"],
    ["P1", "does not define a P1 tier"],
    ["P2", "does not define a P2 tier"],
    ["90 days", "does not state the coordinated-disclosure window"],
  ];
  return required
    .filter(([needle]) => !file.includes(needle))
    .map(([needle, problem]) => ({ rule: "G3", path: "SECURITY.md", problem: `${problem} (missing "${needle}")` }));
}

function findContributionGaps(tree) {
  const file = text(tree, "CONTRIBUTING.md");
  const required = [
    ["Developer Certificate of Origin", "does not name the DCO sign-off"],
    ["GPL-3.0-or-later", "does not state the licence contributions are made under"],
    ["tools/check-ci.sh", "does not name the gate a contributor runs"],
  ];
  return required
    .filter(([needle]) => !file.includes(needle))
    .map(([needle, problem]) => ({ rule: "G4", path: "CONTRIBUTING.md", problem: `${problem} (missing "${needle}")` }));
}

function findConductGaps(tree) {
  const file = text(tree, "CODE_OF_CONDUCT.md");
  const findings = [];
  if (!file.includes("Contributor Covenant")) {
    findings.push({ rule: "G5", path: "CODE_OF_CONDUCT.md", problem: "is not the Contributor Covenant" });
  }
  // The version claim, not a bare "2.1": the covenant's own footnote URL contains
  // "v2.1", so a file that only cites the link would otherwise pass as versioned.
  if (!/version\s+2\.1\b/.test(file)) {
    findings.push({ rule: "G5", path: "CODE_OF_CONDUCT.md", problem: "does not name the covenant version (2.1)" });
  }
  return findings;
}

// A privacy notice with a placeholder in it is worse than no notice: it reads as a promise
// with the answer left for later. "self-hosted" is asserted because a notice that does not
// say who the controller is does not answer the question it exists to answer.
function findPrivacyGaps(tree) {
  const file = text(tree, "PRIVACY.md");
  const findings = [];
  const placeholder = /\b(TODO|TBD|FIXME|XXX)\b|lorem ipsum/i.exec(file);
  if (placeholder) {
    findings.push({
      rule: "G6",
      path: "PRIVACY.md",
      problem: `contains a placeholder ("${placeholder[0]}") where a fact belongs`,
    });
  }
  for (const [needle, problem] of [
    ["self-hosted", "does not say the backend is self-hosted"],
    ["controller", "does not say who the data controller is"],
  ]) {
    if (!file.includes(needle)) {
      findings.push({ rule: "G6", path: "PRIVACY.md", problem: `${problem} (missing "${needle}")` });
    }
  }
  return findings;
}

function findStorefrontGaps(tree) {
  const findings = [];
  for (const [path, limit] of STOREFRONT_LIMITS) {
    const value = text(tree, path).trim();
    if (value.length === 0) continue; // G1 already reports the absent file
    if (value.length > limit) {
      findings.push({ rule: "G7", path, problem: `${value.length} characters, over F-Droid's limit of ${limit}` });
    }
    if (/<[a-z][^>]*>/i.test(value)) {
      findings.push({ rule: "G7", path, problem: "contains HTML markup, which the storefront renders literally" });
    }
    if (path.endsWith("full_description.txt") && /[ ]{2,}\n/.test(value)) {
      findings.push({ rule: "G7", path, problem: "has trailing spaces before a newline" });
    }
  }
  return findings;
}

// The devcontainer is the "one command, reproducible environment" claim. It has to pin the
// JDK the build needs (17 — AGP and detekt both fail on newer ones) and the SDK the modules
// compile against, or the claim is a container that builds a different project.
function findDevcontainerGaps(tree) {
  const findings = [];
  let parsed = null;
  try {
    parsed = JSON.parse(text(tree, ".devcontainer/devcontainer.json"));
  } catch (error) {
    findings.push({ rule: "G8", path: ".devcontainer/devcontainer.json", problem: `is not valid JSON: ${error.message}` });
  }
  if (parsed) {
    const node = parsed.features?.["ghcr.io/devcontainers/features/node:1"]?.version;
    if (String(node ?? "") !== "22") {
      findings.push({
        rule: "G8",
        path: ".devcontainer/devcontainer.json",
        problem: `pins Node ${node ?? "(unset)"}; the gates require 22`,
      });
    }
    if (!parsed.features?.["ghcr.io/devcontainers/features/docker-in-docker:2"]) {
      findings.push({
        rule: "G8",
        path: ".devcontainer/devcontainer.json",
        problem: "does not enable Docker, so the local Supabase stack cannot start",
      });
    }
  }
  const dockerfile = text(tree, ".devcontainer/Dockerfile");
  for (const [needle, problem] of [
    ["1-17", "does not build on a JDK 17 base image"],
    ["android-37.2", "does not pin platform 37.2"],
    ["37.0.0", "does not pin build-tools 37.0.0"],
    ["sha1sum -c", "downloads the SDK without checking a checksum"],
  ]) {
    if (!dockerfile.includes(needle)) {
      findings.push({ rule: "G8", path: ".devcontainer/Dockerfile", problem: `${problem} (missing "${needle}")` });
    }
  }
  return findings;
}

// The issue chooser is the only place a reporter is told where NOT to put a vulnerability.
// Blank issues are off and the advisory link is first, because a blank text box is where a
// security report goes when there is nowhere else to put it.
function findTemplateGaps(tree) {
  const findings = [];
  const config = text(tree, ".github/ISSUE_TEMPLATE/config.yml");
  if (!/^\s*blank_issues_enabled:\s*false\s*$/m.test(config)) {
    findings.push({
      rule: "G9",
      path: ".github/ISSUE_TEMPLATE/config.yml",
      problem: "blank issues are not disabled, so a report can bypass every form",
    });
  }
  if (!config.includes("security/advisories/new")) {
    findings.push({
      rule: "G9",
      path: ".github/ISSUE_TEMPLATE/config.yml",
      problem: "does not offer the private advisory channel",
    });
  }
  const template = text(tree, ".github/PULL_REQUEST_TEMPLATE.md");
  for (const [needle, problem] of [
    ["tools/check-android.sh", "does not ask for the Android gate"],
    ["tools/licensing/license-audit.mjs", "does not ask for the licence audit"],
    ["git commit -s", "does not ask for the DCO sign-off"],
  ]) {
    if (!template.includes(needle)) {
      findings.push({ rule: "G9", path: ".github/PULL_REQUEST_TEMPLATE.md", problem: `${problem} (missing "${needle}")` });
    }
  }
  return findings;
}

// A privacy notice that discloses eleven of the fifteen permissions the app asks for is a
// notice with a hole in it, and the hole is invisible to everyone except the one reader who
// compares the manifest to the table. The manifest is the authority: every permission it
// declares has to be named and explained by PRIVACY.md, whatever else changes.
function findPermissionGaps(tree) {
  const manifest = text(tree, "android/app/src/main/AndroidManifest.xml");
  if (manifest.trim() === "") {
    return [{ rule: "G10", path: "android/app/src/main/AndroidManifest.xml", problem: "is absent, so the disclosed permission list cannot be checked" }];
  }
  const declared = new Set();
  for (const match of manifest.matchAll(/<uses-permission[^>]*?android:name="([^"]+)"/gs)) {
    declared.add(match[1].split(".").pop());
  }
  const notice = text(tree, "PRIVACY.md");
  return [...declared]
    .filter((name) => !notice.includes(name))
    .map((name) => ({
      rule: "G10",
      path: "PRIVACY.md",
      problem: `does not disclose android.permission.${name}, which the manifest declares`,
    }));
}

const RULES = [
  findMissing,
  findUnlinked,
  findSecurityGaps,
  findContributionGaps,
  findConductGaps,
  findPrivacyGaps,
  findStorefrontGaps,
  findDevcontainerGaps,
  findTemplateGaps,
  findPermissionGaps,
];

function check(tree) {
  return RULES.flatMap((rule) => rule(tree));
}

function selfTest() {
  const base = readTree(ROOT);
  const failures = [];
  const baseline = check(base);
  if (baseline.length > 0) {
    failures.push(
      `the repository itself does not pass, so the cases below prove nothing:\n${baseline
        .map((finding) => `    ${finding.rule} ${finding.path}: ${finding.problem}`)
        .join("\n")}`,
    );
  }

  const mutate = (changes) => new Map([...base, ...Object.entries(changes)]);
  const broken = [
    ["G1", "a missing document", mutate({ "SECURITY.md": null })],
    ["G2", "an unlinked privacy notice", mutate({ "README.md": text(base, "README.md").replace("](PRIVACY.md)", "]") })],
    ["G3", "a security policy with no private channel", mutate({ "SECURITY.md": text(base, "SECURITY.md").replace("security/advisories/new", "the issue tracker") })],
    ["G4", "contributions with no DCO", mutate({ "CONTRIBUTING.md": text(base, "CONTRIBUTING.md").replace("Developer Certificate of Origin", "a handshake") })],
    ["G5", "an unversioned code of conduct", mutate({ "CODE_OF_CONDUCT.md": text(base, "CODE_OF_CONDUCT.md").replaceAll("version 2.1", "version 1.4") })],
    ["G6", "a privacy notice with a placeholder", mutate({ "PRIVACY.md": `${text(base, "PRIVACY.md")}\nTODO: who processes backups?\n` })],
    ["G7", "a storefront title over F-Droid's limit", mutate({ "fastlane/metadata/android/en-US/title.txt": "Phone Diary (parental controls)\n" })],
    ["G8", "a devcontainer on the wrong JDK", mutate({ ".devcontainer/Dockerfile": text(base, ".devcontainer/Dockerfile").replaceAll("java:1-17", "java:1-21") })],
    ["G9", "an issue chooser that invites a public security report", mutate({ ".github/ISSUE_TEMPLATE/config.yml": text(base, ".github/ISSUE_TEMPLATE/config.yml").replace("security/advisories/new", "issues/new") })],
    ["G10", "a privacy notice that hides one permission", mutate({ "PRIVACY.md": text(base, "PRIVACY.md").replace("`READ_SMS`", "`the SMS one`") })],
  ];

  for (const [expected, description, tree] of broken) {
    const findings = check(tree);
    if (!findings.some((finding) => finding.rule === expected)) {
      failures.push(`${description} did not raise ${expected} (raised ${findings.map((f) => f.rule).join(", ") || "nothing"})`);
    }
  }

  if (failures.length > 0) {
    console.error(`governance self-test: FAIL (${failures.length} of ${broken.length + 1} cases)`);
    for (const failure of failures) console.error(`  not ok - ${failure}`);
    process.exit(1);
  }
  console.log(`governance self-test: PASS — ${broken.length} negative controls plus the repository itself`);
  return 0;
}

const args = process.argv.slice(2);
if (args.includes("--self-test")) {
  process.exit(selfTest());
}
if (args.length > 0) {
  console.error("check-docs: unknown argument; expected none or --self-test");
  process.exit(2);
}

const tree = readTree(ROOT);
const findings = check(tree);
if (findings.length === 0) {
  console.log(`GOVERNANCE: PASS — ${GOVERNANCE_FILES.length} files present, ${RULES.length} rules held`);
  process.exit(0);
}

console.error(`GOVERNANCE: FAIL — ${findings.length} finding(s)`);
for (const finding of findings) {
  console.error(`  ${finding.rule}  ${finding.path}: ${finding.problem}`);
}
process.exit(1);
