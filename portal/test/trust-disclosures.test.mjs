// @ts-check
import assert from "node:assert/strict";
import test from "node:test";

import {
  SESSION_ABSOLUTE_TIMEOUT_SECONDS,
  SESSION_IDLE_TIMEOUT_SECONDS,
  config,
} from "../src/env.js";
import { runWithLocale } from "../src/i18n/index.js";
import { screenSnapshotContent } from "../src/lib/diary-view.js";
import {
  TRUST_DISCLOSURES,
  TRUST_DISCLOSURE_TOPICS,
  getTrustDisclosure,
} from "../src/lib/trust-disclosures.js";
import { cookieAttributes } from "../src/session.js";
import {
  accountPage,
  callsPage,
  diaryPage,
  securityBoundaryNote,
  sessionsPage,
  signInPage,
  smsMessagesPage,
  smsThreadsPage,
} from "../src/views.js";
import { captureSection } from "../src/views/device-sections.js";

const EXPECTED_TOPICS = [
  "sessions",
  "diary",
  "calls",
  "sms",
  "snapshots",
  "retention",
  "auth-email-link",
];

const family = { id: "fam-1", name: "Winslow household" };
const device = { id: "dev-1", nickname: "Sam's phone", timezone: "UTC" };

test("registry defines all required trust disclosure topics", () => {
  assert.deepEqual([...TRUST_DISCLOSURE_TOPICS].sort(), [...EXPECTED_TOPICS].sort());
  for (const topic of EXPECTED_TOPICS) {
    const entry = getTrustDisclosure(topic);
    assert.equal(entry.topic, topic);
    assert.ok(entry.summaryKey.length > 0);
    assert.ok(entry.itemKeys.length > 0);
    assert.equal(TRUST_DISCLOSURES[topic], entry);
  }
});

test("securityBoundaryNote fails fast on unknown topic names", () => {
  for (const bad of ["unknown", "", "constructor", "__proto__", "toString"]) {
    assert.throws(() => getTrustDisclosure(bad), RangeError);
    assert.throws(() => securityBoundaryNote(bad), RangeError);
  }
});

test("every registered topic renders collapsed accessible <details> HTML in en and es", () => {
  for (const topic of TRUST_DISCLOSURE_TOPICS) {
    for (const locale of ["en", "es"]) {
      const html = securityBoundaryNote(topic, locale);
      assert.match(
        html,
        new RegExp(
          `^<details class="trust-disclosure" data-trust-topic="${topic}"><summary>[^<]+</summary><ul>(<li>[^<]+</li>)+</ul></details>$`,
        ),
        `${topic} (${locale}) must render valid collapsed <details> markup`,
      );
      assert.doesNotMatch(html, /<details[^>]*\sopen\b/, `${topic} (${locale}) must be collapsed by default`);
      assert.doesNotMatch(html, /[⟦⟧]/, `${topic} (${locale}) must not contain missing translation markers`);
      assert.doesNotMatch(html, /\{[a-zA-Z][a-zA-Z0-9_]*\}/, `${topic} (${locale}) must not leave unreplaced placeholders`);
      assert.doesNotMatch(html, /<script/i, `${topic} (${locale}) must not emit client JavaScript`);
    }
  }
});

test("securityBoundaryNote reads AsyncLocalStorage locale when omitted and honors explicit locale", () => {
  const defaultEn = securityBoundaryNote("sessions");
  const scopedEs = runWithLocale("es", () => securityBoundaryNote("sessions"));
  const explicitEs = securityBoundaryNote("sessions", "es");
  const overrideEn = runWithLocale("es", () => securityBoundaryNote("sessions", "en"));

  assert.equal(scopedEs, explicitEs);
  assert.equal(overrideEn, defaultEn);
  assert.notEqual(defaultEn, scopedEs);
});

test("env.js exports canonical session timeout constants and sessions disclosure matches them", () => {
  assert.equal(SESSION_IDLE_TIMEOUT_SECONDS, 1800);
  assert.equal(SESSION_ABSOLUTE_TIMEOUT_SECONDS, 43200);
  assert.equal(config.sessionIdleTimeoutSeconds, SESSION_IDLE_TIMEOUT_SECONDS);
  assert.equal(config.sessionAbsoluteTimeoutSeconds, SESSION_ABSOLUTE_TIMEOUT_SECONDS);
  assert.equal(cookieAttributes({}).maxAge, SESSION_ABSOLUTE_TIMEOUT_SECONDS);

  const expectedIdleMinutes = Math.round(SESSION_IDLE_TIMEOUT_SECONDS / 60);
  const expectedAbsoluteHours = Math.round(SESSION_ABSOLUTE_TIMEOUT_SECONDS / 3600);

  const enHtml = securityBoundaryNote("sessions", "en");
  assert.match(enHtml, new RegExp(`\\b${expectedIdleMinutes} minutes\\b`));
  assert.match(enHtml, new RegExp(`\\b${expectedAbsoluteHours} hours\\b`));
  assert.match(enHtml, /AES-256-GCM/);
  assert.match(enHtml, /__Host-/);
  assert.match(enHtml, /HTTPS/);
  assert.match(enHtml, /RLS/);
  assert.match(enHtml, /no service-role key/i);

  const esHtml = securityBoundaryNote("sessions", "es");
  assert.match(esHtml, new RegExp(`\\b${expectedIdleMinutes} minutos\\b`));
  assert.match(esHtml, new RegExp(`\\b${expectedAbsoluteHours} horas\\b`));
  assert.match(esHtml, /AES-256-GCM/);
  assert.match(esHtml, /__Host-/);
  assert.match(esHtml, /RLS/);
});

test("targeted portal views render their registered topic disclosures", () => {
  const sessionsHtml = sessionsPage({ csrf: "csrf", sessions: [], email: "parent@example.com" });
  assert.ok(sessionsHtml.includes(securityBoundaryNote("sessions", "en")));

  const diaryEmptyHtml = diaryPage({ device, entries: [], family });
  assert.ok(diaryEmptyHtml.includes(securityBoundaryNote("diary", "en")));

  const diaryPopulatedHtml = diaryPage({
    device,
    entries: [{ package: "com.example.app", latest: { title: "Hi", text: "Hello" }, latest_at: "2026-12-06T18:00:00Z" }],
    family,
  });
  assert.ok(diaryPopulatedHtml.includes(securityBoundaryNote("diary", "en")));

  const callsHtml = callsPage({ device, family, rows: [] });
  assert.ok(callsHtml.includes(securityBoundaryNote("calls", "en")));

  const smsThreadsHtml = smsThreadsPage({ device, family, rows: [] });
  assert.ok(smsThreadsHtml.includes(securityBoundaryNote("sms", "en")));

  const smsMessagesHtml = smsMessagesPage({ device, family, peer: "+15551234567", rows: [] });
  assert.ok(smsMessagesHtml.includes(securityBoundaryNote("sms", "en")));

  const snapshotHtml = screenSnapshotContent({
    device,
    snapshot: { observed_at: "2026-12-06T18:00:00Z", expires_at: "2026-12-09T18:00:00Z", layout: {} },
    snapshotHref: "/f/fam-1/devices/dev-1/diary/ev-1/snapshot",
  });
  assert.ok(snapshotHtml.includes(securityBoundaryNote("snapshots", "en")));

  const retentionHtml = captureSection(device, family, "csrf", { retention_days: 7, snapshot_ttl_hours: 72 }, []);
  assert.ok(retentionHtml.includes(securityBoundaryNote("retention", "en")));
});

test("sign-in and account views share identical auth-email-link guidance without contradictions", () => {
  const expectedNoteEn = securityBoundaryNote("auth-email-link", "en");
  const expectedNoteEs = securityBoundaryNote("auth-email-link", "es");

  const signInEn = signInPage({ csrf: "csrf", emailSignIn: true });
  const signInNoMailEn = signInPage({ csrf: "csrf", emailSignIn: false });
  const accountGoogleEn = accountPage({ email: "p@example.com", providers: ["google"], hasEmailIdentity: false });
  const accountEmailEn = accountPage({ email: "p@example.com", providers: ["email"], hasEmailIdentity: true });

  assert.ok(signInEn.includes(expectedNoteEn));
  assert.ok(signInNoMailEn.includes(expectedNoteEn));
  assert.ok(accountGoogleEn.includes(expectedNoteEn));
  assert.ok(accountEmailEn.includes(expectedNoteEn));
  assert.doesNotMatch(signInEn, /Supabase sends no link/i);

  const signInEs = runWithLocale("es", () => signInPage({ csrf: "csrf", emailSignIn: true }));
  const accountEs = runWithLocale("es", () =>
    accountPage({ email: "p@example.com", providers: ["google"], hasEmailIdentity: false }),
  );
  assert.ok(signInEs.includes(expectedNoteEs));
  assert.ok(accountEs.includes(expectedNoteEs));
});

test("disclosures never claim unverified or tracked-bug protections as enforced", () => {
  const forbiddenPatterns = [
    /passkey step-up/i,
    /step-up enforcement/i,
    /signing key retirement/i,
    /key retirement/i,
    /\bGET invite\b/i,
    /invite protection/i,
    /end-to-end encrypted by default/i,
  ];

  for (const topic of TRUST_DISCLOSURE_TOPICS) {
    for (const locale of ["en", "es"]) {
      const html = securityBoundaryNote(topic, locale);
      for (const pattern of forbiddenPatterns) {
        assert.doesNotMatch(
          html,
          pattern,
          `${topic} (${locale}) must not claim unverified protection matching ${pattern}`,
        );
      }
    }
  }
});
