// @ts-check
// The categories a policy may ask the phone to collect, in display order.

import { POLICY_COLLECTION_FORM_TOKENS } from "./policy-editor.js";

/**
 * The nine collection categories, in the order the phone lists them.
 *
 * Each row is the policy's category name, the opaque token the HTML form posts, the
 * sentence a parent reads beside the switch, and — the fourth column — what the child's
 * phone will say it collects. The last of those is the mirror's copy: it is the same
 * fact as the switch, said from the other side of the phone, and the two are written in
 * one table so they cannot drift apart.
 */
export const COLLECTION_CATEGORIES = Object.freeze([
  ["usage", POLICY_COLLECTION_FORM_TOKENS.usage, "App usage (needed for daily limits)",
    "which apps ran, and for how long"],
  ["screen", POLICY_COLLECTION_FORM_TOKENS.screen, "Screen on and off",
    "when the screen turned on and off"],
  ["notifications", POLICY_COLLECTION_FORM_TOKENS.notifications, "Which apps posted notifications",
    "which apps sent notifications, and when"],
  ["notification_text", POLICY_COLLECTION_FORM_TOKENS.notification_text, "Notification text (needs the child's consent)",
    "what those notifications said"],
  ["location", POLICY_COLLECTION_FORM_TOKENS.location, "Approximate location",
    "roughly where the phone is"],
  ["screen_text", POLICY_COLLECTION_FORM_TOKENS.screen_text, "Screen text (needs the child's consent) — skips password fields",
    "the words on the screen (password fields are skipped)"],
  ["location_precise", POLICY_COLLECTION_FORM_TOKENS.location_precise, "Precise location (GPS-level; needs the child's consent)",
    "exactly where the phone is"],
  ["call_log", POLICY_COLLECTION_FORM_TOKENS.call_log, "Call history (needs the child's consent)",
    "full call history including phone numbers, contact names, call types, and duration"],
  ["file_system", POLICY_COLLECTION_FORM_TOKENS.file_system, "File names and storage details (needs the child's consent)",
    "which files are on it, by name and size — from shared storage, Downloads, Documents and the media folders"],
  ["sms_metadata", POLICY_COLLECTION_FORM_TOKENS.sms_metadata, "Text and MMS message metadata (needs the child's consent)",
    "who texts and MMS messages were exchanged with, when, and attachment details"],
  ["sms_text", POLICY_COLLECTION_FORM_TOKENS.sms_text, "Full SMS and MMS message text (needs the child's consent)",
    "the full unredacted text of SMS and MMS messages"],
]);
