// @ts-check
// Central registry of verified trust, security, storage, retention, and auth disclosures.
//
// Every claim registered here maps directly to an enforced backend or transport boundary
// (AES-256-GCM cookie sealing with __Host- binding, server-side idle/absolute session
// timeouts, Postgres RLS with anon key + caller JWT, plaintext Postgres storage with
// consent redaction, 72-hour default snapshot expiry, child-visible READ_SENSITIVE_DATA
// audit entries, and GoTrue email-link matching for Google-created accounts).
//
// Unenforced or in-progress protections (such as passkey step-up enforcement, signing key
// retirement, or GET invite protection) are deliberately excluded.

import { SESSION_ABSOLUTE_TIMEOUT_SECONDS, SESSION_IDLE_TIMEOUT_SECONDS } from "../env.js";

/**
 * @typedef {object} TrustDisclosureEntry
 * @property {string} topic
 * @property {string} summaryKey
 * @property {readonly string[]} itemKeys
 * @property {() => Record<string, string | number>} params
 */

/** @type {Readonly<Record<string, TrustDisclosureEntry>>} */
export const TRUST_DISCLOSURES = Object.freeze({
  sessions: Object.freeze({
    topic: "sessions",
    summaryKey: "trust.sessions.summary",
    itemKeys: Object.freeze([
      "trust.sessions.cookieSealing",
      "trust.sessions.timeouts",
      "trust.sessions.rlsIsolation",
    ]),
    params: () => ({
      idleMinutes: Math.round(SESSION_IDLE_TIMEOUT_SECONDS / 60),
      absoluteHours: Math.round(SESSION_ABSOLUTE_TIMEOUT_SECONDS / 3600),
    }),
  }),
  diary: Object.freeze({
    topic: "diary",
    summaryKey: "trust.diary.summary",
    itemKeys: Object.freeze([
      "trust.diary.storage",
      "trust.diary.audit",
    ]),
    params: () => ({}),
  }),
  calls: Object.freeze({
    topic: "calls",
    summaryKey: "trust.calls.summary",
    itemKeys: Object.freeze([
      "trust.calls.storage",
      "trust.calls.audit",
    ]),
    params: () => ({}),
  }),
  sms: Object.freeze({
    topic: "sms",
    summaryKey: "trust.sms.summary",
    itemKeys: Object.freeze([
      "trust.sms.storage",
      "trust.sms.audit",
    ]),
    params: () => ({}),
  }),
  snapshots: Object.freeze({
    topic: "snapshots",
    summaryKey: "trust.snapshots.summary",
    itemKeys: Object.freeze([
      "trust.snapshots.storage",
      "trust.snapshots.expiry",
      "trust.snapshots.audit",
    ]),
    params: () => ({}),
  }),
  retention: Object.freeze({
    topic: "retention",
    summaryKey: "trust.retention.summary",
    itemKeys: Object.freeze([
      "trust.retention.storage",
      "trust.retention.expiry",
      "trust.retention.audit",
    ]),
    params: () => ({}),
  }),
  "auth-email-link": Object.freeze({
    topic: "auth-email-link",
    summaryKey: "trust.authEmailLink.summary",
    itemKeys: Object.freeze([
      "trust.authEmailLink.googleMatch",
      "trust.authEmailLink.mailService",
    ]),
    params: () => ({}),
  }),
});

/** Ordered list of all registered trust disclosure topics. */
export const TRUST_DISCLOSURE_TOPICS = Object.freeze(Object.keys(TRUST_DISCLOSURES));

/**
 * Look up a registered trust disclosure by topic name.
 * Fails fast on unknown topics so typos cannot render silent empty markup.
 *
 * @param {string} topic
 * @returns {TrustDisclosureEntry}
 */
export function getTrustDisclosure(topic) {
  if (typeof topic !== "string" || !Object.hasOwn(TRUST_DISCLOSURES, topic)) {
    throw new RangeError(`Unknown trust disclosure topic: ${String(topic)}`);
  }
  return TRUST_DISCLOSURES[topic];
}
