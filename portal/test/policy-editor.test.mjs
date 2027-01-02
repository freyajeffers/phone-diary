import assert from "node:assert/strict";
import test from "node:test";

import { advancedPolicyPage, devicePage, policyPage } from "../src/views.js";
import {
  BEDTIME_WINDOW,
  APP_BUDGET_EXACT,
  APP_BUDGET_PRESETS,
  appBudgetPreset,
  clockMinutes,
  dailyWindowCrossesMidnight,
  dailyWindowMinutes,
  editorRequiredCategories,
  limitsPolicyFromEditorFields,
  managedDevicePolicyDefaults,
  CARRIED_OWNER_BLOCKS,
  managedDevicePolicyFromEditorFields,
  policyEditorDefaults,
  policyFromEditorFields,
  readAppBudget,
  readDailyWindow,
  schedulesPolicyDefaults,
  windowsOverlap,
  withApprovedPackage,
} from "../src/lib/policy-editor.js";
import { policyBody } from "../src/views/policy-fields.js";

const family = { id: "f1", name: "Household" };
const device = {
  id: "d1",
  family_id: "f1",
  nickname: "Child phone",
  model: "Pixel",
  policy_state: "active",
  last_seen_at: new Date().toISOString(),
};

const revision = (body = {}) => ({ revision: 1, body });

 test("advanced editor defaults include the consent categories without translating them", () => {
  const defaults = policyEditorDefaults({ rules: {} });
  assert.deepEqual(defaults.required, []);
  assert.equal(defaults.capture.screen_text_seconds, 10);
  assert.equal(defaults.capture.location_seconds, 900);

  const html = advancedPolicyPage({
    device, policy: { current_revision: 1 }, revision: revision({ rules: {} }),
    family, email: "parent@example.com", csrf: "csrf",
  });
  assert.doesNotMatch(html, /value="screen_text"/);
  assert.match(html, /value="collection_6"/);
  assert.match(html, /Screen text \(needs the child(?:&#39;|')s consent\)/);
  assert.doesNotMatch(html, /value="location_precise"/);
  assert.match(html, /value="collection_7"/);
  assert.match(html, /Precise location \(GPS-level; needs the child(?:&#39;|')s consent\)/);
});

test("submitted editor fields round-trip exact collection category names", () => {
  const form = new URLSearchParams();
  for (const token of ["collection_1", "collection_2", "collection_3", "collection_4", "collection_5", "collection_6", "collection_7"]) {
    form.append("require_category", token);
  }
  form.set("capture_screen_text", "30");
  form.set("capture_location_minutes", "12");
  form.append("location_provider", "gps");

  assert.deepEqual(editorRequiredCategories(form, { rules: { collection: { required: ["stale"] } } }, true), [
    "usage", "screen", "notifications", "notification_text", "location", "screen_text", "location_precise",
  ]);

  const body = policyFromEditorFields({ rules: { apps: [{ package: "com.example", daily_budget_seconds: 60 }] } }, form);
  assert.deepEqual(body.rules.collection.required, [
    "usage", "screen", "notifications", "notification_text", "location", "screen_text", "location_precise",
  ]);
  assert.equal(body.rules.capture.screen_text_seconds, 30);
  assert.equal(body.rules.capture.location_seconds, 720);
  assert.deepEqual(body.rules.capture.location_providers, ["gps"]);
  assert.deepEqual(body.rules.apps, [{ package: "com.example", daily_budget_seconds: 60 }]);
});

test("file system collection renders from the saved policy and round-trips through save", () => {
  const saved = { rules: { collection: { required: ["usage", "file_system"] } } };
  const html = advancedPolicyPage({
    device, policy: { current_revision: 1 }, revision: revision(saved),
    family, email: "parent@example.com", csrf: "csrf",
  });
  // The ninth switch is the saved value, drawn by the same markup as its siblings.
  assert.match(html, /<input type="checkbox" name="require_category" value="collection_9" checked>/);
  assert.match(html, /<li data-mirror="collection_9">/);
  assert.match(html, /File names and storage details \(needs the child(?:&#39;|')s consent\)/);

  // Saving the form again posts the token back as the exact policy category.
  const form = new URLSearchParams();
  form.append("require_category", "collection_1");
  form.append("require_category", "collection_9");
  assert.deepEqual(editorRequiredCategories(form, saved, true), ["usage", "file_system"]);
  assert.deepEqual(policyFromEditorFields(saved, form).rules.collection.required, ["usage", "file_system"]);

  // A policy without it renders the switch unchecked, and a save that does not
  // carry the token drops it rather than carrying the stale value.
  const off = advancedPolicyPage({
    device, policy: { current_revision: 1 }, revision: revision({ rules: { collection: { required: ["usage"] } } }),
    family, email: "parent@example.com", csrf: "csrf",
  });
  assert.match(off, /<input type="checkbox" name="require_category" value="collection_9" >/);
  const cleared = new URLSearchParams();
  cleared.append("require_category", "collection_1");
  assert.deepEqual(editorRequiredCategories(cleared, { rules: { collection: { required: ["usage", "file_system"] } } }, true), ["usage"]);
});

test("managed-device defaults keep the policy block additive", () => {
  const body = {
    rules: { apps: [{ package: "com.example", daily_budget_seconds: 60 }] },
    device_owner: {
      hardening_profile: "strict",
      hidden_system_apps: ["ignored-by-unknown-shape"],
      system_apps: { restore: false, hidden: ["com.example.bloat"] },
      focus_lock_task: { enabled: true, packages: ["com.example.study"], schedule: { start: "08:30", end: "10:15" } },
      bedtime: { start: "22:00", end: "07:00" },
      always_on_vpn: {
        package: "com.example.vpn",
        lockdown: true,
        allowlist: ["com.example.sync"],
        signer_sha256: "AB:CD:EF",
      },
      frp_account_ids: ["parent@example.test"],
    },
  };
  const defaults = managedDevicePolicyDefaults(body);
  assert.equal(defaults.enabled, true);
  assert.equal(defaults.hardening_profile, "strict");
  assert.deepEqual(defaults.hidden_system_apps, ["com.example.bloat"]);
  assert.deepEqual(defaults.focus_packages, ["com.example.study"]);

  const form = new URLSearchParams();
  form.set("managed_device_owner", "on");
  form.set("device_owner_hardening_profile", "standard");
  form.set("device_owner_enforcement_mode", "suspend");
  form.set("device_owner_private_dns_host", "family.example.test");
  form.set("device_owner_vpn_package", "com.example.vpn");
  form.set("device_owner_vpn_signer_sha256", "AA:BB:CC");
  form.set("device_owner_update_repository_url", "https://fdroid.freyajeffers.rocks/repo/");
  form.set("device_owner_curated_update_packages", "com.jeffers.pantrycraft");
  form.set("device_owner_allowed_system_apps", "com.android.camera\ncom.android.dialer");
  form.set("device_owner_hidden_system_apps", "com.example.bloat\ncom.example.store");
  form.set("device_owner_focus_packages", "com.example.study\ncom.android.dialer");
  form.set("device_owner_vpn_allowlist", "com.example.sync");
  form.set("device_owner_frp_accounts", "parent@example.test\nparent@example.test");
  form.set("device_owner_auto_update", "on");
  form.set("device_owner_restore_system_apps", "on");
  form.set("device_owner_focus_enabled", "on");
  form.set("device_owner_focus_start", "08:30");
  form.set("device_owner_focus_end", "10:15");
  form.set("device_owner_bedtime_start", "22:00");
  form.set("device_owner_bedtime_end", "07:00");
  form.set("device_owner_lock_debugging", "on");
  form.set("device_owner_lock_factory_reset", "on");
  form.set("device_owner_lock_tethering", "on");
  form.set("device_owner_vpn_lockdown", "on");

  const updated = managedDevicePolicyFromEditorFields(body, form);
  assert.deepEqual(updated.device_owner, {
    auto_update: {
      enabled: true,
      repo_url: "https://fdroid.freyajeffers.rocks/repo/",
      curated_pkgs: ["com.jeffers.pantrycraft"],
    },
    hardening_profile: "standard",
    lock_debugging: true,
    lock_factory_reset: true,
    lock_tethering: true,
    enforcement_mode: "suspend",
    system_apps: {
      restore: true,
      allow: ["com.android.camera", "com.android.dialer"],
      hidden: ["com.example.bloat", "com.example.store"],
    },
    focus_lock_task: { enabled: true, packages: ["com.example.study", "com.android.dialer"], schedule: { start: "08:30", end: "10:15" } },
    bedtime: { start: "22:00", end: "07:00" },
    private_dns_host: "family.example.test",
    always_on_vpn: {
      package: "com.example.vpn",
      lockdown: true,
      allowlist: ["com.example.sync"],
      signer_sha256: "AA:BB:CC",
    },
    frp_account_ids: ["parent@example.test"],
  });
  assert.deepEqual(updated.rules.apps, body.rules.apps);
});

test("partial managed-device edits preserve updater and system-app policy fields", () => {
  const body = {
    device_owner: {
      auto_update: {
        enabled: true,
        repo_url: "https://fdroid.freyajeffers.rocks/repo/",
        curated_pkgs: ["com.jeffers.pantrycraft"],
      },
      system_apps: { restore: true, allow: ["com.android.camera"] },
    },
  };
  const form = new URLSearchParams([
    ["managed_device_owner", "on"],
    ["device_owner_hardening_profile", "strict"],
    ["device_owner_enforcement_mode", "hybrid"],
  ]);

  const updated = managedDevicePolicyFromEditorFields(body, form);

  assert.deepEqual(updated.device_owner.auto_update, body.device_owner.auto_update);
  assert.deepEqual(updated.device_owner.system_apps, body.device_owner.system_apps);
});
test("managed-device defaults read the roadmap aliases without changing signed data", () => {
  const defaults = managedDevicePolicyDefaults({
    device_owner: {
      auto_update: { enabled: false, repo_url: "https://fdroid.freyajeffers.rocks/repo/", curated_pkgs: ["com.jeffers.pantrycraft"] },
      enforcement_mode: "hybrid",
      system_apps: { allow: ["com.android.camera"], hide: ["com.example.bloat"] },
      focus_lock_task: { enabled: true, allow_packages: ["com.example.study"] },
      always_on_vpn: { package: "com.example.vpn", lockdown: true, exempt: ["com.example.sync"], signer_sha256: "AB:CD:EF" },
    },
  });
  assert.equal(defaults.auto_update, false);
  assert.equal(defaults.update_repository_url, "https://fdroid.freyajeffers.rocks/repo/");
  assert.deepEqual(defaults.curated_update_packages, ["com.jeffers.pantrycraft"]);
  assert.equal(defaults.enforcement_mode, "hybrid");
  assert.deepEqual(defaults.allowed_system_apps, ["com.android.camera"]);
  assert.deepEqual(defaults.hidden_system_apps, ["com.example.bloat"]);
  assert.deepEqual(defaults.focus_packages, ["com.example.study"]);
  assert.deepEqual(defaults.vpn_allowlist, ["com.example.sync"]);
  assert.equal(defaults.vpn_signer_sha256, "AB:CD:EF");
});

test("managed-device editor preserves hybrid enforcement as an explicit choice", () => {
  const form = new URLSearchParams([
    ["managed_device_owner", "on"],
    ["device_owner_enforcement_mode", "hybrid"],
  ]);
  const updated = managedDevicePolicyFromEditorFields({ rules: { apps: [] } }, form);
  assert.equal(updated.device_owner.enforcement_mode, "hybrid");
});

test("the bedtime camera switch round-trips and is carried forward when the form omits it", () => {
  // Off by default, and read from the one place the phone reads it.
  assert.equal(managedDevicePolicyDefaults({ device_owner: {} }).camera_bedtime, false);
  assert.equal(
    managedDevicePolicyDefaults({ device_owner: { camera: { disabled_bedtime: true } } }).camera_bedtime,
    false,
    "only the field the phone reads counts",
  );
  assert.equal(
    managedDevicePolicyDefaults({ device_owner: { camera: { disabled_bedtime_typo: true } } }).camera_bedtime,
    false,
  );

  const form = new URLSearchParams();
  form.set("managed_device_owner", "on");
  form.set("device_owner_bedtime_start", "21:00");
  form.set("device_owner_bedtime_end", "07:00");
  form.set("device_owner_camera_bedtime", "on");
  const on = managedDevicePolicyFromEditorFields({}, form).device_owner;
  assert.deepEqual(on.camera, { disabled_during_bedtime: true });

  // Clearing the box deletes the block: an absent block is "the camera is available", and a
  // block that said false would be a control the portal claims and the phone ignores.
  form.delete("device_owner_camera_bedtime");
  const off = managedDevicePolicyFromEditorFields({}, form).device_owner;
  assert.equal("camera" in off, false);

  // A page that does not carry the field must not open a camera another page closed.
  const carried = managedDevicePolicyFromEditorFields(
    { device_owner: { camera: { disabled_during_bedtime: true } } },
    new URLSearchParams([["managed_device_owner", "on"], ["device_owner_bedtime_start", "21:00"], ["device_owner_bedtime_end", "07:00"]]),
  );
  assert.deepEqual(carried.device_owner.camera, { disabled_during_bedtime: true });
});

test("unchecked managed-device controls remove only the managed block", () => {
  const body = { rules: { apps: [{ package: "com.example", daily_budget_seconds: 60 }] }, device_owner: { hardening_profile: "strict" } };
  const form = new URLSearchParams();
  form.set("managed_device_owner", "");
  const updated = managedDevicePolicyFromEditorFields(body, form);
  assert.equal("device_owner" in updated, false);
  assert.deepEqual(updated.rules.apps, body.rules.apps);
});

test("managed-device controls are visible without exposing the JSON field vocabulary in checkbox values", () => {
  const html = advancedPolicyPage({
    device,
    policy: { current_revision: 1 },
    revision: revision({ device_owner: { hardening_profile: "strict", focus_lock_task: { enabled: true } } }),
    family,
    email: "parent@example.com",
    csrf: "csrf",
  });
  assert.match(html, /Managed device controls/);
  assert.match(html, /Strict/);
  assert.match(html, /Private DNS/);
  assert.match(html, /Always-on VPN/);
  assert.match(html, /Factory-reset protection/);
  assert.match(html, /name="device_owner_lock_tethering"/);
  assert.match(html, /name="device_owner_camera_bedtime"/);
  assert.match(html, /name="managed_device_owner"/);
  assert.doesNotMatch(html, /name="device_owner_hardening_profile" value="device_owner/);
});

test("device warnings name screen text and precise location separately", () => {
  const html = devicePage({
    device,
    policy: { current_revision: 1 },
    revision: revision({ rules: { apps: [] } }),
    usageRows: [], commands: [], family, email: "parent@example.com", csrf: "csrf",
    required: ["screen_text", "location_precise"],
    capabilities: [
      { capability: "accessibility", state: "denied" },
      { capability: "location", state: "granted" },
      { capability: "location_precise", state: "denied" },
    ],
  });
  assert.match(html, /screen text — the accessibility service is switched off/);
  assert.match(html, /precise location — the location permission is switched off/);
});

test("notification collection explains both access and message text", () => {
  const html = devicePage({
    device,
    policy: { current_revision: 1 },
    revision: revision({ rules: { apps: [] } }),
    usageRows: [], commands: [], family, email: "parent@example.com", csrf: "csrf",
    required: ["notifications", "notification_text"],
    capabilities: [{ capability: "notification_access", state: "denied" }],
  });
  assert.match(html, /notifications — notification access is switched off/);
  assert.match(html, /notification text — notification access is switched off/);
});

test("a rejected acknowledgement is not presented as an active policy", () => {
  const html = policyPage({
    device,
    policy: { current_revision: 1 },
    revision: revision({ rules: { apps: [{ package: "com.example", daily_budget_seconds: 60 }] } }),
    family,
    email: "parent@example.com",
    csrf: "csrf",
    installedApps: [{ package: "com.example", label: "Example" }],
    usageOnlyApps: [],
    ack: { revision: 1, result: "rejected", acknowledged_at: new Date().toISOString(), reason_code: "invalid_policy" },
  });
  assert.doesNotMatch(html, /<span class="pill active">in force<\/span>/);
  assert.match(html, /refused|rejected/i);
});

/* -------------------------------------------------------------------------- */
/* The bedtime window                                                          */
/* -------------------------------------------------------------------------- */

/** A form body as the route reads one. */
const postedForm = (values) => new URLSearchParams(values);

/** The advanced page as the route renders it. */
function advanced(body, page = {}) {
  return advancedPolicyPage({
    device,
    policy: { current_revision: 1 },
    revision: revision(body),
    family,
    email: "parent@example.com",
    csrf: "csrf",
    ...page,
  });
}

test("bedtime windows measure forward across midnight, including the exact boundary", () => {
  const cases = [
    { name: "ordinary overnight", start: "22:00", end: "07:00", minutes: 9 * 60, crossesMidnight: true },
    { name: "late overnight", start: "23:30", end: "06:15", minutes: 6 * 60 + 45, crossesMidnight: true },
    { name: "same day", start: "08:30", end: "17:45", minutes: 9 * 60 + 15, crossesMidnight: false },
    { name: "midnight endpoint", start: "22:00", end: "00:00", minutes: 2 * 60, crossesMidnight: true },
  ];

  for (const expected of cases) {
    const actual = readDailyWindow(
      postedForm({
        device_owner_bedtime_start: expected.start,
        device_owner_bedtime_end: expected.end,
      }),
      BEDTIME_WINDOW,
    );
    assert.deepEqual(actual, {
      window: { start: expected.start, end: expected.end },
      problems: [],
    }, expected.name);
    assert.equal(dailyWindowMinutes(actual.window), expected.minutes, expected.name);
    assert.equal(dailyWindowCrossesMidnight(actual.window), expected.crossesMidnight, expected.name);
  }

  // Equal times retain the editor's documented refusal: they cannot distinguish a zero-length
  // interval from a whole-day interval, and the end field carries the actionable problem.
  const equal = readDailyWindow(
    postedForm({ device_owner_bedtime_start: "00:00", device_owner_bedtime_end: "00:00" }),
    BEDTIME_WINDOW,
  );
  assert.deepEqual(equal, {
    window: null,
    problems: [{ field: "device_owner_bedtime_end", message: "Bedtime must end at a different time than it starts" }],
  });
  assert.equal(dailyWindowMinutes({ start: "00:00", end: "00:00" }), null);
  assert.equal(dailyWindowCrossesMidnight({ start: "00:00", end: "00:00" }), false);
});

test("an overnight bedtime is one night, and only a window with no length is refused", () => {
  // 21:00 → 07:00 is the normal bedtime, not a reversal: it crosses midnight and lasts
  // ten hours. Refusing `start > end` would make the only case a bedtime exists for
  // unsettable.
  const overnight = readDailyWindow(
    postedForm({ device_owner_bedtime_start: "21:00", device_owner_bedtime_end: "07:00" }),
    BEDTIME_WINDOW,
  );
  assert.deepEqual(overnight, { window: { start: "21:00", end: "07:00" }, problems: [] });
  assert.equal(dailyWindowMinutes(overnight.window), 600);
  assert.equal(dailyWindowCrossesMidnight(overnight.window), true);

  const sameDay = readDailyWindow(
    postedForm({ device_owner_bedtime_start: "13:00", device_owner_bedtime_end: "15:00" }),
    BEDTIME_WINDOW,
  );
  assert.equal(dailyWindowMinutes(sameDay.window), 120);
  assert.equal(dailyWindowCrossesMidnight(sameDay.window), false);

  // Equal times are zero minutes or a whole day, and the phone would have to choose.
  const degenerate = readDailyWindow(
    postedForm({ device_owner_bedtime_start: "21:00", device_owner_bedtime_end: "21:00" }),
    BEDTIME_WINDOW,
  );
  assert.equal(degenerate.window, null);
  assert.deepEqual(degenerate.problems, [
    { field: "device_owner_bedtime_end", message: "Bedtime must end at a different time than it starts" },
  ]);
  assert.equal(dailyWindowMinutes({ start: "21:00", end: "21:00" }), null);

  // Blank is how a bedtime is removed, and is not a mistake.
  assert.deepEqual(readDailyWindow(postedForm({}), BEDTIME_WINDOW), { window: null, problems: [] });

  // Half a window is named rather than quietly dropped by the managed block.
  const halfTyped = readDailyWindow(postedForm({ device_owner_bedtime_start: "21:00" }), BEDTIME_WINDOW);
  assert.equal(halfTyped.window, null);
  assert.deepEqual(halfTyped.problems, [
    { field: "device_owner_bedtime_end", message: "Bedtime needs an end time, like 07:00" },
  ]);

  // A time that is not a time gets its own sentence, not the missing-field one.
  const notATime = readDailyWindow(
    postedForm({ device_owner_bedtime_start: "9pm", device_owner_bedtime_end: "07:00" }),
    BEDTIME_WINDOW,
  );
  assert.equal(notATime.problems.length, 1);
  assert.equal(notATime.problems[0].field, "device_owner_bedtime_start");
  assert.match(notATime.problems[0].message, /must be a clock time, like 21:00/);
});

test("a clock time is minutes past midnight, or nothing at all", () => {
  assert.equal(clockMinutes("00:00"), 0);
  assert.equal(clockMinutes("07:30"), 450);
  assert.equal(clockMinutes("21:00"), 1260);
  for (const bad of ["", "24:00", "21:60", "9pm", "21:0", "2100", " 9:00", null, undefined]) {
    assert.equal(clockMinutes(bad), null, `${String(bad)} is not a clock time`);
  }
});

/* -------------------------------------------------------------------------- */
/* The limits page                                                             */
/* -------------------------------------------------------------------------- */

const limitedRevision = revision({
  rules: {
    apps: [
      { package: "com.example.one", daily_budget_seconds: 2700 },
      { package: "com.example.two", daily_budget_seconds: 1800 },
    ],
  },
});

test("the limits page counts what is set before it lists it", () => {
  const html = policyPage({
    device,
    policy: { current_revision: 2 },
    revision: limitedRevision,
    family,
    email: "parent@example.com",
    csrf: "csrf",
    installedApps: [{ package: "com.example.one", label: "One" }, { package: "com.example.two", label: "Two" }],
  });

  assert.match(html, /id="limits-count"[^>]*>2 app limits set: 75 minutes a day in total\./);
  // The count answers "did my limit save?" before the list it counts, not inside it.
  assert.ok(
    html.indexOf('id="limits-count"') < html.indexOf("<legend>Daily limits</legend>"),
    "the count is buried under the list it counts",
  );
  // The rows are a named group, and they point at the sentence that explains a minute.
  assert.match(html, /<fieldset class="stack">\s*<legend>Daily limits<\/legend>/);
  assert.match(html, /id="daily-limits-hint"/);
  assert.match(html, /aria-describedby="daily-limits-hint"/);

  const one = policyPage({
    device,
    policy: { current_revision: 2 },
    revision: revision({ rules: { apps: [{ package: "com.example", daily_budget_seconds: 2700 }] } }),
    family,
    email: "parent@example.com",
    csrf: "csrf",
    installedApps: [{ package: "com.example", label: "Example" }],
  });
  assert.match(one, />1 app limit set: 45 minutes a day\.</);

  // "Nothing set" is already `inForceSentence`'s sentence; a second one would be noise.
  const none = policyPage({
    device,
    policy: { current_revision: 0 },
    revision: revision({ rules: { apps: [] } }),
    family,
    email: "parent@example.com",
    csrf: "csrf",
  });
  assert.doesNotMatch(none, /id="limits-count"/);
  assert.match(none, /No limits have been set for this phone yet\./);
});

/* -------------------------------------------------------------------------- */
/* The advanced page                                                           */
/* -------------------------------------------------------------------------- */

test("the advanced editor groups the bedtime and explains an overnight window", () => {
  const html = advanced({
    rules: { collection: { required: [] } },
    device_owner: { bedtime: { start: "21:00", end: "07:00" } },
  });
  assert.match(html, /<fieldset class="stack">\s*<legend>Bedtime<\/legend>/);
  assert.match(html, /id="bedtime-hint"[^>]*>[^<]*may cross midnight/);
  assert.match(html, /name="device_owner_bedtime_start" type="time" value="21:00"/);
  assert.match(html, /name="device_owner_bedtime_end" type="time" value="07:00"/);
  assert.match(html, /aria-describedby="bedtime-hint"/);
  // The pair that looks backwards is explained rather than left to arithmetic.
  assert.match(html, /Bedtime runs from 21:00 to 07:00, crossing midnight — 10 hours\./);

  const sameDay = advanced({
    rules: { collection: { required: [] } },
    device_owner: { bedtime: { start: "13:00", end: "15:00" } },
  });
  assert.match(sameDay, /Bedtime runs from 13:00 to 15:00 — 2 hours\./);
  assert.doesNotMatch(sameDay, /crossing midnight —/);

  // No window, no sentence: there is no length to report.
  const none = advanced({ rules: { collection: { required: [] } }, device_owner: {} });
  assert.doesNotMatch(none, /id="bedtime-window"/);
});

test("a refused bedtime keeps the chosen times and the other fields", () => {
  const problems = [
    { field: "device_owner_bedtime_end", message: "Bedtime must end at a different time than it starts" },
  ];
  const html = advanced(
    { rules: { collection: { required: [] } }, device_owner: {} },
    {
      draft: postedForm({
        managed_device_owner: "on",
        device_owner_bedtime_start: "21:00",
        device_owner_bedtime_end: "21:00",
      }),
      problems,
    },
  );
  assert.match(html, /name="device_owner_bedtime_end" type="time" value="21:00"/);
  assert.match(html, /id="device_owner_bedtime_end-error">Bedtime must end at a different time than it starts</);
  // The refusal is read first; the hint that explains the field is still there.
  assert.match(html, /aria-invalid="true" aria-describedby="device_owner_bedtime_end-error bedtime-hint"/);
  assert.doesNotMatch(html, /id="bedtime-window"/);
});

/* -------------------------------------------------------------------------- */
/* Form semantics                                                              */
/* -------------------------------------------------------------------------- */

/**
 * Every control on a page, with the ids that name and describe it.
 *
 * The pages are HTML strings and this repository has no DOM, so a small scan stands in
 * for one: enough to hold the contract that matters — a control a screen reader cannot
 * name is a control a person cannot use — and to fail on the next field somebody adds
 * without a label or a hint.
 */
function controls(html) {
  /** Ids a label points at, and the controls a label wraps. */
  const named = new Set();
  const wrapped = new Set();
  for (const label of html.matchAll(/<label\b[^>]*>([\s\S]*?)<\/label>/g)) {
    for (const forAttr of label[0].matchAll(/\bfor="([^"]+)"/g)) named.add(forAttr[1]);
    for (const id of label[1].matchAll(/\bid="([^"]+)"/g)) named.add(id[1]);
    for (const control of label[1].matchAll(/<(input|select|textarea)\b([^>]*)>/g)) wrapped.add(control[0]);
  }
  return [...html.matchAll(/<(input|select|textarea)\b([^>]*)>/g)].map((match) => {
    const [tag, attrs] = [match[1], match[2]];
    const id = /\bid="([^"]+)"/.exec(attrs)?.[1] ?? "";
    return {
      tag,
      attrs,
      id,
      type: /\btype="([^"]+)"/.exec(attrs)?.[1] ?? "",
      labelled: wrapped.has(`<${tag}${attrs}>`) || (id !== "" && named.has(id)) || /\baria-label="[^"]+"/.test(attrs),
      described: (/\baria-describedby="([^"]*)"/.exec(attrs)?.[1] ?? "").split(/\s+/).filter(Boolean),
    };
  });
}

test("every control the policy editors draw can be named and explained", () => {
  const pages = {
    limits: policyPage({
      device,
      policy: { current_revision: 2 },
      revision: limitedRevision,
      family,
      email: "parent@example.com",
      csrf: "csrf",
      installedApps: [{ package: "com.example.one", label: "One" }],
    }),
    advanced: advanced({
      rules: { collection: { required: [] } },
      device_owner: { bedtime: { start: "21:00", end: "07:00" } },
    }),
  };

  let hinted = 0;
  for (const [name, html] of Object.entries(pages)) {
    const ids = new Set([...html.matchAll(/\bid="([^"]+)"/g)].map((match) => match[1]));
    for (const control of controls(html)) {
      if (control.type === "hidden") continue;
      assert.ok(control.labelled, `${name}: a ${control.tag} has no name — ${control.attrs}`);
      if (control.type !== "number" && control.type !== "time") continue;
      hinted += 1;
      assert.ok(control.described.length > 0, `${name}: ${control.attrs} has no hint`);
      for (const target of control.described) {
        assert.ok(ids.has(target), `${name}: aria-describedby points at "${target}", which the page does not render`);
      }
    }
  }
  // Four capture intervals, the location interval and the two windows: nine, plus a row.
  assert.ok(hinted >= 10, `the pages should carry number and time fields at all (saw ${hinted})`);
});

// ---------------------------------------------------------------------------
// A daily budget posted as a preset
// ---------------------------------------------------------------------------
//
// The limits page posts one of five words or an Exact number beside it; an older form
// posts the number itself. All three shapes reach the route, so all three are read here
// rather than in the route, which a unit test cannot import.

/** @param {Record<string, string>} fields */
function budgetForm(fields) {
  const form = new URLSearchParams();
  for (const [name, value] of Object.entries(fields)) form.set(name, value);
  return form;
}

test("a budget is a preset, an exact number, a plain number, or nothing", () => {
  // The five presets the page offers, and what each stores.
  for (const preset of APP_BUDGET_PRESETS) {
    const read = readAppBudget(budgetForm({ minutes_app: preset.value }), "app");
    if (preset.minutes === null) {
      assert.equal(read.limit, "unlimited", `${preset.label} should carry no rule at all`);
    } else {
      assert.deepEqual(read, { limit: "minutes", minutes: preset.minutes }, preset.label);
    }
  }

  // `unlimited` is not 1440 minutes: a whole-day budget is a limit the phone enforces and
  // the page counts, and "no limit" is the absence of a rule.
  assert.equal(APP_BUDGET_PRESETS.find((preset) => preset.value === "unlimited")?.minutes, null);

  // Exact reads the box beside it.
  assert.deepEqual(
    readAppBudget(budgetForm({ minutes_app: APP_BUDGET_EXACT, minutes_exact_app: "45" }), "app"),
    { limit: "minutes", minutes: 45 },
  );
  assert.equal(readAppBudget(budgetForm({ minutes_app: APP_BUDGET_EXACT, minutes_exact_app: "" }), "app").limit, "invalid");
  assert.equal(readAppBudget(budgetForm({ minutes_app: APP_BUDGET_EXACT, minutes_exact_app: "1441" }), "app").limit, "invalid");

  // An older form posts the number itself, and that still publishes.
  assert.deepEqual(readAppBudget(budgetForm({ minutes_app: "45" }), "app"), { limit: "minutes", minutes: 45 });
  assert.deepEqual(readAppBudget(budgetForm({ minutes_app: "0" }), "app"), { limit: "minutes", minutes: 0 });

  // Anything else is refused rather than guessed: a number the route cannot read is a
  // sentence naming the app, not a silent default of an hour.
  for (const value of ["", "nonsense", "1441", "-5", "45.5 minutes"]) {
    assert.equal(
      readAppBudget(budgetForm({ minutes_app: value }), "app").limit,
      "invalid",
      `"${value}" should be refused`,
    );
  }
  assert.equal(readAppBudget(budgetForm({}), "app").limit, "invalid", "a row that posted nothing is not a budget");
});

test("a stored budget is shown as the chip that means it", () => {
  assert.equal(appBudgetPreset(15), "15");
  assert.equal(appBudgetPreset(30), "30");
  assert.equal(appBudgetPreset(60), "60");
  assert.equal(appBudgetPreset(0), "blocked");
  // No rule at all is Unlimited; a number that is not a preset is Exact.
  assert.equal(appBudgetPreset(null), "unlimited");
  assert.equal(appBudgetPreset(undefined), "unlimited");
  assert.equal(appBudgetPreset(45), APP_BUDGET_EXACT);
  assert.equal(appBudgetPreset(1440), APP_BUDGET_EXACT, "a whole day is a limit, not an absence of one");
  // And the round trip: every preset's own minutes map back to its own chip.
  for (const preset of APP_BUDGET_PRESETS) {
    if (preset.minutes === null) continue;
    assert.equal(appBudgetPreset(preset.minutes), preset.value, preset.label);
  }
});

test("a calendar, places and study presets survive an advanced-editor save", () => {
  const calendar = {
    v: 1,
    source: "school_district",
    early_release_end: "12:30",
    exceptions: [{ kind: "no_school", start: "2026-11-26", end: "2026-11-27", summary: "Thanksgiving" }],
  };
  const profiles = { enabled: true, places: [{ id: "home", label: "Home", lat: 39.5, lon: -119.8, radius_m: 300, profile: "home" }] };
  const studyPresets = [{ id: "homework", days: ["MO"], start: "16:00", end: "17:30", packages: [] }];
  const body = {
    rules: { apps: [] },
    device_owner: { auto_update: true, calendar, location_profiles: profiles, study_presets: studyPresets },
  };
  const form = new URLSearchParams();
  form.set("managed_device_owner", "on");
  form.set("device_owner_lock_debugging", "on");

  const updated = managedDevicePolicyFromEditorFields(body, form);

  // The editor does not render these blocks, so a save must not delete them.
  assert.deepEqual(updated.device_owner.calendar, calendar);
  assert.deepEqual(updated.device_owner.location_profiles, profiles);
  assert.deepEqual(updated.device_owner.study_presets, studyPresets);
  assert.equal(updated.device_owner.lock_debugging, true);
});

test("a block the policy never had is not invented by a save", () => {
  const form = new URLSearchParams();
  form.set("managed_device_owner", "on");
  const updated = managedDevicePolicyFromEditorFields({ rules: { apps: [] }, device_owner: {} }, form);
  for (const key of CARRIED_OWNER_BLOCKS) {
    assert.equal(Object.hasOwn(updated.device_owner, key), false, key);
  }
});

// ---------------------------------------------------------------------------
// Approving a quarantined app
// ---------------------------------------------------------------------------
//
// The limits page posts `approve=<package>` beside a waiting app; the rule for what that
// publishes lives here because the route cannot be imported by a test. What matters is
// that an approval is additive, idempotent, and no answer at all when there is no
// managed-device block to write into.

test("approving a waiting app adds it to the quarantine allowlist", () => {
  const body = { rules: { apps: [] }, device_owner: { quarantine: { approved: ["com.example.old"] } } };
  const decision = withApprovedPackage(body, "com.example.chat");
  assert.equal(decision.ok, true);
  assert.deepEqual(decision.body.device_owner.quarantine.approved, ["com.example.old", "com.example.chat"]);
  // The rest of the document is carried, not rebuilt: a publish that dropped `rules` would
  // answer one app by erasing every limit the phone enforces.
  assert.deepEqual(decision.body.rules, { apps: [] });
  assert.deepEqual(body.device_owner.quarantine.approved, ["com.example.old"], "the draft is not mutated");
});

test("an app already approved is not approved twice", () => {
  const body = { device_owner: { quarantine: { approved: ["com.example.chat"] } } };
  const decision = withApprovedPackage(body, "com.example.chat");
  assert.equal(decision.ok, true);
  assert.deepEqual(decision.body.device_owner.quarantine.approved, ["com.example.chat"]);
});

test("a policy with no quarantine block gains one, with the approval in it", () => {
  const decision = withApprovedPackage({ device_owner: { camera_disabled: true } }, "com.example.chat");
  assert.equal(decision.ok, true);
  assert.deepEqual(decision.body.device_owner, {
    camera_disabled: true,
    quarantine: { approved: ["com.example.chat"] },
  });
});

test("an approval needs a managed-device block to land in", () => {
  // No block at all, a block that is not an object, and a body that is an array are all
  // refused rather than invented — the page says so instead of publishing a document the
  // family never wrote.
  for (const body of [{}, { rules: { apps: [] } }, { device_owner: [] }, { device_owner: "managed" }, [], null, "x"]) {
    const decision = withApprovedPackage(body, "com.example.chat");
    assert.equal(decision.ok, false, JSON.stringify(body));
    assert.equal(decision.reason, "no_managed_block", JSON.stringify(body));
  }
});

test("a blank package is not an approval", () => {
  for (const value of ["", "   ", null, undefined]) {
    const decision = withApprovedPackage({ device_owner: {} }, value);
    assert.equal(decision.ok, false);
    assert.equal(decision.reason, "missing_package");
  }
  // And the package is trimmed, because the button's value arrives from a form.
  const decision = withApprovedPackage({ device_owner: {} }, "  com.example.chat  ");
  assert.deepEqual(decision.body.device_owner.quarantine.approved, ["com.example.chat"]);
});

test("the VPN signer pin round-trips and a blank field omits the key (R12-AN-03)", () => {
  const form = new URLSearchParams([
    ["managed_device_owner", "on"],
    ["device_owner_vpn_package", "com.example.vpn"],
  ]);
  // Blank is omitted rather than written as "": the phone reads a missing signer as
  // "refuse", and an empty string must not become a pin that matches nothing.
  const unpinned = managedDevicePolicyFromEditorFields({}, form);
  assert.equal(Object.hasOwn(unpinned.device_owner.always_on_vpn, "signer_sha256"), false);

  form.set("device_owner_vpn_signer_sha256", "  AA:BB:CC  ");
  const pinned = managedDevicePolicyFromEditorFields({}, form);
  assert.equal(pinned.device_owner.always_on_vpn.signer_sha256, "AA:BB:CC");

  // The editor draws the pin back into the field, so saving an unrelated change does not
  // drop it and leave the phone refusing a policy the parent just re-published.
  const html = advancedPolicyPage({
    device,
    policy: { current_revision: 1 },
    revision: revision({ device_owner: { always_on_vpn: { package: "com.example.vpn", signer_sha256: "AB:CD" } } }),
    family,
    email: "parent@example.com",
    csrf: "csrf",
  });
  assert.match(html, /name="device_owner_vpn_signer_sha256"[^>]*value="AB:CD"/);
});

test("default policyBody omits unused top-level bedtime", () => {
  const body = policyBody(null);
  assert.equal(Object.hasOwn(body, "bedtime"), false);
  assert.deepEqual(body.rules.apps, []);
  assert.deepEqual(body.rules.exceptions, [{ kind: "emergency_calling" }]);
});

test("limits editor serializes weekday/weekend routines, daily cap, and category limits without Device Owner", () => {
  const form = new URLSearchParams([
    ["schedule_editor", "1"],
    ["daily_cap_minutes", "120"],
    ["category_minutes_games", "45"],
    ["category_minutes_social", "30"],
    ["category_minutes_video", ""],
    ["schedule_bedtime_weekdays_start", "21:00"],
    ["schedule_bedtime_weekdays_end", "07:00"],
    ["schedule_bedtime_weekends_start", "22:30"],
    ["schedule_bedtime_weekends_end", "08:30"],
    ["schedule_focus_name", "School"],
    ["schedule_focus_weekdays_start", "08:30"],
    ["schedule_focus_weekdays_end", "12:00"],
    ["schedule_focus_weekdays_start_2", "13:00"],
    ["schedule_focus_weekdays_end_2", "15:00"],
  ]);

  const { body, problems } = limitsPolicyFromEditorFields(
    { rules: { apps: [], exceptions: [{ kind: "emergency_calling" }] } },
    form,
  );
  assert.deepEqual(problems, []);
  assert.equal(body.device_owner, undefined);
  assert.equal(body.rules.daily_cap_seconds, 7200);
  assert.deepEqual(body.rules.categories, [
    { category: "games", daily_budget_seconds: 2700 },
    { category: "social", daily_budget_seconds: 1800 },
  ]);
  assert.deepEqual(body.rules.schedules.bedtime, {
    weekdays: [{ start: "21:00", end: "07:00" }],
    weekends: [{ start: "22:30", end: "08:30" }],
  });
  assert.deepEqual(body.rules.schedules.focus, [
    {
      name: "School",
      enabled: true,
      weekdays: [
        { start: "08:30", end: "12:00" },
        { start: "13:00", end: "15:00" },
      ],
    },
  ]);
});

test("limits editor rejects duration ceiling violations, overlapping windows, and out-of-range caps", () => {
  assert.equal(windowsOverlap({ start: "08:30", end: "12:00" }, { start: "11:30", end: "15:00" }), true);
  assert.equal(windowsOverlap({ start: "08:30", end: "12:00" }, { start: "12:00", end: "15:00" }), false);
  assert.equal(windowsOverlap({ start: "21:00", end: "07:00" }, { start: "06:00", end: "08:00" }), true);

  const form = new URLSearchParams([
    ["schedule_editor", "1"],
    ["daily_cap_minutes", "1500"],
    ["category_minutes_games", "-5"],
    ["schedule_bedtime_weekdays_start", "18:00"],
    ["schedule_bedtime_weekdays_end", "09:00"],
    ["schedule_focus_weekdays_start", "08:00"],
    ["schedule_focus_weekdays_end", "19:00"],
    ["schedule_focus_weekends_start", "09:00"],
    ["schedule_focus_weekends_end", "12:00"],
    ["schedule_focus_weekends_start_2", "11:00"],
    ["schedule_focus_weekends_end_2", "14:00"],
  ]);

  const { problems } = limitsPolicyFromEditorFields({ rules: { apps: [] } }, form);
  const fields = problems.map((p) => p.field);
  assert.ok(fields.includes("daily_cap_minutes"));
  assert.ok(fields.includes("category_minutes_games"));
  assert.ok(fields.includes("schedule_bedtime_weekdays_end"));
  assert.ok(fields.includes("schedule_focus_weekdays_end"));
  assert.ok(fields.includes("schedule_focus_weekends_start_2"));
});

test("limits page renders legacy device_owner bedtime and focus schedules accurately", () => {
  const legacy = {
    rules: { apps: [], exceptions: [{ kind: "emergency_calling" }] },
    device_owner: {
      bedtime: { start: "21:00", end: "07:00" },
      focus_lock_task: { enabled: true, schedule: { start: "08:30", end: "15:00" } },
    },
  };
  const defaults = schedulesPolicyDefaults(legacy);
  assert.deepEqual(defaults.bedtime.weekdays, [{ start: "21:00", end: "07:00" }]);
  assert.deepEqual(defaults.bedtime.weekends, [{ start: "21:00", end: "07:00" }]);
  assert.deepEqual(defaults.focus.windows.weekdays, [{ start: "08:30", end: "15:00" }]);

  const html = policyPage({
    device,
    policy: { current_revision: 1 },
    revision: revision(legacy),
    family,
    email: "parent@example.com",
    csrf: "csrf",
  });
  assert.match(html, /name="schedule_bedtime_weekdays_start" type="time" value="21:00"/);
  assert.match(html, /name="schedule_bedtime_weekdays_end" type="time" value="07:00"/);
  assert.match(html, /name="schedule_focus_weekdays_start" type="time" value="08:30"/);
  assert.match(html, /name="schedule_focus_weekdays_end" type="time" value="15:00"/);
});
