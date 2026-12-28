// @ts-check
// The pre-publish safety linter: the conflict matrix, one case per combination.
//
// The matrix is the contract. A rule that fires on a safe policy is as bad as a rule that
// misses a locked phone — the first teaches a parent to click through the warning, the
// second publishes a phone nobody can reset — so every rule has both a firing case and a
// safe counterpart, and the whole matrix is asserted as a set rather than one by one.

import assert from "node:assert/strict";
import { test } from "node:test";

import {
  blockingFindings,
  deviceOwnerBlock,
  lintPolicy,
  lintSummarySentence,
  windowMinutes,
} from "../src/lib/policy-linter.js";

/** A policy body with a device_owner block and nothing dangerous in it. */
function safeOwner(overrides = {}) {
  return {
    rules: { apps: [], exceptions: [{ kind: "emergency_calling" }] },
    device_owner: {
      hardening_profile: "standard",
      auto_update: true,
      lock_debugging: false,
      lock_factory_reset: false,
      enforcement_mode: "overlay",
      system_apps: { restore: true, hidden: [] },
      focus_lock_task: { enabled: false, packages: [] },
      frp_account_ids: ["parent@example.test"],
      network_guardrails: { min_wifi_security: "open" },
      os_update: { mode: "automatic" },
      ...overrides,
    },
  };
}

/** @param {any} body @returns {string[]} */
function codes(body) {
  return lintPolicy(body).map((finding) => finding.code);
}

/** A SHA-256 in the bare-hex shape `apksigner` can print. */
const VPN_SIGNER = "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08";

test("a calm policy produces no findings at all", () => {
  assert.deepEqual(lintPolicy(safeOwner()), []);
  assert.equal(lintSummarySentence([]), "");
});

test("a document with no device_owner block has nothing to say", () => {
  assert.deepEqual(lintPolicy({ rules: { apps: [] } }), []);
  assert.deepEqual(lintPolicy({}), []);
});

test("a device_owner block at the root is linted too, so a raw body cannot skip the check", () => {
  const atRoot = { device_owner: { hardening_profile: "strict", frp_account_ids: [] } };
  assert.deepEqual(codes(atRoot), ["FACTORY_RESET_LOCKED_WITHOUT_RECOVERY"]);
  assert.deepEqual(deviceOwnerBlock(atRoot), atRoot.device_owner);
});

test("locking a factory reset without a recovery account blocks the publish", () => {
  const found = lintPolicy(safeOwner({ lock_factory_reset: true, frp_account_ids: [] }));
  assert.deepEqual(found.map((f) => [f.severity, f.code]), [
    ["block", "FACTORY_RESET_LOCKED_WITHOUT_RECOVERY"],
  ]);
  assert.match(found[0].sentence, /recovery account/);

  // A strict profile locks the reset without asking, so the same rule has to fire for it.
  assert.deepEqual(codes(safeOwner({ hardening_profile: "strict", frp_account_ids: [] })), [
    "FACTORY_RESET_LOCKED_WITHOUT_RECOVERY",
  ]);
  // …and stop firing once the account is there.
  assert.deepEqual(codes(safeOwner({ lock_factory_reset: true })), []);
});

test("hiding the launcher blocks the publish", () => {
  const found = lintPolicy(safeOwner({ system_apps: { hidden: ["com.google.android.apps.nexuslauncher"] } }));
  assert.deepEqual(found.map((f) => f.code), ["HIDDEN_LAUNCHER"]);
  assert.match(found[0].sentence, /home screen/);
});

test("hiding the dialer blocks the publish, because emergency calls are a promise", () => {
  for (const dialer of ["com.android.dialer", "com.samsung.android.dialer", "com.google.android.dialer"]) {
    const found = lintPolicy(safeOwner({ system_apps: { hidden: [dialer] } }));
    assert.deepEqual(found.map((f) => f.code), ["HIDDEN_DIALER"], dialer);
  }
  // A video app in the same list is an ordinary wish, not a finding.
  assert.deepEqual(codes(safeOwner({ system_apps: { hidden: ["com.google.android.youtube"] } })), []);
});

test("lockdown without a VPN, or with the VPN hidden, blocks the publish", () => {
  assert.deepEqual(codes(safeOwner({ always_on_vpn: { lockdown: true } })), ["VPN_LOCKDOWN_WITHOUT_VPN"]);

  assert.deepEqual(
    codes(safeOwner({
      always_on_vpn: { package: "com.example.vpn", lockdown: true, signer_sha256: VPN_SIGNER },
      system_apps: { hidden: ["com.example.vpn"] },
    })),
    ["VPN_LOCKDOWN_HIDING_VPN"],
  );

  // A VPN that is configured, pinned and not in lockdown is an ordinary choice.
  assert.deepEqual(
    codes(safeOwner({ always_on_vpn: { package: "com.example.vpn", lockdown: false, signer_sha256: VPN_SIGNER } })),
    [],
  );
});

test("a VPN with no pinned signing certificate blocks the publish (R12-AN-03)", () => {
  // A package name is not an identity: the phone refuses to activate an unpinned VPN, so
  // the parent has to hear it at publish time rather than at the next sync.
  assert.deepEqual(
    codes(safeOwner({ always_on_vpn: { package: "com.example.vpn", lockdown: false } })),
    ["VPN_SIGNER_MISSING"],
  );
  // Indifferent to the shape apksigner, keytool or the portal prints the digest in.
  const pairs = VPN_SIGNER.match(/.{2}/g) ?? [];
  for (const shape of [
    VPN_SIGNER,
    VPN_SIGNER.toUpperCase(),
    pairs.join(":"),
    pairs.join(" "),
  ]) {
    assert.deepEqual(
      codes(safeOwner({ always_on_vpn: { package: "com.example.vpn", signer_sha256: shape } })),
      [],
      shape,
    );
  }
  // Junk is not a digest: it blocks exactly like an empty field.
  for (const junk of ["", "not-a-digest", VPN_SIGNER.slice(0, 63), "z".repeat(64)]) {
    assert.deepEqual(
      codes(safeOwner({ always_on_vpn: { package: "com.example.vpn", signer_sha256: junk } })),
      ["VPN_SIGNER_MISSING"],
      junk,
    );
  }
});

test("an update window Android cannot express blocks the publish", () => {
  assert.deepEqual(
    codes(safeOwner({ os_update: { mode: "windowed", window: { start: "02:00", end: "02:15" } } })),
    ["OS_UPDATE_WINDOW_TOO_SHORT"],
  );
  assert.deepEqual(
    codes(safeOwner({ os_update: { mode: "windowed", window: { start: "", end: "" } } })),
    ["OS_UPDATE_WINDOW_TOO_SHORT"],
  );
  // Half an hour is the shortest window the platform accepts.
  assert.deepEqual(
    codes(safeOwner({ os_update: { mode: "windowed", window: { start: "02:00", end: "02:30" } } })),
    [],
  );
});

test("automatic updates off with debugging locked is a warning, not a refusal", () => {
  const found = lintPolicy(safeOwner({
    auto_update: { enabled: false },
    lock_debugging: true,
  }));
  assert.deepEqual(found.map((f) => [f.severity, f.code]), [["warn", "NO_UPDATE_PATH"]]);

  // An update repository is a way to deliver a build, so the warning goes away.
  assert.deepEqual(
    codes(safeOwner({
      auto_update: { enabled: false, repo_url: "https://fdroid.freyajeffers.rocks/repo/" },
      lock_debugging: true,
    })),
    [],
  );
  // Debugging open is a way in, so it also goes away.
  assert.deepEqual(codes(safeOwner({ auto_update: { enabled: false } })), []);
  // The old boolean spelling is read as well.
  assert.deepEqual(codes(safeOwner({ auto_update: false, lock_debugging: true })), ["NO_UPDATE_PATH"]);
});

test("the safe network and update states stay quiet, and the risky ones speak once", () => {
  assert.deepEqual(codes(safeOwner({ network_guardrails: { min_wifi_security: "personal" } })), [
    "WIFI_FLOOR_WITHOUT_NETWORKS",
  ]);
  assert.deepEqual(
    codes(safeOwner({
      network_guardrails: { min_wifi_security: "personal", wifi_ssid_allowlist: ["Home"] },
    })),
    [],
  );

  assert.deepEqual(
    codes(safeOwner({
      network_guardrails: {
        lock_wifi_config: true,
        lock_airplane_mode: true,
        lock_mobile_network_config: true,
      },
    })),
    ["ALL_NETWORK_SETTINGS_LOCKED"],
  );
  assert.deepEqual(codes(safeOwner({ os_update: { mode: "freeze" } })), ["OS_UPDATES_FROZEN"]);
});

test("Focus with nothing allowed and an all-day bedtime are said out loud", () => {
  assert.deepEqual(codes(safeOwner({ focus_lock_task: { enabled: true, packages: [] } })), [
    "FOCUS_LOCKS_EVERYTHING",
  ]);
  assert.deepEqual(codes(safeOwner({ focus_lock_task: { enabled: true, packages: ["com.example.reader"] } })), []);
  assert.deepEqual(codes(safeOwner({ bedtime: { start: "21:00", end: "07:00" } })), []);
  assert.deepEqual(codes(safeOwner({ bedtime: { start: "08:00", end: "07:00" } })), ["BEDTIME_ALMOST_ALL_DAY"]);
});

test("hiding Settings is a warning with a consequence, not a refusal", () => {
  const found = lintPolicy(safeOwner({ system_apps: { hidden: ["com.android.settings"] } }));
  assert.deepEqual(found.map((f) => [f.severity, f.code]), [["warn", "HIDDEN_SETTINGS"]]);
});

test("blocks are listed before warnings, and the summary counts both", () => {
  const body = safeOwner({
    lock_factory_reset: true,
    frp_account_ids: [],
    system_apps: { hidden: ["com.android.dialer"] },
    os_update: { mode: "freeze" },
    focus_lock_task: { enabled: true, packages: [] },
  });
  const findings = lintPolicy(body);
  assert.deepEqual(
    findings.map((f) => f.severity),
    ["block", "block", "warn", "warn"],
  );
  assert.equal(blockingFindings(findings).length, 2);
  assert.equal(lintSummarySentence(findings), "This policy cannot be published (2 problems):");
});

test("a window that crosses midnight is measured forwards, not backwards", () => {
  assert.equal(windowMinutes({ start: "22:00", end: "07:00" }), 9 * 60);
  assert.equal(windowMinutes({ start: "08:00", end: "22:00" }), 14 * 60);
  assert.equal(windowMinutes({ start: "07:00", end: "07:00" }), 24 * 60);
  assert.equal(windowMinutes({ start: "nope", end: "07:00" }), null);
});

test("every finding names a path in the document and a sentence a parent can act on", () => {
  const findings = lintPolicy(safeOwner({
    lock_factory_reset: true,
    frp_account_ids: [],
    system_apps: { hidden: ["com.android.launcher3", "com.android.dialer", "com.android.settings"] },
    always_on_vpn: { lockdown: true },
    auto_update: { enabled: false },
    lock_debugging: true,
    os_update: { mode: "windowed", window: { start: "03:00", end: "03:10" } },
    network_guardrails: { min_wifi_security: "personal" },
    focus_lock_task: { enabled: true, packages: [] },
  }));
  for (const finding of findings) {
    assert.match(finding.path, /^device_owner\./, finding.code);
    assert.ok(finding.sentence.length > 30, finding.code);
    assert.ok(!finding.sentence.includes("undefined"), finding.code);
  }
  assert.ok(findings.length >= 8);
});

test("hiding messaging, System UI, or DocumentsUI blocks the publish in parity with Android EmergencySafetyFloor", () => {
  for (const sms of ["com.android.messaging", "com.google.android.apps.messaging", "com.samsung.android.messaging"]) {
    assert.deepEqual(codes(safeOwner({ system_apps: { hidden: [sms] } })), ["HIDDEN_MESSAGING"], sms);
  }
  assert.deepEqual(
    codes(safeOwner({ system_apps: { hidden: ["com.android.systemui"] } })),
    ["HIDDEN_SYSTEM_UI"],
  );
  for (const docs of ["com.android.documentsui", "com.google.android.documentsui"]) {
    assert.deepEqual(codes(safeOwner({ system_apps: { hidden: [docs] } })), ["HIDDEN_DOCUMENTS_UI"], docs);
  }
});
