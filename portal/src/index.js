// @ts-check
// Parent portal (§13.10). Hono with server-rendered HTML, one process, no
// client framework. Every mutation goes through the same RPC the app uses, so
// the portal is a second client of one API rather than a privileged back door.
//
// This module composes the app: it owns the middleware order (which is the request
// contract) and the order the routes are registered in, and nothing else. The
// handlers live in ./routes/ by domain; the renderers in ./views/.

import { assertConfigured, config } from "./env.js";
import { logger } from "./lib/logging.js";
import { tracer } from "./lib/tracing.js";
import {
  getAccount,
  getAccountPasskeys,
  getAccountSessions,
  getSignOut,
  postPasskeyRegistrationOptions,
  postPasskeyRegistrationVerify,
  postPasskeyStepUp,
  postSessionEnd,
  postSessionsEndAll,
  postSessionsEndOthers,
  postSignOut,
} from "./routes/account.js";
import { getIntegrityPage, getVerificationBundle } from "./routes/audit.js";
import { getSchoolCalendar, postSchoolCalendar } from "./routes/calendar.js";
import { getCalls } from "./routes/calls.js";
import { getDeviceFiles } from "./routes/files.js";
import { postDeviceCommands, postDeviceSync, postTimeRequest } from "./routes/commands.js";
import { postAttest, postAttestChallenge } from "./routes/attest.js";
import {
  getDeviceDiary,
  getDeviceScreenSnapshot,
  getDeviceScreenSnapshotImage,
  getDeviceExport,
  getDeviceSms,
  getDeviceStats,
  postDeviceCapture,
  postCaptureReconcile,
  postDeviceRecoveryCode,
  postDeviceRecoveryRevoke,
  postDeviceRestoreCode,
} from "./routes/device-data.js";
import {
  getDeletionReceipt,
  postFamilyDelete,
  postFamilyDeleteApprove,
  postFamilyDeleteCancel,
} from "./routes/deletion.js";
import { errorHandler, notFoundHandler } from "./routes/errors.js";
import {
  getDeviceLive,
  getDeviceManaged,
  getDeviceOwner,
  getDevicePage,
  postDeviceBreakglass,
} from "./routes/device.js";
import {
  postDeviceDeleteChildEntity,
  postDeviceMergeChildEntity,
  postDeviceRemove,
  postHome,
  postHomeClear,
  postInvite,
  postPairingCode,
} from "./routes/family-actions.js";
import {
  getHousehold,
  postChildCreate,
  postChildDevice,
  postChildUpdate,
  postMemberRemove,
  postMemberRole,
} from "./routes/household.js";
import { getFamilyPage, getHome } from "./routes/home.js";
import {
  authRateGuard,
  csrfGuard,
  familyGuard,
  hostGuard,
  parseFormBody,
  requestLogging,
  resolveLocale,
  resolveTheme,
  securityHeadersMiddleware,
} from "./routes/middleware.js";
import { getPolicyAdvanced, getPolicyPage, postPolicy, postPolicyPreset } from "./routes/policy.js";
import { getDeviceUpdates, postDeviceUpdates } from "./routes/updates.js";
import {
  getGraduationManifest,
  getMediaPlayback,
  getReleasePage,
  postEndFamilyPause,
  postFamilyPause,
  postMediaRequest,
  postTrustLevel,
} from "./routes/release03.js";
import { getProvisionQr, postProvisionQr, postProvisionQrRevoke } from "./routes/provisioning.js";
import { getDemo, getHealth, getHealthDetail, getLanguage, getMetrics, getTheme } from "./routes/public.js";
import {
  getDocsChangelogs,
  getDocsGettingStarted,
  getDocsIndex,
  getDocsPrivacy,
  getDocsProvisioning,
  postDocsProvisioning,
} from "./routes/docs.js";
import { getReports, getRequests, postAlertAck } from "./routes/reports.js";
import { postSneakernetEvents, postSneakernetPolicy } from "./routes/sneakernet.js";
import {
  getAuthCallback,
  getAuthGoogle,
  getSignIn,
  postAuthCallback,
  postAuthSession,
  postMagicLink,
  postSignIn,
} from "./routes/sign-in.js";
import { getJoin, getStart, postStartFamily, postStartJoin } from "./routes/start.js";
import {
  getCoSignAction,
  getCustodyKeys,
  postCoSignAction,
  postCustodyKey,
  postCustodyKeyChallenge,
  postCustodyKeyRetire,
} from "./routes/custody.js";
import {
  STATIC_ICONS,
  getDangerConfirmJs,
  getDeviceRefreshJs,
  getRecoveryCountdownJs,
  getSessionConfirmJs,
  getPortalControlsJs,
  getPortalCosignJs,
  getStandaloneVerifier,
  getFavicon,
  getManifest,
  getPortalAuthJs,
  getPortalCss,
  getSnapshotModalJs,
  getSupabaseJs,
} from "./routes/static-assets.js";
import { serve } from "@hono/node-server";
import { Hono } from "hono";

assertConfigured();

const app = new Hono();

// First, so every response — including a security-header failure or an error — gets a
// request id and one log line.
app.use("*", requestLogging);
app.use("*", securityHeadersMiddleware);
// Health is intentionally registered before host pinning and CSRF. It is a local
// operator probe, not a browser route; the handler still performs its own peer check.
app.get("/health", getHealth);
app.get("/health/detail", getHealthDetail);
// Host pinning before anything reads the request: a request whose Host (or forwarded host)
// is not one this deployment answers to is refused with 421, so no later handler can build
// a magic link, an OAuth redirect or an invite from a hostname an attacker chose.
app.use("*", hostGuard);
// Ceilings on the endpoints an anonymous caller can reach, before anything is parsed or
// signed: sending mail, spending a token, guessing a bearer code in a URL.
app.use("*", authRateGuard);
app.use("*", parseFormBody);
// The reader's language, chosen once and carried for every sentence below. It runs after
// the request id exists (so a locale never disturbs correlation) and before any handler
// can render.
app.use("*", resolveLocale);
// One CSRF decision for every mutating request, before any handler touches the database.
// The route modules carry no token comparison of their own (see routes/middleware.js).
app.use("*", csrfGuard);
app.use("*", resolveTheme);
app.use("/f/*", familyGuard);
// ---------------------------------------------------------------------------
// Static asset and health
// ---------------------------------------------------------------------------
app.get("/assets/portal.css", getPortalCss);
app.get("/favicon.svg", getFavicon);
app.get("/manifest.webmanifest", getManifest);
for (const [path, asset] of STATIC_ICONS) {
  app.get(path, (c) => {
    c.header("Content-Type", asset.type);
    c.header("Cache-Control", "public, max-age=86400");
    return c.body(asset.body);
  });
}
app.get("/metrics", getMetrics);
// ---------------------------------------------------------------------------
// Device attestation: unauthenticated by necessity (a phone has no account yet),
// rate-limited, and stateless — it returns a short-lived token and stores nothing.
// ---------------------------------------------------------------------------
app.post("/attest/challenge", postAttestChallenge);
app.post("/attest", postAttest);
app.get("/theme", getTheme);
app.get("/language", getLanguage);
app.get("/demo", getDemo);
app.get("/docs", getDocsIndex);
app.get("/docs/getting-started", getDocsGettingStarted);
app.get("/docs/provisioning", getDocsProvisioning);
app.post("/docs/provisioning", postDocsProvisioning);
app.get("/docs/privacy", getDocsPrivacy);
app.get("/docs/changelogs", getDocsChangelogs);
app.get("/changelogs", getDocsChangelogs);
// A finished deletion's receipt. No session: the family it describes is gone, and the
// code in the path is the credential.
app.get("/deletion-receipt/:code", getDeletionReceipt);
app.get("/start", getStart);
app.post("/start/family", postStartFamily);
app.post("/start/join", postStartJoin);
app.get("/join/:token", getJoin);
app.get("/sign-in", getSignIn);
app.post("/auth/magic-link", postMagicLink);
app.post("/sign-in", postSignIn);
app.get("/auth/google", getAuthGoogle);
app.get("/auth/callback", getAuthCallback);
// The button on the magic-link page. The token is spent here and nowhere else, so a link
// that a mail client fetched on its own has done nothing.
app.post("/auth/callback", postAuthCallback);
app.post("/auth/session", postAuthSession);
app.get("/account/sessions", getAccountSessions);
app.post("/account/sessions/end-all", postSessionsEndAll);
app.post("/account/sessions/end-others", postSessionsEndOthers);
app.post("/account/sessions/:id/end", postSessionEnd);
// ---------------------------------------------------------------------------
// Account: which ways in this person has, and adding the missing one
// ---------------------------------------------------------------------------
app.get("/account", getAccount);
app.get("/account/passkeys", getAccountPasskeys);
// The registration ceremony, proxied: the page gets a challenge, posts an attestation, and
// never sees a token. These replace `GET /auth/session/token`, which handed the account's
// bearer credential to page JavaScript just so the SDK could start the same ceremony.
app.post("/account/passkeys/registration", postPasskeyRegistrationOptions);
app.post("/account/passkeys/registration/verify", postPasskeyRegistrationVerify);
// Split custody: an existing passkey re-asserted here mints the five-minute ticket that lets
// the two routes above proceed in a latched household (`lib/step-up.js`).
app.post("/account/passkeys/step-up", postPasskeyStepUp);
app.get("/verify.html", getStandaloneVerifier);
app.get("/assets/portal-auth.js", getPortalAuthJs);
app.get("/assets/portal-cosign.js", getPortalCosignJs);
app.get("/assets/danger-confirm.js", getDangerConfirmJs);
app.get("/assets/device-refresh.js", getDeviceRefreshJs);
app.get("/assets/recovery-countdown.js", getRecoveryCountdownJs);
app.get("/assets/session-confirm.js", getSessionConfirmJs);
app.get("/assets/snapshot-modal.js", getSnapshotModalJs);
app.get("/assets/portal-controls.js", getPortalControlsJs);
app.get("/assets/supabase.js", getSupabaseJs);
app.get("/sign-out", getSignOut);
app.post("/sign-out", postSignOut);
// ---------------------------------------------------------------------------
// Root: pick a family
// ---------------------------------------------------------------------------
app.get("/", getHome);
// ---------------------------------------------------------------------------
// Overview
// ---------------------------------------------------------------------------
app.get("/f/:familyId", getFamilyPage);
// Release 0.3: the family pause, consented capture and the trust ladder. One page, because
// they answer one question — how much of this phone is still managed — and four POSTs that
// each redirect back to it.
app.get("/f/:familyId/autonomy", getReleasePage);
app.post("/f/:familyId/pause", postFamilyPause);
app.post("/f/:familyId/pause/end", postEndFamilyPause);
app.post("/f/:familyId/devices/:deviceId/media", postMediaRequest);
app.get("/f/:familyId/devices/:deviceId/media/:artifactId/playback", getMediaPlayback);
app.post("/f/:familyId/devices/:deviceId/trust-level", postTrustLevel);
app.get("/f/:familyId/devices/:deviceId/graduation", getGraduationManifest);
// The adults, the children and which screen belongs to whom. Registered after the
// family guard, like every other /f/ route: the handlers read the loaded family.
app.get("/f/:familyId/household", getHousehold);
// ---------------------------------------------------------------------------
// Proof & integrity: the same bundle a parent and a child check offline (W12-02F)
// ---------------------------------------------------------------------------
// Readable by every member on purpose. A page that only the owner could open would be
// a chain the child has to take on trust, which is the thing split custody exists to
// remove.
app.get("/f/:familyId/audit", getIntegrityPage);
app.get("/f/:familyId/audit/verify-bundle", getVerificationBundle);
// ---------------------------------------------------------------------------
// Custody: the parent key registry and the 2-of-2 co-signing step
// ---------------------------------------------------------------------------
app.get("/f/:familyId/custody/keys", getCustodyKeys);
app.post("/f/:familyId/custody/keys/challenge", postCustodyKeyChallenge);
app.post("/f/:familyId/custody/keys", postCustodyKey);
app.post("/f/:familyId/custody/keys/:keyId/retire", postCustodyKeyRetire);
app.get("/f/:familyId/custody/cosign", getCoSignAction);
app.post("/f/:familyId/custody/cosign", postCoSignAction);
app.post("/f/:familyId/household/members/:userId/role", postMemberRole);
app.post("/f/:familyId/household/members/:userId/remove", postMemberRemove);
app.post("/f/:familyId/household/children", postChildCreate);
app.post("/f/:familyId/household/children/:profileId", postChildUpdate);
app.post("/f/:familyId/household/children/:profileId/devices", postChildDevice);
app.post("/f/:familyId/home", postHome);
app.post("/f/:familyId/home/clear", postHomeClear);
// Deleting the family itself. Registered here, not above the family guard: the handler
// needs the loaded family, for the same reason every other /f/ form does.
app.post("/f/:familyId/delete", postFamilyDelete);
// The notice can be taken back by the owner and agreed to by the other parent; both are
// POSTs that redirect, so a reload cannot repeat them.
app.post("/f/:familyId/delete/cancel", postFamilyDeleteCancel);
app.post("/f/:familyId/delete/approve", postFamilyDeleteApprove);
app.post("/f/:familyId/invite", postInvite);
app.post("/f/:familyId/devices/:deviceId/remove", postDeviceRemove);
app.post("/f/:familyId/devices/:deviceId/delete-child-entity", postDeviceDeleteChildEntity);
app.post("/f/:familyId/devices/:deviceId/merge-child-entity", postDeviceMergeChildEntity);
app.post("/f/:familyId/pairing-code", postPairingCode);
// ---------------------------------------------------------------------------
// Zero-touch provisioning: one square instead of a typed code (KB-W07-02B)
// ---------------------------------------------------------------------------
app.get("/f/:familyId/devices/provision-qr", getProvisionQr);
app.post("/f/:familyId/devices/provision-qr", postProvisionQr);
app.post("/f/:familyId/devices/provision-qr/revoke", postProvisionQrRevoke);
app.get("/f/:familyId/devices/:deviceId/managed", getDeviceManaged);
app.get("/f/:familyId/devices/:deviceId/live", getDeviceLive);
app.get("/f/:familyId/devices/:deviceId", getDevicePage);
// ---------------------------------------------------------------------------
// Diary: what was recorded
// ---------------------------------------------------------------------------
app.get("/f/:familyId/devices/:deviceId/owner", getDeviceOwner);
app.get("/f/:familyId/devices/:deviceId/diary", getDeviceDiary);
app.get("/f/:familyId/devices/:deviceId/calls", getCalls);
// The file inventory, as JSON: the File Explorer's data half (KB-FS-03). Same
// family-scoped guard as every device page; the audited RPC behind it is the
// authorization and the audit boundary, and its schema is documented in
// routes/files.js so the view can be written against it.
app.get("/f/:familyId/devices/:deviceId/files", getDeviceFiles);
app.get("/f/:familyId/devices/:deviceId/sms", getDeviceSms);
app.get("/f/:familyId/devices/:deviceId/diary/:eventId/snapshot", getDeviceScreenSnapshot);
app.get("/f/:familyId/devices/:deviceId/diary/:eventId/snapshot/image", getDeviceScreenSnapshotImage);
// ---------------------------------------------------------------------------
// Retention and capture blocks
// ---------------------------------------------------------------------------
app.post("/f/:familyId/devices/:deviceId/capture", postDeviceCapture);
// The retry for a failed projection reconcile. It re-pushes the live signed policy and
// cannot publish, so it is a separate action rather than another `capture` verb.
app.post("/f/:familyId/devices/:deviceId/capture/apply", postCaptureReconcile);
// ---------------------------------------------------------------------------
// Statistics and export
// ---------------------------------------------------------------------------
app.get("/f/:familyId/devices/:deviceId/stats", getDeviceStats);
app.get("/f/:familyId/devices/:deviceId/export", getDeviceExport);
// ---------------------------------------------------------------------------
// Commands
// ---------------------------------------------------------------------------
app.post("/f/:familyId/devices/:deviceId/restore-code", postDeviceRestoreCode);
app.post("/f/:familyId/devices/:deviceId/recovery-code", postDeviceRecoveryCode);
app.post("/f/:familyId/devices/:deviceId/recovery-code/revoke", postDeviceRecoveryRevoke);
app.post("/f/:familyId/devices/:deviceId/breakglass", postDeviceBreakglass);
app.post("/f/:familyId/devices/:deviceId/sync", postDeviceSync);
// The offline bundle: a policy out to a phone with no signal, the phone's queue back.
app.post("/f/:familyId/devices/:deviceId/sneakernet/policy", postSneakernetPolicy);
app.post("/f/:familyId/devices/:deviceId/sneakernet/events", postSneakernetEvents);
app.post("/f/:familyId/devices/:deviceId/commands", postDeviceCommands);
// ---------------------------------------------------------------------------
// Answering a child's request for more time
// ---------------------------------------------------------------------------
app.post("/f/:familyId/time-requests/:requestId", postTimeRequest);
// ---------------------------------------------------------------------------
// Policy
// ---------------------------------------------------------------------------
app.get("/f/:familyId/devices/:deviceId/policy", getPolicyPage);
app.get("/f/:familyId/devices/:deviceId/policy/advanced", getPolicyAdvanced);
app.post("/f/:familyId/devices/:deviceId/policy", postPolicy);
app.post("/f/:familyId/devices/:deviceId/policy/preset", postPolicyPreset);
// Approving the phone's own next build: one pinned archive in the signed policy, with the
// same 2-of-2 parent co-sign step a policy publish uses (KB-W12-02D).
app.get("/f/:familyId/devices/:deviceId/updates", getDeviceUpdates);
app.post("/f/:familyId/devices/:deviceId/updates", postDeviceUpdates);

// The school calendar is its own page and its own publish: it edits one block of the
// policy, and a parent importing a calendar should not have to walk the advanced form.
app.get("/f/:familyId/devices/:deviceId/calendar", getSchoolCalendar);
app.post("/f/:familyId/devices/:deviceId/calendar", postSchoolCalendar);
// ---------------------------------------------------------------------------
// Requests and reports
// ---------------------------------------------------------------------------
app.get("/f/:familyId/requests", getRequests);
app.get("/f/:familyId/reports", getReports);
// The acknowledgement lives beside the queue it answers, and comes back to it: an alert
// acknowledged from a page that then shows nothing is a control a parent presses twice.
app.post("/f/:familyId/alerts/:alertId/ack", postAlertAck);

// ---------------------------------------------------------------------------
// The two handlers that decide what an unmatched URL and an uncaught throw look
// like. Registered last: Hono looks them up per request, after routing has failed
// or a handler has thrown, so their position here is about reading order, not
// precedence. Both return generic JSON and never expose framework or route details.
// ---------------------------------------------------------------------------
app.notFound(notFoundHandler);
app.onError(errorHandler);

const portalHostname = process.env.PORTAL_HOSTNAME ?? "127.0.0.1";
const server = serve({ fetch: app.fetch, port: config.port, hostname: portalHostname }, (info) => {
  console.log(`phone-diary portal listening on http://${portalHostname}:${info.port}`);
  console.log(`  supabase:  ${config.supabaseUrl}`);
  console.log(`  functions: ${config.functionsUrl}`);
});

let shuttingDown = false;
async function gracefulShutdown() {
  if (shuttingDown) return;
  shuttingDown = true;
  logger.log({ event: "shutdown" });
  server.close();
  await tracer.shutdown();
  process.exit(0);
}
process.on("SIGTERM", () => {
  void gracefulShutdown();
});
process.on("SIGINT", () => {
  void gracefulShutdown();
});
