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
  const hasFocusPackageFields = form.has("device_owner_focus_packages");
  const hasFocusWindowFields =
    form.has("device_owner_focus_start") || form.has("device_owner_focus_end");
  const hasBedtimeWindowFields =
    form.has("device_owner_bedtime_start") || form.has("device_owner_bedtime_end");
  const existingFocus =
    existingOwner?.focus_lock_task && typeof existingOwner.focus_lock_task === "object"
      ? existingOwner.focus_lock_task
      : {};
  const rulesFocus =
    body?.rules?.focus && typeof body.rules.focus === "object" && !Array.isArray(body.rules.focus)
      ? body.rules.focus
      : null;
  const focusPackages = hasFocusPackageFields
    ? lines(form.get("device_owner_focus_packages"))
    : Array.isArray(existingFocus.packages)
      ? [...existingFocus.packages]
      : Array.isArray(existingFocus.allow_packages)
        ? [...existingFocus.allow_packages]
        : Array.isArray(rulesFocus?.packages)
          ? [...rulesFocus.packages]
          : [];
  const focusSchedule = hasFocusWindowFields
    ? { start: get("device_owner_focus_start"), end: get("device_owner_focus_end") }
    : existingFocus.schedule ?? rulesFocus?.schedule ?? null;
  const bedtimeValue = hasBedtimeWindowFields
    ? { start: get("device_owner_bedtime_start"), end: get("device_owner_bedtime_end") }
    : existingOwner?.bedtime ?? (body?.rules?.bedtime && typeof body.rules.bedtime === "object" ? body.rules.bedtime : null);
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
      packages: focusPackages,
      ...(focusSchedule ? { schedule: focusSchedule } : {}),
    },
    ...(bedtimeValue ? { bedtime: bedtimeValue } : {}),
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
  if (
    hasFocusWindowFields &&
    managed.focus_lock_task.schedule &&
    (!managed.focus_lock_task.schedule.start || !managed.focus_lock_task.schedule.end)
  ) {
    delete managed.focus_lock_task.schedule;
  }
  if (hasBedtimeWindowFields && managed.bedtime && (!managed.bedtime.start || !managed.bedtime.end)) {
    delete managed.bedtime;
  }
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

export const BEDTIME_WEEKDAYS_WINDOW = Object.freeze({
  startField: "bedtime_weekdays_start",
  endField: "bedtime_weekdays_end",
  label: "Weekday bedtime",
});

export const BEDTIME_WEEKENDS_WINDOW = Object.freeze({
  startField: "bedtime_weekends_start",
  endField: "bedtime_weekends_end",
  label: "Weekend bedtime",
});

export const FOCUS_WEEKDAYS_WINDOW = Object.freeze({
  startField: "focus_weekdays_start",
  endField: "focus_weekdays_end",
  label: "Weekday focus",
});

export const FOCUS_WEEKENDS_WINDOW = Object.freeze({
  startField: "focus_weekends_start",
  endField: "focus_weekends_end",
  label: "Weekend focus",
});

const MAX_BEDTIME_HOURS = 14;
const MAX_FOCUS_HOURS = 10;
const PACKAGE_NAME_RE = /^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$/;

/**
 * Unpack a stored daily window (legacy `{start, end}` or split `{weekdays, weekends}`) into
 * the weekday and weekend clock pairs the Limits schedule form renders.
 *
 * @param {any} raw
 * @returns {{weekdays_start: string, weekdays_end: string, weekends_start: string, weekends_end: string}}
 */
function unpackSplitWindow(raw) {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) {
    return { weekdays_start: "", weekdays_end: "", weekends_start: "", weekends_end: "" };
  }
  const hasWeekdays = raw.weekdays && typeof raw.weekdays === "object";
  const hasWeekends = raw.weekends && typeof raw.weekends === "object";
  const defaultStart = typeof raw.start === "string" ? raw.start : "";
  const defaultEnd = typeof raw.end === "string" ? raw.end : "";
  const weekdaysStart = hasWeekdays
    ? typeof raw.weekdays.start === "string" ? raw.weekdays.start : ""
    : defaultStart;
  const weekdaysEnd = hasWeekdays
    ? typeof raw.weekdays.end === "string" ? raw.weekdays.end : ""
    : defaultEnd;
  const weekendsStart = hasWeekends
    ? typeof raw.weekends.start === "string" ? raw.weekends.start : ""
    : defaultStart;
  const weekendsEnd = hasWeekends
    ? typeof raw.weekends.end === "string" ? raw.weekends.end : ""
    : defaultEnd;
  return {
    weekdays_start: weekdaysStart,
    weekdays_end: weekdaysEnd,
    weekends_start: weekendsStart,
    weekends_end: weekendsEnd,
  };
}

/**
 * Build the compact policy window object from optional weekday and weekend windows.
 * Identical weekday and weekend windows collapse to a single `{ start, end }` object so
 * older Android builds continue reading them without change.
 *
 * @param {{start: string, end: string} | null} weekdays
 * @param {{start: string, end: string} | null} weekends
 * @returns {{start: string, end: string} | {weekdays?: {start: string, end: string}, weekends?: {start: string, end: string}} | null}
 */
export function buildSplitWindow(weekdays, weekends) {
  if (!weekdays && !weekends) return null;
  if (weekdays && weekends && weekdays.start === weekends.start && weekdays.end === weekends.end) {
    return { start: weekdays.start, end: weekdays.end };
  }
  return {
    ...(weekdays ? { weekdays } : {}),
    ...(weekends ? { weekends } : {}),
  };
}

/**
 * Read Bedtime and Focus defaults for the shared Limits schedule editor.
 * Prefers `rules.bedtime` and `rules.focus`, falling back to `device_owner` (and top-level
 * `bedtime` for legacy unmanaged policies).
 *
 * @param {any} body
 */
export function schedulePolicyDefaults(body = {}) {
  const owner =
    body?.device_owner && typeof body.device_owner === "object" && !Array.isArray(body.device_owner)
      ? body.device_owner
      : body?.rules?.device_owner && typeof body.rules.device_owner === "object" && !Array.isArray(body.rules.device_owner)
        ? body.rules.device_owner
        : null;
  const rules = body?.rules && typeof body.rules === "object" && !Array.isArray(body.rules) ? body.rules : {};
  const bedtimeSource = Object.prototype.hasOwnProperty.call(rules, "bedtime")
    ? rules.bedtime
    : owner && Object.prototype.hasOwnProperty.call(owner, "bedtime")
      ? owner.bedtime
      : body?.bedtime ?? null;
  const ownerFocus =
    owner?.focus_lock_task && typeof owner.focus_lock_task === "object" ? owner.focus_lock_task : null;
  const rulesFocus =
    rules.focus && typeof rules.focus === "object" && !Array.isArray(rules.focus) ? rules.focus : null;
  const focusSource = rulesFocus ?? ownerFocus ?? {};
  const bedtime = unpackSplitWindow(bedtimeSource);
  const focusSchedule = unpackSplitWindow(focusSource.schedule);
  const focusEnabled = rulesFocus
    ? rulesFocus.enabled === true
    : owner?.focus_lock_task === true || ownerFocus?.enabled === true;
  const focusPackages = Array.isArray(focusSource.packages)
    ? [...focusSource.packages]
    : Array.isArray(focusSource.allow_packages)
      ? [...focusSource.allow_packages]
      : [];

  return {
    bedtime_weekdays_start: bedtime.weekdays_start,
    bedtime_weekdays_end: bedtime.weekdays_end,
    bedtime_weekends_start: bedtime.weekends_start,
    bedtime_weekends_end: bedtime.weekends_end,
    focus_enabled: focusEnabled,
    focus_packages: focusPackages,
    focus_weekdays_start: focusSchedule.weekdays_start,
    focus_weekdays_end: focusSchedule.weekdays_end,
    focus_weekends_start: focusSchedule.weekends_start,
    focus_weekends_end: focusSchedule.weekends_end,
  };
}

/**
 * Validate weekday/weekend Bedtime and Focus windows and Focus package names from a form.
 *
 * @param {{get?: (name: string) => unknown, has?: (name: string) => boolean} | null | undefined} form
 */
export function readScheduleWindows(form) {
  /** @type {{field: string, message: string}[]} */
  const problems = [];
  const checkSpan = (spec, result, maxHours) => {
    problems.push(...result.problems);
    if (result.window) {
      const minutes = dailyWindowMinutes(result.window);
      if (minutes !== null && minutes > maxHours * 60) {
        problems.push({
          field: spec.endField,
          message: `${spec.label} cannot be longer than ${maxHours} hours`,
        });
      }
    }
  };

  const bedtimeWeekdays = readDailyWindow(form, BEDTIME_WEEKDAYS_WINDOW);
  const bedtimeWeekends = readDailyWindow(form, BEDTIME_WEEKENDS_WINDOW);
  const focusWeekdays = readDailyWindow(form, FOCUS_WEEKDAYS_WINDOW);
  const focusWeekends = readDailyWindow(form, FOCUS_WEEKENDS_WINDOW);

  checkSpan(BEDTIME_WEEKDAYS_WINDOW, bedtimeWeekdays, MAX_BEDTIME_HOURS);
  checkSpan(BEDTIME_WEEKENDS_WINDOW, bedtimeWeekends, MAX_BEDTIME_HOURS);
  checkSpan(FOCUS_WEEKDAYS_WINDOW, focusWeekdays, MAX_FOCUS_HOURS);
  checkSpan(FOCUS_WEEKENDS_WINDOW, focusWeekends, MAX_FOCUS_HOURS);

  const focusPackages = lines(form?.get?.("focus_packages"));
  for (const pkg of focusPackages) {
    if (!PACKAGE_NAME_RE.test(pkg)) {
      problems.push({
        field: "focus_packages",
        message: `${pkg} is not a valid package name`,
      });
    }
  }

  return {
    bedtime: buildSplitWindow(bedtimeWeekdays.window, bedtimeWeekends.window),
    focusSchedule: buildSplitWindow(focusWeekdays.window, focusWeekends.window),
    focusPackages,
    problems,
  };
}

const SCHEDULE_FORM_FIELDS = [
  "edits_schedule",
  "bedtime_weekdays_start",
  "bedtime_weekdays_end",
  "bedtime_weekends_start",
  "bedtime_weekends_end",
  "focus_enabled",
  "focus_packages",
  "focus_weekdays_start",
  "focus_weekdays_end",
  "focus_weekends_start",
  "focus_weekends_end",
];

/**
 * Whether a posted form carries the Limits Schedule fieldset.
 *
 * @param {{has?: (name: string) => boolean} | null | undefined} form
 */
export function hasScheduleEditorFields(form) {
  return Boolean(form && typeof form.has === "function" && SCHEDULE_FORM_FIELDS.some((name) => form.has(name)));
}

/**
 * Apply the shared Schedule fieldset to `rules.bedtime` and `rules.focus`, mirroring into
 * `device_owner` when managed controls are active on the document.
 *
 * @param {any} body
 * @param {URLSearchParams|FormData} form
 */
export function schedulePolicyFromEditorFields(body = {}, form) {
  if (!hasScheduleEditorFields(form)) return { ...body };
  const read = readScheduleWindows(form);
  const focusEnabled = form.has("focus_enabled");
  const next = { ...body };
  const nextRules = { ...(body?.rules ?? {}) };

  if (read.bedtime) {
    nextRules.bedtime = read.bedtime;
  } else {
    delete nextRules.bedtime;
  }
  // Remove the legacy root-level bedtime default once the parent explicitly saves from the
  // schedule editor, so clearing bedtime actually turns it off on unmanaged phones.
  delete next.bedtime;

  if (focusEnabled || read.focusPackages.length > 0 || read.focusSchedule) {
    nextRules.focus = {
      enabled: focusEnabled,
      packages: read.focusPackages,
      ...(read.focusSchedule ? { schedule: read.focusSchedule } : {}),
    };
  } else {
    delete nextRules.focus;
  }

  next.rules = nextRules;

  // Mirror into `device_owner` when managed controls are active so Device Owner phones
  // and older clients reading `device_owner.bedtime` / `focus_lock_task` stay in sync.
  if (next.device_owner && typeof next.device_owner === "object" && !Array.isArray(next.device_owner)) {
    const owner = { ...next.device_owner };
    if (read.bedtime) {
      owner.bedtime = read.bedtime;
    } else {
      delete owner.bedtime;
    }
    const existingLockTask =
      owner.focus_lock_task && typeof owner.focus_lock_task === "object" ? owner.focus_lock_task : {};
    const lockTaskEnabled = focusEnabled
      ? owner.focus_lock_task === true || existingLockTask.enabled === true
      : false;
    owner.focus_lock_task = {
      enabled: lockTaskEnabled,
      packages: read.focusPackages,
      ...(read.focusSchedule ? { schedule: read.focusSchedule } : {}),
    };
    next.device_owner = owner;
  }

  return next;
}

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
