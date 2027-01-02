// @ts-check
// Family-scoped reads. Every one of these runs as the signed-in user, so RLS is
// the only thing deciding what comes back; the portal never filters for
// security, only for presentation.

import { packageDisplayLabel } from "./usage.js";

/** @param {any} client @param {string} deviceId @param {number} limit @param {number} offset */
export async function callLog(client, deviceId, limit = 25, offset = 0) {
  const { data, error } = await client.rpc("rpc_call_log_v1", {
    p_device: deviceId,
    p_limit: limit,
    p_offset: offset,
  });
  if (error) throw new Error(error.message);
  return data ?? { results: [], total: 0 };
}

/**
 * The file inventory for one device (KB-FS-01/KB-FS-03).
 *
 * `rpc_file_inventory_v1` is owner/parent-only and appends one `files`-category
 * READ_SENSITIVE_DATA entry per call, so this is the only reader the portal has for
 * file metadata: the `file_inventory` view behind it is granted to no API role.
 *
 * `client.rpc()` resolves `{data, error}` and never rejects, so the error is thrown
 * here rather than reported as an empty inventory — a page that showed "no files"
 * for a refusal or an outage would be lying.
 *
 * @param {any} client
 * @param {string} deviceId
 * @param {{path?: string | null, limit?: number, offset?: number}} [window]
 * @returns {Promise<any[]>}
 */
export async function fileInventory(client, deviceId, { path = null, limit = 50, offset = 0 } = {}) {
  const { data, error } = await client.rpc("rpc_file_inventory_v1", {
    p_device: deviceId,
    p_path: path,
    p_limit: limit,
    p_offset: offset,
  });
  if (error) throw error;
  const results = data?.results;
  return Array.isArray(results) ? results : [];
}

/** @param {any} client */
export async function listFamilies(client) {
  const { data, error } = await client
    .from("families")
    .select("id, name, created_at")
    .order("created_at", { ascending: true });
  if (error) throw new Error(error.message);
  return data ?? [];
}

/** @param {any} client @param {string} familyId */
export async function getFamily(client, familyId) {
  const { data, error } = await client
    .from("families")
    // `deletion_state` decides whether the page may look normal: a family being deleted
    // used to render exactly like an active one. Selecting only id and name made that
    // column invisible to every caller.
    .select("id, name, deletion_state")
    .eq("id", familyId)
    .maybeSingle();
  // The message alone ("No suitable key or wrong key type") names the symptom and not
  // the cause; the code and details identify the failing function or policy.
  if (error) throw new Error([error.code, error.message, error.details, error.hint].filter(Boolean).join(" | "));
  return data;
}

/** @param {any} client @param {string} familyId */
export async function listDevices(client, familyId) {
  const { data, error } = await client
    .from("devices")
    .select(
      // `timezone` is the phone's own IANA zone, written by ingest from its first report.
      // Every "today" on a page is that phone's today, so a projection without it made
      // the device page ask for the server's date instead of the child's.
      "id, nickname, nickname_set_by, model, platform, timezone, enrollment_state, policy_state, last_seen_at, last_policy_revision, app_version, created_at",
    )
    .eq("family_id", familyId)
    // A revoked device is one the family no longer has: listing it beside a live phone
    // reads as "still reporting". Its history stays in the diary.
    .neq("enrollment_state", "revoked")
    .order("created_at", { ascending: true });
  if (error) throw new Error(error.message);
  return data ?? [];
}

/** @param {any} client @param {string} deviceId */
export async function getDevice(client, deviceId) {
  const { data, error } = await client
    .from("devices")
    .select(
      // `timezone` belongs beside `os_version` and `info`: it is what the phone says
      // about itself, and it decides which day every usage figure on this page is filed
      // under. Without it the device page and the diary's "yesterday" ran on the
      // server's zone.
      "id, family_id, nickname, nickname_set_by, model, platform, timezone, enrollment_state, policy_state, last_seen_at, last_policy_revision, app_version, os_version, key_fingerprint, created_at, info, tombstone_kind, merged_into_device_id",
    )
    .eq("id", deviceId)
    .maybeSingle();
  if (error) throw new Error(error.message);
  return data;
}

/** @param {any} client @param {string} deviceId */
export async function getPolicy(client, deviceId) {
  const { data, error } = await client
    .from("policies")
    .select("id, current_revision, status, updated_at")
    .eq("device_id", deviceId)
    .maybeSingle();
  if (error) throw new Error(error.message);
  return data;
}

/** @param {any} client @param {string} deviceId */
export async function latestRevision(client, deviceId) {
  const { data, error } = await client
    .from("policy_revisions")
    .select("revision, body, body_sha256, signing_key_id, published_at")
    .eq("device_id", deviceId)
    .order("revision", { ascending: false })
    .limit(1)
    .maybeSingle();
  if (error) throw new Error(error.message);
  return data;
}

/** @param {any} client @param {string} deviceId @param {string} date */
/**
 * Usage with the basis it was measured on ("since pairing" or "today"). The number is
 * never shown bare: on the first day there is no honest "today".
 */
export async function deviceUsage(client, deviceId) {
  const { data, error } = await client.rpc("rpc_device_usage_v1", { p_device: deviceId });
  if (error) throw new Error(error.message);
  return data ?? { seconds: 0, basis: "today" };
}

export async function usageForDate(client, deviceId, date) {
  const { data, error } = await client
    .from("usage_buckets")
    .select("package_name, category, foreground_seconds, completeness")
    .eq("device_id", deviceId)
    .eq("local_date", date);
  if (error) throw new Error(error.message);
  return data ?? [];
}

/**
 * The most recent day this device reported usage for, or null.
 *
 * A phone that has not synced since midnight has nothing for "today"; showing an empty
 * table then is worse than showing yesterday's numbers with yesterday's date on them.
 */
export async function latestUsageDate(client, deviceId) {
  const { data, error } = await client
    .from("usage_buckets")
    .select("local_date")
    .eq("device_id", deviceId)
    .order("local_date", { ascending: false })
    .limit(1);
  if (error) throw new Error(error.message);
  return data?.[0]?.local_date ?? null;
}

/**
 * The device's latest verdict on a policy. The portal shows this because
 * "published" and "applied" are different facts, and a rejection is the only
 * signal a parent gets that the limit is not actually in force.
 *
 * @param {any} client @param {string} deviceId
 */
export async function latestAcknowledgement(client, deviceId) {
  const { data, error } = await client
    .from("policy_acknowledgements")
    .select("revision, result, reason_code, acknowledged_at")
    .eq("device_id", deviceId)
    .order("acknowledged_at", { ascending: false })
    .limit(1)
    .maybeSingle();
  if (error) throw new Error(error.message);
  return data;
}

/**
 * Asks waiting for an answer. This is a child's voice in the product: the block
 * screen told them to ask, so the parent has to be able to see the ask.
 *
 * @param {any} client @param {string} deviceId
 */
export async function pendingTimeRequests(client, deviceId) {
  const { data, error } = await client
    .from("time_requests")
    .select("id, package_name, minutes_requested, note, created_at")
    .eq("device_id", deviceId)
    .eq("state", "pending")
    .order("created_at", { ascending: true });
  if (error) throw new Error(error.message);
  return data ?? [];
}

/**
 * How many asks are waiting in this family, for the header badge.
 *
 * Counted across the whole family rather than per phone: the badge sits in the frame
 * every family page shares, and it has to answer "is a child waiting on me?" in one
 * number, not in one number per phone the parent would then add up. The rows carry
 * `family_id`, and the read policy on `time_requests` is `is_family_member(family_id)`,
 * so this is the same set of rows the per-device query returns — only wider.
 *
 * `head: true` asks PostgREST for the count without the rows: the badge needs a number,
 * not a list of asks it would then throw away.
 *
 * @param {any} client @param {string} familyId
 */
export async function pendingAsksCount(client, familyId) {
  const { count, error } = await client
    .from("time_requests")
    .select("id", { count: "exact", head: true })
    .eq("family_id", familyId)
    .eq("state", "pending");
  if (error) throw new Error(error.message);
  return count ?? 0;
}

/**
 * The phone's most recent statement about whether limits can be enforced at all.
 *
 * Reads the transition the watchdog writes, not the device's current setting: the point is
 * "it was switched off two hours ago", which a live flag cannot say.
 *
 * Through the narrow reader rather than the table: `device_events` has no SELECT grant for
 * an API role any more, and this one answers with two columns of device state — not diary
 * content — so it is neither audited nor shaped like a diary read.
 *
 * @param {any} client @param {string} deviceId
 */
export async function latestGuardEvent(client, deviceId) {
  const { data, error } = await client.rpc("rpc_latest_guard_event_v1", { p_device: deviceId });
  if (error) return null;
  return data ?? null;
}

/** @param {any} client @param {string} deviceId */
export async function recentCommands(client, deviceId) {
  const { data, error } = await client
    .from("commands")
    .select("id, kind, state, issued_at, expires_at, applied_at, rejection_code")
    .eq("device_id", deviceId)
    .order("issued_at", { ascending: false })
    .limit(15);
  if (error) throw new Error(error.message);
  return data ?? [];
}

/** @param {any} client @param {string} familyId */
export async function familyCommands(client, familyId) {
  const { data, error } = await client
    .from("commands")
    .select("id, device_id, kind, state, issued_at, expires_at, applied_at")
    .eq("family_id", familyId)
    .in("state", ["queued", "delivered"])
    .order("issued_at", { ascending: false })
    .limit(50);
  if (error) throw new Error(error.message);
  return data ?? [];
}

/** @param {any} client @param {string} deviceId @param {string[]} dates */
export async function usageTotalsByDate(client, deviceId, dates) {
  const { data, error } = await client
    .from("usage_buckets")
    .select("local_date, foreground_seconds")
    .eq("device_id", deviceId)
    .in("local_date", dates);
  if (error) throw new Error(error.message);

  /** @type {Record<string, number>} */
  const totals = {};
  for (const row of data ?? []) {
    totals[row.local_date] = (totals[row.local_date] ?? 0) + Number(row.foreground_seconds);
  }
  return totals;
}

/**
 * The type filter a diary read may be narrowed by, as the route resolved it — canonical
 * event names only, because the alias words were already answered by
 * `resolveEventType()` before any of this reaches the database. `hasSnapshot` narrows
 * SCREEN_TEXT to the events that still carry a live snapshot.
 *
 * @typedef {{types: string[], hasSnapshot?: boolean}|null} TypeFilterSpec
 */

/**
 * Notifications grouped by conversation: one entry per notification with its
 * latest content and how many times it changed.
 *
 * The diary is a Class D read and this is the only way to it. `rpc_read_diary_v1` appends
 * the READ_SENSITIVE_DATA entry and returns the rows in one transaction, so there is no
 * window in which a caller holds the diary without it being recorded — which is what the
 * old two-call shape (read here, log there) could not promise. A failure is thrown rather
 * than swallowed, and the route turns that into a 503 instead of an empty page.
 *
 * @param {any} client @param {string} deviceId @param {number} limit @param {TypeFilterSpec} [typeFilter]
 */
export async function readDiary(client, deviceId, limit = 100, typeFilter = null) {
  const { data, error } = await client.rpc("rpc_read_diary_v1", {
    p_device: deviceId,
    p_limit: limit,
    p_types: typeFilter?.types ?? null,
  });
  if (error) throw rpcFailure(error);
  return Array.isArray(data) ? data : [];
}

/**
 * Windowed/paginated diary reader (including archived records) via `rpc_read_diary_v2`.
 *
 * @param {any} client @param {string} deviceId @param {number} limit @param {TypeFilterSpec} [typeFilter] @param {{ from?: string | null, to?: string | null, offset?: number }} [opts]
 */
export async function readDiaryWindow(client, deviceId, limit = 100, typeFilter = null, opts = {}) {
  const { data, error } = await client.rpc("rpc_read_diary_v2", {
    p_device: deviceId,
    p_limit: limit,
    p_types: typeFilter?.types ?? null,
    p_from: opts?.from ?? null,
    p_to: opts?.to ?? null,
    p_offset: opts?.offset ?? 0,
  });
  if (error) throw rpcFailure(error);
  return Array.isArray(data) ? data : [];
}

/**
 * Read one consented structural screen snapshot for a device event.
 *
 * The RPC performs the family-role check and sensitive-read audit before returning the
 * snapshot. Do not turn an RPC refusal into an empty payload: the route must be able to
 * distinguish an unavailable snapshot from a successful empty response.
 *
 * @param {any} client
 * @param {string} deviceId
 * @param {string} eventId
 */
export async function readScreenSnapshot(client, deviceId, eventId) {
  const { data, error } = await client.rpc("rpc_read_screen_snapshot_v1", {
    p_device: deviceId,
    p_event: eventId,
  });
  if (error) {
    const failure = rpcFailure(error);
    failure.message = `rpc_read_screen_snapshot_v1 failed for device ${deviceId}, event ${eventId}: ${failure.message}`;
    throw failure;
  }
  return data;
}

/**
 * Download one private low-resolution WebP screenshot from Supabase Storage.
 *
 * @param {any} client
 * @param {string} screenshotPath
 * @returns {Promise<{bytes: Uint8Array, contentType: string} | null>}
 */
export async function downloadScreenScreenshot(client, screenshotPath) {
  if (!client?.storage?.from || typeof screenshotPath !== "string" || !screenshotPath) {
    return null;
  }
  const { data, error } = await client.storage.from("screen-screenshots").download(screenshotPath);
  if (error || !data) return null;
  const bytes = data instanceof Uint8Array
    ? data
    : typeof data.arrayBuffer === "function"
      ? new Uint8Array(await data.arrayBuffer())
      : null;
  if (!bytes || bytes.byteLength === 0) return null;
  return { bytes, contentType: "image/webp" };
}

/** The most recent position sample, or {available:false}. */
/** @param {any} client @param {string} deviceId */
/**
 * What the phone says it can actually collect. Distinct from the consent record: a
 * family can consent to location and the operating system can still be refusing it,
 * and that combination is the one that reads as a broken app.
 */
export async function deviceCapabilities(client, deviceId) {
  const { data, error } = await client
    .from("device_capabilities")
    // `payload` is selected because it is the only thing that makes the device_admin row
    // more than a state: it carries when the phone saw the admin switch off, and the
    // device page renders that. Every other capability has it NULL by constraint, so
    // selecting it adds nothing to the ordinary rows.
    .select("capability, state, checked_at, payload")
    .eq("device_id", deviceId);
  if (error) throw new Error(error.message);
  return data ?? [];
}

export async function latestLocation(client, deviceId) {
  const { data, error } = await client.rpc("rpc_latest_location_v1", { p_device: deviceId });
  if (error) return { available: false };
  return data ?? { available: false };
}

/**
 * Where each phone is relative to a home the parent declared. The server never infers
 * home — see `family_home` in the migration — so this only answers once a parent has
 * said where home is.
 */
export async function homeStatus(client, familyId) {
  const { data, error } = await client.rpc("rpc_home_status_v1", { p_family: familyId });
  if (error) return { home: null, devices: [] };
  return data ?? { home: null, devices: [] };
}

/** Declares home. The caller supplies the point; nothing here decides what home means. */
export async function setHome(client, familyId, { latitude, longitude, radiusM, fromLocationAt }) {
  const { data, error } = await client.rpc("rpc_set_home_v1", {
    p_family: familyId,
    p_latitude: latitude,
    p_longitude: longitude,
    p_radius_m: radiusM ?? 150,
    p_from_location_at: fromLocationAt ?? null,
  });
  return { data, error };
}

export async function clearHome(client, familyId) {
  const { data, error } = await client.rpc("rpc_clear_home_v1", { p_family: familyId });
  return { data, error };
}

/** Requests a short-lived, idempotent phone wake; no endpoint data is returned. */
/** @param {any} client @param {string} deviceId */
export async function requestManualSync(client, deviceId) {
  const { data, error } = await client.rpc("rpc_request_sync_v1", { p_device: deviceId });
  if (error) throw new Error(error.message);
  return data ?? {};
}

/**
 * Issue or re-display the one live recovery code for one existing device.
 *
 * Idempotent by contract: while an unconsumed, unrevoked code is live the RPC returns
 * that same code with its remaining TTL and `reused: true`, rather than minting a
 * second one. `replace` is the explicit supersede: it revokes the old code (audited)
 * and returns a new one. Neither branch creates, replaces or deletes a device row.
 *
 * @param {any} client @param {string} familyId @param {string} deviceId
 * @param {boolean} [replace]
 */
export async function createDeviceRecoveryCode(client, familyId, deviceId, replace = false) {
  const { data, error } = await client.rpc("rpc_create_device_recovery_code_v1", {
    p_family: familyId,
    p_device: deviceId,
    p_minutes: 15,
    p_replace: replace,
  });
  if (error) throw rpcFailure(error);
  return data ?? {};
}

/**
 * Retire every live recovery code for one device without issuing a new one.
 *
 * The parent's "stop that code" button: the code in someone's screenshot stops
 * working, and nothing is minted in its place. Same session rules as issuance.
 *
 * @param {any} client @param {string} familyId @param {string} deviceId @param {string} reason
 */
export async function revokeDeviceRecoveryCode(client, familyId, deviceId, reason = "parent-revoked") {
  const { data, error } = await client.rpc("rpc_revoke_device_recovery_code_v1", {
    p_family: familyId,
    p_device: deviceId,
    p_reason: reason,
  });
  if (error) throw rpcFailure(error);
  return data ?? {};
}

export async function createRestoreCode(client, familyId, deviceId) {
  const { data, error } = await client.rpc("rpc_create_restore_code_v1", {
    p_family: familyId,
    p_device: deviceId,
    p_minutes: 15,
  });
  if (error) throw new Error(error.message);
  return { code: data?.code ?? "", expiresAt: data?.expires_at ?? "" };
}

/**
 * Whether this phone has registered a break-glass seed, and when.
 *
 * The seed table itself grants nothing to a client, so this is the only way the device
 * page can know whether to offer the form. A failure is "not set up" rather than a page
 * that refuses to load: the section is an extra, not the page.
 * @param {any} client
 * @param {string} deviceId
 */
export async function breakglassStatus(client, deviceId) {
  const { data, error } = await client.rpc("rpc_breakglass_status_v1", { p_device: deviceId });
  if (error) return null;
  return data ?? null;
}

/**
 * One action-scoped code, derived server-side and audited before it is returned.
 *
 * @param {any} client
 * @param {string} deviceId
 * @param {string} scope
 */
export async function deriveBreakglassCode(client, deviceId, scope) {
  const { data, error } = await client.rpc("rpc_derive_breakglass_code_v1", {
    p_device: deviceId,
    p_scope: scope,
  });
  if (error) throw new Error([error.code, error.message, error.details].filter(Boolean).join(" | "));
  return {
    code: data?.code ?? "",
    scope: data?.scope ?? scope,
    digits: Number(data?.digits ?? 8),
    periodSeconds: Number(data?.period_seconds ?? 30),
    expiresAt: data?.expires_at ?? "",
  };
}

/** The installed-app list, for the policy checkboxes. */
/** @param {any} client @param {string} deviceId */
export async function deviceApps(client, deviceId) {
  const { data, error } = await client.rpc("rpc_device_apps_v1", { p_device: deviceId });
  if (error) return [];
  // R7-02: KNOWN_PACKAGES overrides a reported label, so the device's mutable inventory row
  // cannot rename an app in the diary filter or the policy page.
  return (Array.isArray(data) ? data : []).map((app) => ({
    ...app,
    label: packageDisplayLabel(app.package ?? app.package_name, app.label),
  }));
}

/** Apps opened, installed, or removed in the last N days. */
/** @param {any} client @param {string} deviceId @param {number} days */
export async function appDigest(client, deviceId, days = 7) {
  const { data, error } = await client.rpc("rpc_app_digest_v1", { p_device: deviceId, p_days: days });
  if (error) return [];
  return Array.isArray(data) ? data : [];
}

/** Retention and the capture block list for a device. */
/** @param {any} client @param {string} deviceId */
export async function capturePolicy(client, deviceId) {
  const { data, error } = await client.rpc("rpc_capture_policy_v1", { p_device: deviceId });
  if (error) return { retention_days: 7, snapshot_ttl_hours: 72, screenshot_ttl_hours: 72, blocked: [] };
  return {
    retention_days: data?.retention_days ?? 7,
    snapshot_ttl_hours: data?.snapshot_ttl_hours ?? 72,
    screenshot_ttl_hours: data?.screenshot_ttl_hours ?? 72,
    blocked: data?.blocked ?? [],
  };
}

/** Full-text search over one device's diary. */
/** @param {any} client @param {string} deviceId @param {Record<string, any>} params */
export async function searchEvents(client, deviceId, params) {
  const { data, error } = await client.rpc("rpc_search_events_v2", {
    p_device: deviceId,
    p_query: params.query ?? null,
    p_package: params.package ?? null,
    p_type: params.type ?? null,
    p_from: params.from ? params.from.toISOString() : null,
    p_to: params.to ? params.to.toISOString() : null,
    p_limit: params.limit ?? 50,
    p_offset: params.offset ?? 0,
    p_negate: params.negate ?? [],
    p_channel: params.channel ?? null,
    p_has_text: params.hasText ?? null,
    p_mode: params.mode ?? "all",
    p_embedding: params.embedding ?? null,
    // The route-resolved `?type=` filter, applied alongside (not through) the scalar
    // `p_type` a `type:` search word produces: one is the page's filter, the other is
    // the query's own clause, and both are allowed on the same request.
    p_types: (() => {
      const a = Array.isArray(params.types) ? params.types : null;
      const b = Array.isArray(params.typeFilter?.types) ? params.typeFilter.types : null;
      if (a && b) return a.filter((t) => b.includes(t));
      return a ?? b ?? null;
    })(),
    p_has_snapshot: (params.hasSnapshot || params.typeFilter?.hasSnapshot) ? true : null,
  });
  if (error) throw new Error(error.message);
  return {
    results: Array.isArray(data?.results) ? data.results : [],
    total: Number(data?.total ?? 0),
    mode: data?.mode ?? params.mode ?? "all",
  };
}

/** The week as numbers: days, mix, top apps, capture health. */
/** @param {any} client @param {string} deviceId @param {number} days */
export async function deviceStats(client, deviceId, days = 7) {
  const { data, error } = await client.rpc("rpc_device_stats_v1", { p_device: deviceId, p_days: days });
  if (error) throw new Error(error.message);
  return data ?? { daily: [], mix: {}, top_apps: [], health: {} };
}

/**
 * Every event for a device, as one file.
 *
 * One call, not fifty. The export used to page `device_events` a thousand rows at a time
 * and log the read afterwards, so a fifty-page export could be taken with no entry at all
 * if any page failed — and the table has no SELECT grant for an API role now anyway.
 * `rpc_read_export_v1` appends the entry and returns every row (its own 50,000-row ceiling)
 * in one transaction, ordered the way the manifest hashes it.
 *
 * A failure is thrown: an export that cannot be recorded is not served.
 *
 * @param {any} client @param {string} deviceId
 */
export async function readExport(client, deviceId) {
  const { data, error } = await client.rpc("rpc_read_export_v1", { p_device: deviceId });
  if (error) throw rpcFailure(error);
  return Array.isArray(data) ? data : [];
}

/** Everything a parent can read as a timeline. */
/** @param {any} client @param {string} deviceId @param {number} limit @param {TypeFilterSpec} [typeFilter] */
export async function activityFeed(client, deviceId, limit = 100, typeFilter = null, opts = {}) {
  const windowed = Boolean(opts?.from || opts?.to || opts?.offset);
  const { data, error } = windowed
    ? await client.rpc("rpc_activity_v2", {
        p_device: deviceId,
        p_limit: limit,
        p_types: typeFilter?.types ?? null,
        p_has_snapshot: typeFilter?.hasSnapshot ? true : null,
        p_from: opts?.from ?? null,
        p_to: opts?.to ?? null,
        p_offset: opts?.offset ?? 0,
      })
    : await client.rpc("rpc_activity_v1", {
        p_device: deviceId,
        p_limit: limit,
        p_types: typeFilter?.types ?? null,
        p_has_snapshot: typeFilter?.hasSnapshot ? true : null,
      });
  if (error) return [];
  return Array.isArray(data) ? data : [];
}

/**
 * SMS conversations for one phone, newest thread first.
 *
 * KB-SMS-01 gave the database two audited readers and the portal no surface at all: the
 * messages were collected, the RPCs worked, and the diary showed a raw SMS_MESSAGE with
 * no body because the diary feed only groups notifications. These are the portal's only
 * way in, and they go through the same functions the phone's own client uses — owner or
 * parent only, each read appended to the family's audit chain with the category `sms`.
 *
 * The reader answers an array, not an envelope, so there is no total to page by: the
 * caller asks for one row more than it will show and uses that extra row to decide
 * whether there is an older page. That keeps the paging honest without a second count.
 *
 * @param {any} client @param {string} deviceId @param {number} limit @param {number} offset
 */
export async function smsThreads(client, deviceId, limit = 50, offset = 0) {
  const { data, error } = await client.rpc("rpc_sms_threads_v1", {
    p_device: deviceId,
    p_limit: limit,
    p_offset: offset,
  });
  if (error) throw rpcFailure(error);
  return Array.isArray(data) ? data : [];
}

/**
 * One conversation's messages, oldest first.
 *
 * @param {any} client @param {string} deviceId @param {string} peer @param {number} limit @param {number} offset
 */
export async function smsMessages(client, deviceId, peer, limit = 50, offset = 0) {
  const { data, error } = await client.rpc("rpc_sms_messages_v1", {
    p_device: deviceId,
    p_peer: peer,
    p_limit: limit,
    p_offset: offset,
  });
  if (error) throw rpcFailure(error);
  return Array.isArray(data) ? data : [];
}

/**
 * Whether this account belongs to a household that has latched into split custody.
 *
 * The portal reads this before offering a passkey enrolment, and the read is deliberately
 * pessimistic: if the RPC fails, the answer is "latched, and we could not check". A database
 * error must not be the way a security control quietly turns itself off, and the latch's
 * whole promise is that a mailbox alone cannot enrol a credential. The page says the check
 * failed rather than pretending the household is open.
 *
 * @param {any} client
 * @returns {Promise<{latched: boolean, checked: boolean}>}
 */
export async function accountCustody(client) {
  try {
    const { data, error } = await client.rpc("rpc_account_custody_v1");
    if (error) return { latched: true, checked: false };
    return { latched: data?.latched === true, checked: true };
  } catch {
    return { latched: true, checked: false };
  }
}

/**
 * The household's parent keys, as the custody page and every co-sign step need them.
 *
 * A failed read answers `{keys: [], split_custody_latched: true}` — the same fail-closed
 * choice `accountCustody` makes: a database blip must not make a household look like it is
 * not in split custody, because that is the direction that removes a required signature.
 *
 * @param {any} client
 * @param {string} familyId
 */
export async function parentKeys(client, familyId) {
  try {
    const { data, error } = await client.rpc("rpc_list_parent_keys_v1", { p_family: familyId });
    if (error) return { keys: [], split_custody_latched: true, checked: false };
    return { ...data, keys: data?.keys ?? [], checked: true };
  } catch {
    return { keys: [], split_custody_latched: true, checked: false };
  }
}

/** @param {any} client @param {string} familyId */
export async function memberCount(client, familyId) {
  const { count, error } = await client
    .from("family_memberships")
    .select("user_id", { count: "exact", head: true })
    .eq("family_id", familyId)
    .eq("status", "active");
  if (error) return null;
  return count ?? 0;
}

/**
 * Packages with reported usage but possibly no entry in the phone's app list.
 *
 * Package visibility on modern Android means a phone can report "3h in com.android.chrome"
 * while `getInstalledPackages` never returns Chrome — so the limits page, built from that
 * list, had no row for the app the parent came to limit. Usage is the better witness: if
 * something recorded time on this phone, a limit for it has to be offerable.
 */
export async function usagePackages(client, deviceId, days = 7) {
  const since = new Date(Date.now() - days * 86400000).toISOString().slice(0, 10);
  const { data, error } = await client
    .from("usage_buckets")
    .select("package_name, local_date")
    .eq("device_id", deviceId)
    .gte("local_date", since);
  if (error) return [];
  const seen = new Map();
  for (const row of data ?? []) {
    const pkg = row?.package_name;
    if (pkg) seen.set(pkg, true);
  }
  return [...seen.keys()];
}

/**
 * The signed-in person's role in one family, or `""`.
 *
 * Every family-scoped RPC decides access for itself; this is only what the page needs to
 * *draw* — an owner's destructive controls must not be offered to a parent, even though
 * the RPC would refuse them anyway. A read that fails returns no role rather than an
 * error, because a missing role hides a control and a thrown error hides the page.
 *
 * @param {any} client @param {string} familyId @param {string} userId
 */
export async function familyRole(client, familyId, userId) {
  const { data, error } = await client
    .from("family_memberships")
    .select("role")
    .eq("family_id", familyId)
    .eq("user_id", userId)
    .maybeSingle();
  if (error) return "";
  return String(data?.role ?? "");
}

/**
 * Ask for a family to be deleted.
 *
 * Returns the RPC's error rather than throwing: the route maps each code to a sentence,
 * and a thrown `Error` would have thrown the code away. The exact-name confirmation is
 * checked here for a fast answer and again on the server for the only answer that counts.
 *
 * @param {any} client @param {string} familyId @param {string} confirmName
 */
export async function requestFamilyDeletion(client, familyId, confirmName) {
  return client.rpc("rpc_request_family_deletion_v1", {
    p_family: familyId,
    p_confirm_name: confirmName,
  });
}

/**
 * Taking the notice back.
 *
 * A refusal here is about state, not about permission (the role is checked first): either
 * there is no pending deletion any more, or it has already started and the rows it is
 * deleting are the rows a cancel would have to restore.
 *
 * @param {any} client @param {string} familyId
 */
export async function cancelFamilyDeletion(client, familyId) {
  return client.rpc("rpc_cancel_family_deletion_v1", { p_family: familyId });
}

/**
 * A co-parent's agreement to a deletion the owner asked for.
 *
 * The signature arguments are optional because this portal does not hold custody keys yet;
 * what it records is which parent agreed to which hashed intent, which is the part the
 * database can enforce.
 *
 * @param {any} client @param {string} familyId
 */
export async function approveFamilyDeletion(client, familyId) {
  return client.rpc("rpc_approve_family_deletion_v1", {
    p_family: familyId,
    p_key_fingerprint: null,
    p_signature: null,
    p_intent_sha256: null,
  });
}

/** The deletion in flight, or the state of a family with none. Owner or parent on the server. */
/** @param {any} client @param {string} familyId */
export async function familyDeletionStatus(client, familyId) {
  const { data, error } = await client.rpc("rpc_family_deletion_status_v1", { p_family: familyId });
  if (error) throw new Error(error.message);
  return data ?? null;
}

/**
 * A receipt, by the code the owner was given.
 *
 * The code is the bearer secret — there is nothing else to authenticate with, because by
 * the time a receipt is complete the family it describes has no members. A 404 is an
 * answer here (a mistyped code), not a fault.
 *
 * @param {any} client @param {string} code
 */
export async function deletionReceipt(client, code) {
  const { data, error } = await client.rpc("rpc_deletion_receipt_v1", { p_code: code });
  if (error) {
    const failure = new Error(error.message);
    // @ts-expect-error — the Supabase client's error carries the SQLSTATE; the route
    // needs it to tell "no such receipt" (404) from "the server has no key" (503).
    failure.code = error.code;
    throw failure;
  }
  return data ?? null;
}

// ---------------------------------------------------------------------------
// Summaries, context and alerts
//
// Three reads behind the reports page. The summaries RPC is family-scoped and returns
// every device at once: the page used to ask once per device, which is one round trip
// per phone for a number the server can group itself.
// ---------------------------------------------------------------------------

/**
 * The family's completed days, per device, with the completeness of each one.
 *
 * `days` is a window, not a page: 730 is five years of summaries, which is the point of
 * storing them at under 500 bytes a day. Any value the RPC does not accept is clamped
 * there rather than here, so there is one place that decides the ceiling.
 *
 * @param {any} client @param {string} familyId @param {number} days
 */
export async function familyDailySummaries(client, familyId, days = 30) {
  const { data, error } = await client.rpc("rpc_family_daily_summaries_v1", {
    p_family: familyId,
    p_days: days,
  });
  if (error) throw new Error([error.code, error.message].filter(Boolean).join(" | "));
  return data ?? { days, devices: [] };
}

/**
 * The phone's own context — battery, charging, network, Do Not Disturb — as of its last
 * snapshot. A failure is `{available:false}` rather than a thrown error: the context line
 * is a courtesy beside the numbers, and a page must still render when it is missing.
 *
 * @param {any} client @param {string} deviceId
 */
export async function latestContext(client, deviceId) {
  const { data, error } = await client.rpc("rpc_latest_context_snapshot_v1", { p_device: deviceId });
  if (error) return { available: false };
  return data ?? { available: false };
}

/** The columns an alert can be read through. Never a payload: evidence is counts and times. */
const ALERT_COLUMNS =
  "id, device_id, kind, severity, state, evidence, evidence_refs, created_at, acknowledged_at, resolved_at";

/**
 * Alerts that still want an answer, and the ones that closed recently.
 *
 * Two reads rather than one list because they are two questions: "what needs me" is
 * ordered by when it was raised, and "what happened while I was away" is ordered by when
 * it closed. A single list sorted one way hides the other.
 *
 * @param {any} client @param {string} familyId @param {{closedDays?: number}} [opts]
 */
export async function familyAlerts(client, familyId, { closedDays = 14 } = {}) {
  const open = await client
    .from("alerts")
    .select(ALERT_COLUMNS)
    .eq("family_id", familyId)
    .neq("state", "resolved")
    .order("created_at", { ascending: false })
    .limit(50);
  if (open.error) throw new Error(open.error.message);

  // `resolved_at` is always set on a resolved alert by the job that resolves it, and the
  // filter is the window this page shows rather than everything ever raised.
  const since = new Date(Date.now() - closedDays * 86_400_000).toISOString();
  const closed = await client
    .from("alerts")
    .select(ALERT_COLUMNS)
    .eq("family_id", familyId)
    .eq("state", "resolved")
    .gte("resolved_at", since)
    .order("resolved_at", { ascending: false })
    .limit(20);
  if (closed.error) throw new Error(closed.error.message);

  return { open: open.data ?? [], closed: closed.data ?? [] };
}

/**
 * Acknowledge one alert. Throws on failure: the route turns that into a sentence on the
 * page it came from, because an acknowledgement that quietly did nothing is worse than an
 * error — the parent believes she has answered it.
 *
 * @param {any} client @param {string} alertId
 */
export async function acknowledgeAlert(client, alertId) {
  const { data, error } = await client.rpc("rpc_ack_alert_v1", { p_alert: alertId });
  if (error) throw new Error([error.code, error.message, error.details].filter(Boolean).join(" | "));
  return data ?? null;
}
// Households, roles and shared budgets
//
// All of these go through the RPCs rather than the tables: a role change is an audited
// write (§17.2: clients hold no write grant anywhere), and the budget is derived on the
// server so the portal cannot show a figure the phone would not agree with.
// ---------------------------------------------------------------------------

/**
 * The adults in a family, with their tier, expiry and whether each is the caller.
 *
 * @param {any} client @param {string} familyId
 */
export async function householdMembers(client, familyId) {
  const { data, error } = await client.rpc("rpc_list_members_v1", { p_family: familyId });
  if (error) throw new Error(error.message);
  return Array.isArray(data?.members) ? data.members : [];
}

/**
 * The whole family overview in one read: deletion state, Release 0.3 summary, and every
 * non-revoked device with its pending asks, latest guard event, usage basis, day usage
 * rows, installed apps, and capabilities.
 *
 * Class D location reads (`homePicture`) stay outside this RPC so a failed location audit
 * write never breaks the rest of the overview page.
 *
 * @param {any} client @param {string} familyId
 */
export async function familyOverview(client, familyId) {
  const { data, error } = await client.rpc("rpc_family_overview_v1", { p_family: familyId });
  if (error) throw rpcFailure(error);
  const rawDevices = Array.isArray(data?.devices) ? data.devices : [];
  const devices = rawDevices.map((device) => ({
    ...device,
    pending_time_requests: Array.isArray(device?.pending_time_requests) ? device.pending_time_requests : [],
    latest_guard_event: device?.latest_guard_event ?? null,
    usage: device?.usage ?? { seconds: 0, basis: "today" },
    usage_rows: Array.isArray(device?.usage_rows) ? device.usage_rows : [],
    // R7-02: KNOWN_PACKAGES overrides a reported label, so the device's mutable inventory row
    // cannot rename an app on the overview or in its pending ask triage.
    apps: (Array.isArray(device?.apps) ? device.apps : []).map((app) => ({
      ...app,
      label: packageDisplayLabel(app.package ?? app.package_name, app.label),
    })),
    capabilities: Array.isArray(device?.capabilities) ? device.capabilities : [],
  }));
  return {
    deletion: data?.deletion ?? null,
    release: data?.release ?? null,
    devices,
  };
}

/**
 * The whole household in one read: the caller's tier, the adults, and each child's shared
 * figures. One RPC because the page has to draw all three from the same moment — an adult
 * who changed a role between two reads would otherwise be shown in a page that disagrees
 * with itself.
 *
 * @param {any} client @param {string} familyId
 */
export async function householdOverview(client, familyId) {
  const { data, error } = await client.rpc("rpc_household_overview_v1", { p_family: familyId });
  if (error) throw new Error(error.message);
  return {
    role: String(data?.role ?? ""),
    members: Array.isArray(data?.members) ? data.members : [],
    children: Array.isArray(data?.children) ? data.children : [],
  };
}

/**
 * @param {any} client
 * @param {{familyId: string, userId: string, role: string, expiresAt?: string | null}} change
 */
export async function setMemberRole(client, { familyId, userId, role, expiresAt = null }) {
  const { data, error } = await client.rpc("rpc_set_member_role_v1", {
    p_family: familyId,
    p_user: userId,
    p_role: role,
    p_expires_at: expiresAt,
  });
  if (error) throw rpcFailure(error);
  return data ?? null;
}

/**
 * @param {any} client @param {{familyId: string, userId: string}} membership
 */
export async function removeMember(client, { familyId, userId }) {
  const { data, error } = await client.rpc("rpc_remove_member_v1", {
    p_family: familyId,
    p_user: userId,
  });
  if (error) throw rpcFailure(error);
  return data ?? null;
}

/**
 * @param {any} client
 * @param {{familyId: string, name: string, timezone?: string | null, offlineGraceSeconds?: number | null}} child
 */
export async function createChildProfile(client, { familyId, name, timezone = null, offlineGraceSeconds = null }) {
  const { data, error } = await client.rpc("rpc_create_child_profile_v1", {
    p_family: familyId,
    p_name: name,
    p_timezone: timezone,
    p_offline_grace_seconds: offlineGraceSeconds,
  });
  if (error) throw rpcFailure(error);
  return data ?? null;
}

/**
 * @param {any} client
 * @param {{profileId: string, name?: string | null, timezone?: string | null, offlineGraceSeconds?: number | null}} child
 */
export async function updateChildProfile(client, { profileId, name = null, timezone = null, offlineGraceSeconds = null }) {
  const { data, error } = await client.rpc("rpc_update_child_profile_v1", {
    p_profile: profileId,
    p_name: name,
    p_timezone: timezone,
    p_offline_grace_seconds: offlineGraceSeconds,
  });
  if (error) throw rpcFailure(error);
  return data ?? null;
}

/**
 * @param {any} client @param {{deviceId: string, profileId: string}} move
 */
export async function assignDeviceProfile(client, { deviceId, profileId }) {
  const { data, error } = await client.rpc("rpc_assign_device_profile_v1", {
    p_device: deviceId,
    p_profile: profileId,
  });
  if (error) throw rpcFailure(error);
  return data ?? null;
}

/**
 * The body of one policy revision, which is what a merge needs: the document the form was
 * drawn from, not the latest one it no longer matches.
 *
 * @param {any} client @param {string} deviceId @param {number} revision
 */
export async function revisionBody(client, deviceId, revision) {
  const { data, error } = await client
    .from("policy_revisions")
    .select("body, revision")
    .eq("device_id", deviceId)
    .eq("revision", revision)
    .maybeSingle();
  if (error) return null;
  return data?.body ?? null;
}

/**
 * The RPC error, with its SQLSTATE kept. A route that maps PT409 to "somebody else got
 * there first" needs the code; a thrown message alone would make it guess.
 *
 * @param {{code?: string, message?: string, details?: string}} error
 * @returns {Error}
 */
function rpcFailure(error) {
  const failure = new Error([error.code, error.message, error.details].filter(Boolean).join(" | "));
  // @ts-expect-error — the SQLSTATE is not on Error, and the routes branch on it.
  failure.code = error.code;
  return failure;
}

// ---------------------------------------------------------------------------
// Release 0.3: the gate, the live pause, the ladder, and what a phone was asked
// ---------------------------------------------------------------------------
/**
 * One read for the whole surface. The gate is computed in the database, so a portal built
 * before the sign-offs existed still renders the truth rather than a compile-time guess.
 *
 * @param {any} client @param {string} familyId
 */
export async function releaseOverview(client, familyId) {
  const { data, error } = await client.rpc("rpc_release03_overview_v1", { p_family: familyId });
  if (error) throw rpcFailure(error);
  return {
    gate: data?.gate ?? { legal: false, storage: false, enabled: false },
    role: String(data?.role ?? ""),
    pause: data?.pause ?? null,
    devices: Array.isArray(data?.devices) ? data.devices : [],
  };
}

/**
 * A phone's recent asks. RLS decides what comes back: a parent sees this family's rows, the
 * phone sees its own, and nobody else sees anything.
 *
 * @param {any} client @param {string} deviceId
 */
export async function deviceMediaRequests(client, deviceId) {
  const { data, error } = await client
    .from("media_requests")
    .select("id, kind, state, requested_at, expires_at")
    .eq("device_id", deviceId)
    .order("requested_at", { ascending: false })
    .limit(10);
  if (error) return [];
  return data ?? [];
}

/**
 * Live artifacts for a phone. Expired rows are filtered by the caller's clock as well as by
 * the query, because a page that offers to play a deleted capture is a dead link with a
 * sentence around it.
 *
 * @param {any} client @param {string} deviceId
 */
export async function deviceMediaArtifacts(client, deviceId) {
  const { data, error } = await client
    .from("media_artifacts")
    .select("id, kind, duration_seconds, created_at, expires_at")
    .eq("device_id", deviceId)
    .is("deleted_at", null)
    .gt("expires_at", new Date().toISOString())
    .order("created_at", { ascending: false })
    .limit(10);
  if (error) return [];
  return data ?? [];
}

/**
 * The verification bundle for a family (W12-02F).
 *
 * Any member may ask — owner, parent or viewer — because the bundle is the evidence both
 * sides of a household check with the same offline verifier. The RPC is security definer
 * and asks `require_family_role(['owner','parent','viewer'])`, so the RLS boundary stays
 * where it is; the portal never reads the chain tables directly.
 *
 * `client.rpc()` resolves `{data, error}` and never rejects, so the error is thrown here
 * rather than reported as an empty bundle — a page that rendered "0 entries" for a refusal
 * would be lying.
 *
 * @param {any} client @param {string} familyId
 */
export async function verificationBundle(client, familyId) {
  const { data, error } = await client.rpc("rpc_verification_bundle_v1", { p_family: familyId });
  if (error) throw new Error(error.message ?? String(error));
  if (!data || typeof data !== "object") throw new Error("verification bundle was empty");
  return data;
}

/**
 * The last few rungs, newest first. The page shows the newest date beside the current level
 * and puts the rest behind a disclosure, so a phone with a long history does not push the
 * controls off the screen.
 *
 * @param {any} client @param {string} deviceId
 */
export async function trustLevelHistory(client, deviceId) {
  const { data, error } = await client
    .from("trust_level_transitions")
    .select("from_level, to_level, recorded_at, note")
    .eq("device_id", deviceId)
    .order("recorded_at", { ascending: false })
    .limit(8);
  if (error) return [];
  return data ?? [];
}
