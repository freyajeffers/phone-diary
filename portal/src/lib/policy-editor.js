// Policy-editor field names and category values are part of the server contract.
// Keep them literal: Android collectors and collection-gap RPCs consume these strings.

export const POLICY_COLLECTION_CATEGORIES = Object.freeze([
  "usage",
  "screen",
  "notifications",
  "notification_text",
  "location",
  "screen_text",
  "location_precise",
  "call_log",
  "file_system",
  "sms_metadata",
  "sms_text",
]);

// The HTML form must not expose the policy's internal category vocabulary. The server
// translates these stable opaque tokens back to the exact strings the Android client and
// RPC contract consume. The legacy internal values remain accepted on POST so older
// bookmarked/forms do not silently erase a parent's existing collection choices.
export const POLICY_COLLECTION_FORM_TOKENS = Object.freeze({
  usage: "collection_1",
  screen: "collection_2",
  notifications: "collection_3",
  notification_text: "collection_4",
  location: "collection_5",
  screen_text: "collection_6",
  location_precise: "collection_7",
  call_log: "collection_8",
  file_system: "collection_9",
  sms_metadata: "collection_10",
  sms_text: "collection_11",
});

const POLICY_COLLECTION_TOKEN_CATEGORIES = Object.freeze(
  Object.fromEntries(Object.entries(POLICY_COLLECTION_FORM_TOKENS).map(([category, token]) => [token, category])),
);

function categoryFromEditorValue(value) {
  const text = String(value).trim();
  return POLICY_COLLECTION_TOKEN_CATEGORIES[text]
    ?? (POLICY_COLLECTION_CATEGORIES.includes(text) ? text : "");
}

const DEFAULT_CAPTURE = Object.freeze({
  screen_text_seconds: 10,
  app_open_seconds: 10,
  usage_reseed_seconds: 600,
  sync_minutes: 15,
  location_seconds: 900,
  location_providers: ["gps", "network"],
});

const DEFAULT_MANAGED_DEVICE = Object.freeze({
  enabled: false,
  auto_update: true,
  update_repository_url: "",
  curated_update_packages: [],
  hardening_profile: "standard",
  lock_debugging: false,
  lock_factory_reset: false,
  lock_tethering: false,
  enforcement_mode: "overlay",
  restore_system_apps: true,
  allowed_system_apps: [],
  hidden_system_apps: [],
  focus_enabled: false,
  focus_packages: [],
  bedtime_start: "",
  bedtime_end: "",
  camera_bedtime: false,
  focus_start: "",
  focus_end: "",
  private_dns_host: "",
  vpn_package: "",
  vpn_lockdown: false,
  vpn_allowlist: [],
  vpn_signer_sha256: "",
  frp_account_ids: [],
  browser_enabled: false,
  browser_packages: [],
  browser_safe_search: true,
  browser_youtube_restricted: true,
  wifi_security: "open",
  wifi_ssids: [],
  lock_wifi_config: false,
  lock_airplane_mode: false,
  lock_data_roaming: false,
  lock_mobile_network_config: false,
  lock_location_config: false,
  os_update_mode: "automatic",
  os_update_start: "",
  os_update_end: "",
  os_update_stale_days: 14,
  quarantine_enabled: true,
  quarantine_approved: [],
  ice_contact: "",
});

function lines(value) {
  return String(value ?? "")
    .split(/[\n,]/)
    .map((item) => item.trim())
    .filter(Boolean)
    .filter((item, index, all) => all.indexOf(item) === index);
}

/** @param {any} body */
export function managedDevicePolicyDefaults(body = {}) {
  const owner = body?.device_owner && typeof body.device_owner === "object" && !Array.isArray(body.device_owner)
    ? body.device_owner
    : body?.rules?.device_owner && typeof body.rules.device_owner === "object" && !Array.isArray(body.rules.device_owner)
      ? body.rules.device_owner
      : null;
  const systemApps = owner?.system_apps && typeof owner.system_apps === "object" ? owner.system_apps : {};
  const focus = owner?.focus_lock_task && typeof owner.focus_lock_task === "object" ? owner.focus_lock_task : {};
  const vpn = owner?.always_on_vpn && typeof owner.always_on_vpn === "object" ? owner.always_on_vpn : {};
  const browser = owner?.browser_policy && typeof owner.browser_policy === "object" ? owner.browser_policy : {};
  const network =
    owner?.network_guardrails && typeof owner.network_guardrails === "object" ? owner.network_guardrails : {};
  const update = owner?.os_update && typeof owner.os_update === "object" ? owner.os_update : {};
  const quarantine = owner?.quarantine && typeof owner.quarantine === "object" ? owner.quarantine : {};
  const autoUpdate = owner?.auto_update;
  const updateRepositoryUrl = typeof owner?.update_repository_url === "string"
    ? owner.update_repository_url
    : typeof autoUpdate?.repo_url === "string" ? autoUpdate.repo_url : "";
  const curatedUpdatePackages = Array.isArray(owner?.curated_update_packages)
    ? [...owner.curated_update_packages]
    : Array.isArray(autoUpdate?.curated_pkgs) ? [...autoUpdate.curated_pkgs] : [];
  return {
    ...DEFAULT_MANAGED_DEVICE,
    enabled: Boolean(owner),
    auto_update: typeof autoUpdate === "object" && autoUpdate !== null ? autoUpdate.enabled !== false : autoUpdate !== false,
    update_repository_url: updateRepositoryUrl,
    curated_update_packages: curatedUpdatePackages,
    hardening_profile: ["dev", "standard", "strict"].includes(owner?.hardening_profile)
      ? owner.hardening_profile
      : DEFAULT_MANAGED_DEVICE.hardening_profile,
    lock_debugging: owner?.lock_debugging === true,
    lock_factory_reset: owner?.lock_factory_reset === true,
    lock_tethering: owner?.lock_tethering === true,
    enforcement_mode: ["overlay", "suspend", "hybrid"].includes(owner?.enforcement_mode)
      ? owner.enforcement_mode
      : DEFAULT_MANAGED_DEVICE.enforcement_mode,
    restore_system_apps: systemApps.restore !== false,
    allowed_system_apps: Array.isArray(systemApps.allowed)
      ? [...systemApps.allowed]
      : Array.isArray(systemApps.allow) ? [...systemApps.allow] : [],
    hidden_system_apps: Array.isArray(systemApps.hidden)
      ? [...systemApps.hidden]
      : Array.isArray(systemApps.hide) ? [...systemApps.hide] : [],
    focus_enabled: owner?.focus_lock_task === true || focus.enabled === true,
    focus_packages: Array.isArray(focus.packages)
      ? [...focus.packages]
      : Array.isArray(focus.allow_packages) ? [...focus.allow_packages] : [],
    bedtime_start: typeof owner?.bedtime?.start === "string" ? owner.bedtime.start : "",
    bedtime_end: typeof owner?.bedtime?.end === "string" ? owner.bedtime.end : "",
    // The camera has one switch and no window of its own: it follows bedtime, so a policy
    // with no bedtime shows this off however the document is spelled.
    camera_bedtime: owner?.camera?.disabled_during_bedtime === true,
    focus_start: typeof focus.schedule?.start === "string" ? focus.schedule.start : "",
    focus_end: typeof focus.schedule?.end === "string" ? focus.schedule.end : "",
    private_dns_host: typeof owner?.private_dns_host === "string" ? owner.private_dns_host : "",
    vpn_package: typeof vpn.package === "string" ? vpn.package : "",
    // The certificate the phone checks before it locks itself into the VPN (R12-AN-03).
    // Carried through verbatim: the phone normalises the digest, so a colon a tool printed
    // must not be the reason a parent has to retype it.
    vpn_signer_sha256: typeof vpn.signer_sha256 === "string" ? vpn.signer_sha256 : "",
    vpn_lockdown: vpn.lockdown === true,
    vpn_allowlist: Array.isArray(vpn.allowlist)
      ? [...vpn.allowlist]
      : Array.isArray(vpn.exempt) ? [...vpn.exempt] : [],
    frp_account_ids: Array.isArray(owner?.frp_account_ids) ? [...owner.frp_account_ids] : [],
    browser_enabled: owner?.browser_policy !== undefined && owner?.browser_policy !== null && browser.enabled !== false,
    browser_packages: Array.isArray(browser.packages) ? [...browser.packages] : [],
    browser_safe_search: browser.safe_search !== false,
    browser_youtube_restricted: browser.youtube_restricted !== false,
    wifi_security: ["open", "personal", "enterprise"].includes(network.min_wifi_security)
      ? network.min_wifi_security
      : DEFAULT_MANAGED_DEVICE.wifi_security,
    wifi_ssids: Array.isArray(network.wifi_ssid_allowlist)
      ? [...network.wifi_ssid_allowlist]
      : Array.isArray(network.ssids) ? [...network.ssids] : [],
    lock_wifi_config: network.lock_wifi_config === true,
    lock_airplane_mode: network.lock_airplane_mode === true,
    lock_data_roaming: network.lock_data_roaming === true,
    lock_mobile_network_config: network.lock_mobile_network_config === true,
    lock_location_config: network.lock_location_config === true,
    os_update_mode: ["automatic", "windowed", "freeze"].includes(update.mode)
      ? update.mode
      : DEFAULT_MANAGED_DEVICE.os_update_mode,
    os_update_start: typeof update.window?.start === "string" ? update.window.start : "",
    os_update_end: typeof update.window?.end === "string" ? update.window.end : "",
    os_update_stale_days:
      Number.isInteger(update.stale_after_days) && update.stale_after_days >= 1
        ? update.stale_after_days
        : DEFAULT_MANAGED_DEVICE.os_update_stale_days,
    // Quarantine is on unless the document says otherwise: the block is absent on every
    // policy written before it existed, and a managed phone should hold new apps then too.
    quarantine_enabled: quarantine.enabled !== false,
    quarantine_approved: Array.isArray(quarantine.approved) ? [...quarantine.approved] : [],
    ice_contact: typeof owner?.ice_contact === "string" ? owner.ice_contact : "",
  };
}

/**
 * Convert the managed-device part of the advanced form into the canonical root-level policy
 * block. The hidden marker makes old combined-editor POSTs leave this new block untouched.
 * @param {any} body
 * @param {URLSearchParams|FormData} form
 */
export function managedDevicePolicyFromEditorFields(body = {}, form) {
  if (!form.has("managed_device_owner")) return { ...body };
  const next = { ...body };
  if (!form.get("managed_device_owner")) {
    delete next.device_owner;
    return next;
  }
  const get = (name) => String(form.get(name) ?? "").trim();
  const existingOwner = body?.device_owner;
  const hasAutoUpdateEditorFields = [
    "device_owner_auto_update",
    "device_owner_update_repository_url",
    "device_owner_curated_update_packages",
  ].some((name) => form.has(name));
  const hasSystemAppEditorFields = [
    "device_owner_restore_system_apps",
    "device_owner_allowed_system_apps",
    "device_owner_hidden_system_apps",
  ].some((name) => form.has(name));
  const curatedUpdatePackages = lines(form.get("device_owner_curated_update_packages"));
  const updateRepositoryUrl = get("device_owner_update_repository_url");
  const autoUpdateEnabled = form.has("device_owner_auto_update");
  const autoUpdate = hasAutoUpdateEditorFields
    ? updateRepositoryUrl || curatedUpdatePackages.length > 0
      ? {
          enabled: autoUpdateEnabled,
          ...(updateRepositoryUrl ? { repo_url: updateRepositoryUrl } : {}),
          ...(curatedUpdatePackages.length > 0 ? { curated_pkgs: curatedUpdatePackages } : {}),
        }
      : autoUpdateEnabled
    : existingOwner?.auto_update;
  const allowedSystemApps = lines(form.get("device_owner_allowed_system_apps"));
  const systemApps = hasSystemAppEditorFields
    ? {
        restore: form.has("device_owner_restore_system_apps"),
        ...(allowedSystemApps.length > 0 ? { allow: allowedSystemApps } : {}),
        hidden: lines(form.get("device_owner_hidden_system_apps")),
      }
    : existingOwner?.system_apps;
  // Quarantine is carried forward when the form does not show it: an approval made on the
  // limits page must survive a later publish from a page that does not repeat the field.
  const hasQuarantineFields = ["device_owner_quarantine_enabled", "device_owner_quarantine_approved"].some((name) => form.has(name));
  const quarantine = hasQuarantineFields
    ? {
        enabled: form.has("device_owner_quarantine_enabled"),
        approved: lines(form.get("device_owner_quarantine_approved")),
      }
    : existingOwner?.quarantine;
  // The camera switch is carried forward when the form does not show it, for the same
  // reason as quarantine: another page's publish must not silently open the camera.
  const camera = form.has("device_owner_camera_bedtime")
    ? { disabled_during_bedtime: form.has("device_owner_camera_bedtime") }
    : existingOwner?.camera;
  const managed = {
    auto_update: autoUpdate,
    hardening_profile: ["dev", "standard", "strict"].includes(get("device_owner_hardening_profile"))
      ? get("device_owner_hardening_profile")
      : "standard",
    lock_debugging: form.has("device_owner_lock_debugging"),
    lock_factory_reset: form.has("device_owner_lock_factory_reset"),
    lock_tethering: form.has("device_owner_lock_tethering"),
    enforcement_mode: ["overlay", "suspend", "hybrid"].includes(get("device_owner_enforcement_mode"))
      ? get("device_owner_enforcement_mode")
      : "overlay",
    system_apps: systemApps,
    focus_lock_task: {
      enabled: form.has("device_owner_focus_enabled"),
      packages: lines(form.get("device_owner_focus_packages")),
      schedule: {
        start: get("device_owner_focus_start"),
        end: get("device_owner_focus_end"),
      },
    },
    bedtime: {
      start: get("device_owner_bedtime_start"),
      end: get("device_owner_bedtime_end"),
    },
    private_dns_host: get("device_owner_private_dns_host") || null,
    always_on_vpn: {
      package: get("device_owner_vpn_package"),
      lockdown: form.has("device_owner_vpn_lockdown"),
      allowlist: lines(form.get("device_owner_vpn_allowlist")),
      // Omitted rather than written as an empty string when the field is blank: a policy
      // that names a VPN and no signer is refused by the phone, and an empty string would
      // read as "pinned to nothing" instead of "not pinned" (R12-AN-03).
      ...(get("device_owner_vpn_signer_sha256") ? { signer_sha256: get("device_owner_vpn_signer_sha256") } : {}),
    },
    frp_account_ids: lines(form.get("device_owner_frp_accounts")),
    ...(quarantine !== undefined && quarantine !== null ? { quarantine } : {}),
    // A parent's emergency contact, carried forward when the form does not show the field:
    // an older bookmarked form must not erase the one line a finder would read.
    ...(form.has("device_owner_ice_contact")
      ? { ice_contact: get("device_owner_ice_contact").slice(0, 80) }
      : existingOwner?.ice_contact
        ? { ice_contact: existingOwner.ice_contact }
        : {}),
  };
  const guardrails = managedGuardrailBlocks(form, existingOwner);
  for (const key of ["browser_policy", "network_guardrails", "os_update"]) {
    const value = guardrails[key];
    // Absent or `null` both mean "no such control": the document's rule is that a missing
    // block is off, and a JSON null would be neither the object nor the boolean the shape
    // validator expects.
    if (value !== undefined && value !== null) managed[key] = value;
  }
  if (!managed.focus_lock_task.schedule.start || !managed.focus_lock_task.schedule.end) {
    delete managed.focus_lock_task.schedule;
  }
  if (!managed.bedtime.start || !managed.bedtime.end) delete managed.bedtime;
  // An absent camera block is "camera stays available", so a cleared switch deletes the key
  // instead of writing a block that claims a control it does not have.
  if (camera?.disabled_during_bedtime === true) {
    managed.camera = { disabled_during_bedtime: true };
  } else {
    delete managed.camera;
  }
  if (!managed.always_on_vpn.package) delete managed.always_on_vpn;

  // Blocks this editor does not render are carried forward verbatim. The managed block is
  // rebuilt from the fields below, so without this a parent who imported a school
  // calendar (or configured places, or a study window) and then changed a limit would
  // silently lose it — the page would keep offering an imported calendar that the next
  // signed revision no longer carried.
  for (const key of CARRIED_OWNER_BLOCKS) {
    if (existingOwner?.[key] !== undefined) managed[key] = existingOwner[key];
  }

  next.device_owner = managed;
  return next;
}

/**
 * The browser, wireless and Android-update blocks, as the advanced form posts them.
 *
 * The three groups are returned separately rather than merged into one object because each
 * has a different way of saying "off": an absent key. A `null` in the policy document would
 * be a value the shape validator has to reject (it is neither the object nor the boolean it
 * expects), so removing a control means deleting the key, and `null` here is that
 * instruction rather than a value to write.
 *
 * `undefined` means "this form did not carry the fields at all" — an older bookmarked form,
 * or a harness that posts only the limits. Leaving the stored block alone is the only safe
 * reading: rewriting it from fields the form never showed would erase a parent's setting by
 * saving a different section.
 *
 * @param {URLSearchParams|FormData} form
 * @param {any} existingOwner the document's current `device_owner`, for the untouched case
 * @returns {{browser_policy?: any, network_guardrails?: any, os_update?: any}}
 */
export function managedGuardrailBlocks(form, existingOwner) {
  const hasEditorFields = [
    "device_owner_browser_enabled",
    "device_owner_wifi_security",
    "device_owner_os_update_mode",
  ].some((name) => form.has(name));
  if (!hasEditorFields) {
    return {
      browser_policy: existingOwner?.browser_policy,
      network_guardrails: existingOwner?.network_guardrails,
      os_update: existingOwner?.os_update,
    };
  }

  const get = (name) => String(form.get(name) ?? "").trim();
  const browserPackages = lines(form.get("device_owner_browser_packages"));
  const browserPolicy = form.has("device_owner_browser_enabled")
    ? {
        enabled: true,
        ...(browserPackages.length > 0 ? { packages: browserPackages } : {}),
        safe_search: form.has("device_owner_browser_safe_search"),
        youtube_restricted: form.has("device_owner_browser_youtube_restricted"),
      }
    : null;

  const wifiSecurity = ["open", "personal", "enterprise"].includes(get("device_owner_wifi_security"))
    ? get("device_owner_wifi_security")
    : "open";
  const wifiSsids = lines(form.get("device_owner_wifi_ssids"));
  const locks = {
    lock_wifi_config: form.has("device_owner_lock_wifi_config"),
    lock_airplane_mode: form.has("device_owner_lock_airplane_mode"),
    lock_data_roaming: form.has("device_owner_lock_data_roaming"),
    lock_mobile_network_config: form.has("device_owner_lock_mobile_network_config"),
    lock_location_config: form.has("device_owner_lock_location_config"),
  };
  const guardrailsInert =
    wifiSecurity === "open" && wifiSsids.length === 0 && Object.values(locks).every((locked) => !locked);
  const networkGuardrails = guardrailsInert
    ? null
    : {
        min_wifi_security: wifiSecurity,
        ...(wifiSsids.length > 0 ? { wifi_ssid_allowlist: wifiSsids } : {}),
        ...locks,
      };

  const updateMode = ["automatic", "windowed", "freeze"].includes(get("device_owner_os_update_mode"))
    ? get("device_owner_os_update_mode")
    : "automatic";
  const staleDays = Number(get("device_owner_os_update_stale_days"));
  const updateStart = get("device_owner_os_update_start");
  const updateEnd = get("device_owner_os_update_end");
  const keepsWindow = updateMode === "windowed" && updateStart !== "" && updateEnd !== "";
  const osUpdate =
    updateMode === "automatic"
      ? null
      : {
          mode: updateMode,
          ...(keepsWindow ? { window: { start: updateStart, end: updateEnd } } : {}),
          ...(Number.isFinite(staleDays) && staleDays >= 1 ? { stale_after_days: Math.round(staleDays) } : {}),
        };

  return { browser_policy: browserPolicy, network_guardrails: networkGuardrails, os_update: osUpdate };
}

/**
 * Managed-device blocks the advanced editor does not render.
 *
 * They are owned by their own pages and carried through a publish unchanged, so editing an
 * unrelated rule cannot delete them.
 */
export const CARRIED_OWNER_BLOCKS = Object.freeze(["calendar", "location_profiles", "study_presets"]);

/**
 * The bedtime the managed-device block edits.
 *
 * The field names live beside the rule that reads them, so the route that validates a
 * publish and the page that renders the form cannot spell them differently.
 */
export const BEDTIME_WINDOW = Object.freeze({
  startField: "device_owner_bedtime_start",
  endField: "device_owner_bedtime_end",
  label: "Bedtime",
});

/** The overnight Android-update window: the same shape, a different question. */
export const UPDATE_WINDOW = Object.freeze({
  startField: "device_owner_os_update_start",
  endField: "device_owner_os_update_end",
  label: "Update window",
});

/** The windowed update mode, which is the only one that needs a window. */
export const UPDATE_MODE_WINDOWED = "windowed";

/** A whole day, in minutes. */
const DAY_MINUTES = 24 * 60;

/** `HH:MM` on a 24-hour clock — the shape `input type="time"` posts when seconds are not asked for. */
const CLOCK_TIME = /^([01]\d|2[0-3]):([0-5]\d)$/;

/**
 * Minutes past midnight for a clock time, or `null` when the text is not one.
 *
 * @param {unknown} value
 * @returns {number | null}
 */
export function clockMinutes(value) {
  const match = CLOCK_TIME.exec(String(value ?? "").trim());
  if (!match) return null;
  return Number(match[1]) * 60 + Number(match[2]);
}

/**
 * One daily window — bedtime, Focus — as the editor posts it.
 *
 * A window is two clock times the phone compares against its own clock, and the pair that
 * matters is the one that looks wrong: `start > end` is **not** an error. 21:00 to 07:00
 * is one night, and it is the normal bedtime; refusing it would make the overnight case —
 * the only case a bedtime exists for — unsettable. What cannot mean anything is
 * `start === end`: zero minutes, or a whole day, and the phone has to pick one, so the
 * window is dropped there and the parent is told beside the field.
 *
 * Both blank is "no window", which is how one is removed and is not a problem. One blank
 * is a half-typed window: it is kept out of the policy (a start with no end is not a
 * window) and named here rather than silently discarded.
 *
 * @param {{get?: (name: string) => unknown} | null | undefined} form
 * @param {{startField: string, endField: string, label: string}} [window]
 * @returns {{window: {start: string, end: string} | null, problems: {field: string, message: string}[]}}
 */
export function readDailyWindow(form, window = BEDTIME_WINDOW) {
  const start = clockField(form, window.startField);
  const end = clockField(form, window.endField);
  /** @type {{field: string, message: string}[]} */
  const problems = [];

  if (start.text === "" && end.text === "") return { window: null, problems };
  if (start.text === "") {
    problems.push({ field: window.startField, message: `${window.label} needs a start time, like 21:00` });
  } else if (start.minutes === null) {
    problems.push({ field: window.startField, message: `${window.label} start must be a clock time, like 21:00` });
  }
  if (end.text === "") {
    problems.push({ field: window.endField, message: `${window.label} needs an end time, like 07:00` });
  } else if (end.minutes === null) {
    problems.push({ field: window.endField, message: `${window.label} end must be a clock time, like 07:00` });
  }
  if (problems.length > 0) return { window: null, problems };

  if (start.minutes === end.minutes) {
    return {
      window: null,
      problems: [{ field: window.endField, message: `${window.label} must end at a different time than it starts` }],
    };
  }

  return { window: { start: start.text, end: end.text }, problems };
}

/**
 * How long a window lasts, in minutes, counting a wrap past midnight as one night.
 *
 * `null` when either time is missing or unreadable, or when the two are equal — there is
 * no honest length to report for a window that is either nothing or everything.
 *
 * @param {{start?: unknown, end?: unknown} | null | undefined} window
 * @returns {number | null}
 */
export function dailyWindowMinutes(window) {
  const start = clockMinutes(window?.start);
  const end = clockMinutes(window?.end);
  if (start === null || end === null || start === end) return null;
  return (end - start + DAY_MINUTES) % DAY_MINUTES;
}

/**
 * Whether a window passes midnight on its way to its end.
 *
 * @param {{start?: unknown, end?: unknown} | null | undefined} window
 * @returns {boolean}
 */
export function dailyWindowCrossesMidnight(window) {
  const start = clockMinutes(window?.start);
  const end = clockMinutes(window?.end);
  return start !== null && end !== null && start > end;
}

/**
 * One clock field as text and as minutes, keeping blank and malformed apart: a blank
 * field is "she did not set this" and a malformed one is "she typed something that is not
 * a time", and the two want different sentences.
 *
 * @param {{get?: (name: string) => unknown} | null | undefined} form
 * @param {string} name
 * @returns {{text: string, minutes: number | null}}
 */
function clockField(form, name) {
  const value = typeof form?.get === "function" ? form.get(name) : null;
  const text = value === null || value === undefined ? "" : String(value).trim();
  return { text, minutes: text === "" ? null : clockMinutes(text) };
}

/** @param {any} body */
export function policyEditorDefaults(body = {}) {
  const capture = body?.rules?.capture ?? {};
  return {
    required: Array.isArray(body?.rules?.collection?.required) ? [...body.rules.collection.required] : [],
    capture: {
      ...DEFAULT_CAPTURE,
      ...capture,
      location_providers: Array.isArray(capture.location_providers)
        ? [...capture.location_providers]
        : [...DEFAULT_CAPTURE.location_providers],
    },
  };
}

/** @param {any} body @param {any} form */
export function policyFromEditorFields(body = {}, form) {
  const defaults = policyEditorDefaults(body);
  const required = form.getAll("require_category").map(categoryFromEditorValue).filter(Boolean);
  const capture = { ...defaults.capture };

  const captureFields = [
    ["capture_screen_text", "screen_text_seconds"],
    ["capture_app_open", "app_open_seconds"],
    ["capture_usage_reseed", "usage_reseed_seconds"],
    ["capture_sync", "sync_minutes"],
  ];
  for (const [field, key] of captureFields) {
    const value = form.get(field);
    if (value !== null && value !== undefined && String(value).trim() !== "") capture[key] = Number(value);
  }
  const locationMinutes = form.get("capture_location_minutes");
  if (locationMinutes !== null && locationMinutes !== undefined && String(locationMinutes).trim() !== "") {
    capture.location_seconds = Math.round(Number(locationMinutes) * 60);
  }
  const providers = form.getAll("location_provider").map((value) => String(value).trim()).filter(Boolean);
  if (providers.length > 0) capture.location_providers = providers;

  return {
    ...body,
    rules: {
      ...(body?.rules ?? {}),
      collection: { ...(body?.rules?.collection ?? {}), required },
      capture,
    },
  };
}

/** @param {any} body @param {any} form @param {boolean} editsCollection */
export function editorRequiredCategories(form, body, editsCollection) {
  if (!editsCollection) return policyEditorDefaults(body).required;
  return form.getAll("require_category").map(categoryFromEditorValue).filter(Boolean);
}

// ---------------------------------------------------------------------------
// A daily budget, as a preset rather than a number
// ---------------------------------------------------------------------------
//
// The limits page used to ask for one number per app in a box that said "60", which
// meant every parent had to know that 0 closes the app for the day and that 1440 is a
// day. The five answers a parent actually gives — a quarter of an hour, half an hour,
// an hour, no limit, closed — are presets, and the sixth (`exact`) keeps the number box
// for the parent who wants forty-five minutes.
//
// The values are the words the form posts; the minutes are what the policy stores. Both
// live here so the page that renders the chips, the route that reads a publish and the
// tests cannot spell "unlimited" three ways.

/**
 * The daily-budget answers, in the order they are offered.
 *
 * `minutes: null` is "no limit" — it is not 1440 minutes, which is a limit that happens
 * to be a whole day and which would be counted, enforced and reported as one.
 *
 * @type {ReadonlyArray<{value: string, minutes: number | null, label: string}>}
 */
export const APP_BUDGET_PRESETS = Object.freeze([
  { value: "15", minutes: 15, label: "15m" },
  { value: "30", minutes: 30, label: "30m" },
  { value: "60", minutes: 60, label: "1h" },
  { value: "unlimited", minutes: null, label: "Unlimited" },
  { value: "blocked", minutes: 0, label: "Blocked" },
]);

/** The value that reveals the number box. @type {string} */
export const APP_BUDGET_EXACT = "exact";

/** One day, the most minutes a budget can name. */
const MAX_BUDGET_MINUTES = 24 * 60;

/**
 * Which chip a stored budget is shown as.
 *
 * `null`/`undefined` is "no rule for this app", which is Unlimited rather than a default
 * number: a row that showed 1h selected for an app with no limit would be a page that
 * disagrees with the policy it is editing. A budget that is not one of the presets is
 * Exact, which is where the number box takes over.
 *
 * @param {unknown} minutes
 * @returns {string}
 */
export function appBudgetPreset(minutes) {
  if (minutes === null || minutes === undefined || minutes === "") return "unlimited";
  const value = Number(minutes);
  if (!Number.isFinite(value)) return "unlimited";
  const preset = APP_BUDGET_PRESETS.find((item) => item.minutes === value);
  return preset ? preset.value : APP_BUDGET_EXACT;
}

/**
 * The minutes one app row asks for.
 *
 * Three shapes arrive here and all three have to keep working: the preset an editor
 * posts (`15`…`blocked`), the `exact` value beside its number box, and the plain number
 * an older bookmarked form — or a harness posting fields directly — still sends. A
 * value that is none of those is `invalid`, and the caller names the app in the
 * sentence rather than this function guessing which package it is looking at.
 *
 * @param {{get?: (name: string) => unknown} | null | undefined} form
 * @param {string} key the package's form-safe key (`minutes_<key>`)
 * @returns {{limit: "minutes" | "unlimited" | "invalid", minutes: number}}
 */
export function readAppBudget(form, key) {
  const raw = String(form?.get?.(`minutes_${key}`) ?? "").trim();

  if (raw === "unlimited") return { limit: "unlimited", minutes: 0 };
  if (raw === "blocked") return { limit: "minutes", minutes: 0 };

  if (raw === APP_BUDGET_EXACT) {
    const typed = String(form?.get?.(`minutes_exact_${key}`) ?? "").trim();
    const value = Number(typed);
    if (typed === "" || !Number.isFinite(value) || value < 0 || value > MAX_BUDGET_MINUTES) {
      return { limit: "invalid", minutes: 0 };
    }
    return { limit: "minutes", minutes: Math.round(value) };
  }

  const value = Number(raw);
  if (raw === "" || !Number.isFinite(value) || value < 0 || value > MAX_BUDGET_MINUTES) {
    return { limit: "invalid", minutes: 0 };
  }
  return { limit: "minutes", minutes: Math.round(value) };
}

/**
 * The body a parent's "Approve" press publishes.
 *
 * Answering a quarantined app is not a limit: the package joins
 * `device_owner.quarantine.approved`, and the phone releases the app when this revision is
 * applied. The rule is additive and idempotent — approving an app that is already on the
 * list republishes the same list rather than appending a second copy — and a phone whose
 * policy carries no managed-device block has nothing to approve at all, which is a refusal
 * rather than a document to invent.
 *
 * The caller still has to check the package against the inventory it drew the button from;
 * this decides only what the new body is.
 *
 * @param {any} body the current (drafted) policy body
 * @param {string} packageName the package the button carried
 * @returns {{ok: true, body: any} | {ok: false, reason: "missing_package" | "no_managed_block"}}
 */
export function withApprovedPackage(body, packageName) {
  const approvedPackage = String(packageName ?? "").trim();
  if (approvedPackage === "") return { ok: false, reason: "missing_package" };
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return { ok: false, reason: "no_managed_block" };
  }
  const owner =
    body.device_owner && typeof body.device_owner === "object" && !Array.isArray(body.device_owner)
      ? { ...body.device_owner }
      : null;
  if (!owner) return { ok: false, reason: "no_managed_block" };

  const quarantineBlock = owner.quarantine && typeof owner.quarantine === "object" ? { ...owner.quarantine } : {};
  const approved = Array.isArray(quarantineBlock.approved) ? [...quarantineBlock.approved] : [];
  if (!approved.includes(approvedPackage)) approved.push(approvedPackage);
  return {
    ok: true,
    body: { ...body, device_owner: { ...owner, quarantine: { ...quarantineBlock, approved } } },
  };
}

// ---------------------------------------------------------------------------
// Weekday-weekend routines, overall daily cap, and shared app category limits
// ---------------------------------------------------------------------------

/** Safety ceilings matching Supabase `policy_schedule_span_issues` and §5.2 of the threat model. */
export const BEDTIME_MAX_HOURS = 14;
export const FOCUS_MAX_HOURS = 10;

/** Canonical day-group and individual day keys for `rules.schedules`. */
export const SCHEDULE_DAY_KEYS = Object.freeze([
  "weekdays",
  "weekends",
  "mon",
  "tue",
  "wed",
  "thu",
  "fri",
  "sat",
  "sun",
]);

/** Individual days of the week with short labels. */
export const SCHEDULE_WEEKDAYS_INDIVIDUAL = Object.freeze([
  { key: "mon", label: "Monday" },
  { key: "tue", label: "Tuesday" },
  { key: "wed", label: "Wednesday" },
  { key: "thu", label: "Thursday" },
  { key: "fri", label: "Friday" },
  { key: "sat", label: "Saturday" },
  { key: "sun", label: "Sunday" },
]);

/**
 * Shared app category pools supported on standard and managed Android phones.
 * Category values match Android `ApplicationInfo.category` canonical strings.
 */
export const APP_CATEGORY_LIMITS = Object.freeze([
  { key: "games", label: "Games" },
  { key: "social", label: "Social" },
  { key: "video", label: "Video" },
  { key: "audio", label: "Audio & Music" },
  { key: "image", label: "Photos & Images" },
  { key: "news", label: "News" },
  { key: "maps", label: "Maps" },
  { key: "productivity", label: "Productivity" },
  { key: "other", label: "Other apps" },
]);

const VALID_APP_CATEGORIES = new Set(APP_CATEGORY_LIMITS.map((item) => item.key));

/**
 * Whether two valid `{start, end}` windows overlap within a 24-hour day.
 * Overnight windows (`start > end`) are split into `[start, 1440)` and `[0, end)`.
 *
 * @param {{start: string, end: string}} a
 * @param {{start: string, end: string}} b
 * @returns {boolean}
 */
export function windowsOverlap(a, b) {
  const s1 = clockMinutes(a?.start);
  const e1 = clockMinutes(a?.end);
  const s2 = clockMinutes(b?.start);
  const e2 = clockMinutes(b?.end);
  if (s1 === null || e1 === null || s2 === null || e2 === null || s1 === e1 || s2 === e2) {
    return false;
  }
  const segs1 = s1 < e1 ? [[s1, e1]] : [[s1, DAY_MINUTES], [0, e1]];
  const segs2 = s2 < e2 ? [[s2, e2]] : [[s2, DAY_MINUTES], [0, e2]];
  for (const [aStart, aEnd] of segs1) {
    for (const [bStart, bEnd] of segs2) {
      if (aStart < bEnd && bStart < aEnd) return true;
    }
  }
  return false;
}

/**
 * Extract the overall daily screen-time cap in minutes, or `null` when unset.
 *
 * @param {any} body
 * @returns {number | null}
 */
export function dailyCapMinutes(body = {}) {
  const seconds = body?.rules?.daily_cap_seconds;
  if (seconds === null || seconds === undefined) return null;
  const num = Number(seconds);
  if (!Number.isFinite(num) || num < 0 || num > MAX_BUDGET_MINUTES * 60) return null;
  return Math.round(num / 60);
}

/**
 * Map of `category -> daily_budget_minutes` from `rules.categories`.
 *
 * @param {any} body
 * @returns {Map<string, number>}
 */
export function categoryBudgetsMap(body = {}) {
  /** @type {Map<string, number>} */
  const map = new Map();
  const list = body?.rules?.categories;
  if (!Array.isArray(list)) return map;
  for (const entry of list) {
    const category = String(entry?.category ?? "").trim();
    const seconds = Number(entry?.daily_budget_seconds);
    if (VALID_APP_CATEGORIES.has(category) && Number.isFinite(seconds) && seconds >= 0 && seconds <= MAX_BUDGET_MINUTES * 60) {
      map.set(category, Math.round(seconds / 60));
    }
  }
  return map;
}

/**
 * Normalize a day-keyed schedule block from `rules.schedules`, with optional legacy single-window fallback.
 *
 * @param {any} scheduleBlock
 * @param {{start?: string, end?: string} | null | undefined} legacyWindow
 * @returns {Record<string, {start: string, end: string}[]>}
 */
function normalizeWeeklySchedule(scheduleBlock, legacyWindow) {
  /** @type {Record<string, {start: string, end: string}[]>} */
  const out = Object.fromEntries(SCHEDULE_DAY_KEYS.map((key) => [key, []]));
  let hasAny = false;
  if (scheduleBlock && typeof scheduleBlock === "object" && !Array.isArray(scheduleBlock)) {
    for (const dayKey of SCHEDULE_DAY_KEYS) {
      const list = scheduleBlock[dayKey];
      if (Array.isArray(list)) {
        const clean = list
          .filter((w) => w && typeof w.start === "string" && typeof w.end === "string" && w.start && w.end)
          .map((w) => ({ start: w.start, end: w.end }));
        out[dayKey] = clean;
        if (clean.length > 0) hasAny = true;
      }
    }
  }
  if (!hasAny && legacyWindow && typeof legacyWindow.start === "string" && typeof legacyWindow.end === "string" && legacyWindow.start && legacyWindow.end) {
    const win = { start: legacyWindow.start, end: legacyWindow.end };
    out.weekdays = [win];
    out.weekends = [win];
  }
  return out;
}

/**
 * Defaults for the Limits page's Schedules and Routines section, reading `rules.schedules`
 * first and falling back to legacy `device_owner.bedtime` and `device_owner.focus_lock_task.schedule`.
 *
 * @param {any} body
 */
export function schedulesPolicyDefaults(body = {}) {
  const schedules = body?.rules?.schedules && typeof body.rules.schedules === "object" ? body.rules.schedules : {};
  const owner = body?.device_owner && typeof body.device_owner === "object"
    ? body.device_owner
    : body?.rules?.device_owner && typeof body.rules.device_owner === "object"
      ? body.rules.device_owner
      : null;
  const legacyBedtime = owner?.bedtime ?? null;
  const legacyFocusObj = owner?.focus_lock_task && typeof owner.focus_lock_task === "object" ? owner.focus_lock_task : null;
  const legacyFocusWindow = legacyFocusObj?.schedule ?? null;

  const bedtime = normalizeWeeklySchedule(schedules.bedtime, legacyBedtime);
  const focusList = Array.isArray(schedules.focus) ? schedules.focus : [];
  const primaryFocus = focusList[0] ?? null;
  const focusName = typeof primaryFocus?.name === "string" && primaryFocus.name.trim()
    ? primaryFocus.name.trim()
    : "School";
  const focusEnabled = primaryFocus ? primaryFocus.enabled !== false : Boolean(legacyFocusWindow);
  const focusAllowPackages = Array.isArray(primaryFocus?.allow_packages)
    ? [...primaryFocus.allow_packages]
    : Array.isArray(legacyFocusObj?.packages)
      ? [...legacyFocusObj.packages]
      : Array.isArray(legacyFocusObj?.allow_packages)
        ? [...legacyFocusObj.allow_packages]
        : [];
  const focusWindows = normalizeWeeklySchedule(primaryFocus, legacyFocusWindow);

  return {
    bedtime,
    focus: {
      name: focusName,
      enabled: focusEnabled,
      allow_packages: focusAllowPackages,
      windows: focusWindows,
      extraRoutines: focusList.slice(1),
    },
  };
}

/**
 * Read the overall daily cap from the Limits form.
 * Blank means "no overall cap" (`null`).
 *
 * @param {{get?: (name: string) => unknown, has?: (name: string) => boolean} | null | undefined} form
 * @returns {{present: boolean, seconds: number | null, problem: {field: string, message: string} | null}}
 */
export function readDailyCapFromForm(form) {
  if (!form || typeof form.has !== "function" || !form.has("daily_cap_minutes")) {
    return { present: false, seconds: null, problem: null };
  }
  const raw = String(form.get("daily_cap_minutes") ?? "").trim();
  if (raw === "") return { present: true, seconds: null, problem: null };
  const minutes = Number(raw);
  if (!Number.isFinite(minutes) || !Number.isInteger(minutes) || minutes < 0 || minutes > MAX_BUDGET_MINUTES) {
    return {
      present: true,
      seconds: null,
      problem: {
        field: "daily_cap_minutes",
        message: "Overall daily cap must be a whole number of minutes between 0 and 1440",
      },
    };
  }
  return { present: true, seconds: minutes * 60, problem: null };
}

/**
 * Read shared app category budgets from the Limits form.
 *
 * @param {{get?: (name: string) => unknown, has?: (name: string) => boolean} | null | undefined} form
 * @returns {{present: boolean, categories: {category: string, daily_budget_seconds: number}[], problems: {field: string, message: string}[]}}
 */
export function readCategoryBudgetsFromForm(form) {
  if (!form || typeof form.has !== "function") {
    return { present: false, categories: [], problems: [] };
  }
  const present = APP_CATEGORY_LIMITS.some((cat) => form.has(`category_minutes_${cat.key}`));
  if (!present) return { present: false, categories: [], problems: [] };

  /** @type {{category: string, daily_budget_seconds: number}[]} */
  const categories = [];
  /** @type {{field: string, message: string}[]} */
  const problems = [];

  for (const cat of APP_CATEGORY_LIMITS) {
    const field = `category_minutes_${cat.key}`;
    if (!form.has(field)) continue;
    const raw = String(form.get(field) ?? "").trim();
    if (raw === "") continue;
    const minutes = Number(raw);
    if (!Number.isFinite(minutes) || !Number.isInteger(minutes) || minutes < 0 || minutes > MAX_BUDGET_MINUTES) {
      problems.push({
        field,
        message: `${cat.label} limit must be a whole number of minutes between 0 and 1440`,
      });
      continue;
    }
    categories.push({ category: cat.key, daily_budget_seconds: minutes * 60 });
  }

  return { present: true, categories, problems };
}

/**
 * Read a pair of optional windows (slot 0 and optional slot 1) for one day key of a routine.
 *
 * @param {any} form
 * @param {string} prefix
 * @param {string} label
 * @param {number} maxHours
 * @returns {{windows: {start: string, end: string}[], problems: {field: string, message: string}[]}}
 */
function readDayWindows(form, prefix, label, maxHours) {
  /** @type {{start: string, end: string}[]} */
  const windows = [];
  /** @type {{field: string, message: string}[]} */
  const problems = [];

  for (let slot = 0; slot < 2; slot += 1) {
    const suffix = slot === 0 ? "" : `_${slot + 1}`;
    const startField = `${prefix}_start${suffix}`;
    const endField = `${prefix}_end${suffix}`;
    if (!form.has(startField) && !form.has(endField)) continue;
    const result = readDailyWindow(form, { startField, endField, label });
    problems.push(...result.problems);
    if (result.window) {
      const mins = dailyWindowMinutes(result.window);
      if (mins !== null && mins > maxHours * 60) {
        problems.push({
          field: endField,
          message: `${label} cannot be longer than ${maxHours} hours`,
        });
      } else {
        windows.push(result.window);
      }
    }
  }

  if (windows.length > 1) {
    for (let i = 0; i < windows.length - 1; i += 1) {
      for (let j = i + 1; j < windows.length; j += 1) {
        if (windowsOverlap(windows[i], windows[j])) {
          problems.push({
            field: `${prefix}_start_${j + 1}`,
            message: `${label} windows must not overlap`,
          });
        }
      }
    }
  }

  return { windows, problems };
}

/**
 * Read weekday-weekend and per-day Bedtime and Focus routines from the Limits form.
 *
 * @param {any} form
 * @param {any} existingBody
 * @returns {{present: boolean, schedules: any, problems: {field: string, message: string}[]}}
 */
export function readSchedulesFromForm(form, existingBody = {}) {
  if (!form || typeof form.has !== "function") {
    return { present: false, schedules: undefined, problems: [] };
  }
  const present = form.has("schedule_editor")
    || SCHEDULE_DAY_KEYS.some((day) => form.has(`schedule_bedtime_${day}_start`) || form.has(`schedule_focus_${day}_start`));
  if (!present) {
    return { present: false, schedules: existingBody?.rules?.schedules, problems: [] };
  }

  /** @type {{field: string, message: string}[]} */
  const problems = [];
  /** @type {Record<string, {start: string, end: string}[]>} */
  const bedtime = {};
  for (const dayKey of SCHEDULE_DAY_KEYS) {
    const label = dayKey === "weekdays"
      ? "Weekday bedtime"
      : dayKey === "weekends"
        ? "Weekend bedtime"
        : `Bedtime (${dayKey.toUpperCase()})`;
    const res = readDayWindows(form, `schedule_bedtime_${dayKey}`, label, BEDTIME_MAX_HOURS);
    problems.push(...res.problems);
    if (res.windows.length > 0) bedtime[dayKey] = res.windows;
  }

  /** @type {Record<string, {start: string, end: string}[]>} */
  const focusDays = {};
  let hasFocusWindows = false;
  for (const dayKey of SCHEDULE_DAY_KEYS) {
    const label = dayKey === "weekdays"
      ? "Weekday focus"
      : dayKey === "weekends"
        ? "Weekend focus"
        : `Focus (${dayKey.toUpperCase()})`;
    const res = readDayWindows(form, `schedule_focus_${dayKey}`, label, FOCUS_MAX_HOURS);
    problems.push(...res.problems);
    if (res.windows.length > 0) {
      focusDays[dayKey] = res.windows;
      hasFocusWindows = true;
    }
  }

  const defaults = schedulesPolicyDefaults(existingBody);
  const rawFocusName = String(form.get("schedule_focus_name") ?? "").trim();
  const focusName = rawFocusName || "School";
  if (rawFocusName.length > 48) {
    problems.push({
      field: "schedule_focus_name",
      message: "Focus routine name must be 48 characters or fewer",
    });
  }

  const focusRoutines = [];
  if (hasFocusWindows) {
    focusRoutines.push({
      name: focusName.slice(0, 48),
      enabled: true,
      ...(defaults.focus.allow_packages.length > 0 ? { allow_packages: defaults.focus.allow_packages } : {}),
      ...focusDays,
    });
  }
  if (defaults.focus.extraRoutines.length > 0) {
    focusRoutines.push(...defaults.focus.extraRoutines);
  }

  /** @type {Record<string, any>} */
  const schedules = {};
  if (Object.keys(bedtime).length > 0) schedules.bedtime = bedtime;
  if (focusRoutines.length > 0) schedules.focus = focusRoutines;

  return {
    present: true,
    schedules: Object.keys(schedules).length > 0 ? schedules : null,
    problems,
  };
}

/**
 * Apply Limits-page daily cap, category budgets, and schedules to a policy body
 * without requiring Device Owner mode.
 *
 * @param {any} body
 * @param {any} form
 * @returns {{body: any, problems: {field: string, message: string}[]}}
 */
export function limitsPolicyFromEditorFields(body = {}, form) {
  const nextRules = { ...(body?.rules ?? {}) };
  /** @type {{field: string, message: string}[]} */
  const problems = [];

  const cap = readDailyCapFromForm(form);
  if (cap.problem) problems.push(cap.problem);
  if (cap.present) {
    if (cap.seconds === null) delete nextRules.daily_cap_seconds;
    else nextRules.daily_cap_seconds = cap.seconds;
  }

  const cats = readCategoryBudgetsFromForm(form);
  problems.push(...cats.problems);
  if (cats.present) {
    if (cats.categories.length === 0) delete nextRules.categories;
    else nextRules.categories = cats.categories;
  }

  const sched = readSchedulesFromForm(form, body);
  problems.push(...sched.problems);
  if (sched.present) {
    if (sched.schedules === null) delete nextRules.schedules;
    else nextRules.schedules = sched.schedules;
  }

  return {
    body: {
      ...body,
      rules: nextRules,
    },
    problems,
  };
}
