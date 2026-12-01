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
