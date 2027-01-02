// @ts-check
// Server-rendered HTML. No client framework, no third-party scripts, and no
// inline style or script, so the CSP can stay `default-src 'self'`.
//
// The renderers live in ./views/ by domain and the stylesheet in ./styles/; this
// module is the surface the routes and the tests import. It is a barrel, on
// purpose: a page moved to another module must not also move every import.

export { emptyState } from "./lib/empty-state.js";
export { CSS } from "./styles/sheet.js";
export { THEME_NAMES, THEME_TOKENS } from "./styles/tokens.js";
export { statusBadge } from "./views/badges.js";
export { breakGlassSection, breakglassPage } from "./views/breakglass.js";
export { familyStateNotice, formErrorSentence } from "./views/copy.js";
export { DEMO } from "./views/demo.js";
export { deviceLiveFragment, unenrollCommandStatus } from "./views/device-summary.js";
export { accessDeniedPage, errorPage, notFoundPage, serverErrorPage } from "./views/errors.js";
export { SIGN_OUT_SLOT, accountSubNav, layout, signOutForm, signOutPage } from "./views/frame.js";
export { LIVE_REFRESH_SCRIPT_URL, liveRefreshScript, liveRefreshUrl } from "./views/live-refresh.js";
export { COUNTDOWN_SCRIPT_URL, countdownScript } from "./views/live-refresh.js";
export { INVITE_COPY_SCRIPT_URL, inviteCopyScript } from "./views/live-refresh.js";
export { POLICY_IMPORT_SCRIPT_URL, policyImportScript } from "./views/live-refresh.js";
export { DANGER_CONFIRM_SCRIPT_URL, dangerConfirmationScript } from "./views/danger-confirm.js";
export { SESSION_CONFIRM_SCRIPT_URL, sessionConfirmationScript } from "./views/session-confirm.js";
export { recoveryStateCopy, recoveryTargetChooser } from "./views/device-danger.js";
export { accountPage, browserLabel, passkeysPage, sessionsPage } from "./views/pages-account.js";
export {
  familyUnavailablePage,
  joinPage,
  magicLinkPage,
  managedPhonePage,
  noFamilyPage,
  signInPage,
  startPage,
} from "./views/pages-auth.js";
export { integrityPage } from "./views/pages-audit.js";
export { schoolCalendarPage } from "./views/pages-calendar.js";
export { callsPage, smsThreadsPage, smsMessagesPage } from "./views/pages-calls.js";
export { filesPage } from "./views/pages-files.js";
export { devicePage } from "./views/pages-device.js";
export { householdPage } from "./views/pages-household.js";
export { coSignPage, custodyPage } from "./views/pages-custody.js";
export { deletionReceiptPage, deletionScheduleBanner, familyDeletionPanel } from "./views/pages-deletion.js";
export { overviewPage } from "./views/pages-overview.js";
export { familyPauseBar, release03Page } from "./views/pages-release03.js";
export { deviceOwnerPage } from "./views/pages-owner.js";
export { policyMergePage } from "./views/pages-merge.js";
export { advancedPolicyPage, policyPage } from "./views/pages-policy.js";
export { updatesPage } from "./views/pages-updates.js";
export { policyLintSection } from "./views/policy-lint.js";
export { trustLevelSection } from "./views/trust-presets.js";
export { reportsPage, requestsPage } from "./views/pages-reports.js";
export { diaryPage, statsPage } from "./views/pages-stats.js";
export { homeAnswer, homePanel, invitePanel, pairingPanel } from "./views/pairing.js";
export { provisionPage } from "./views/provisioning.js";
export { docsChangelogsPage, docsGettingStartedPage, docsIndexPage, docsPrivacyPage, docsProvisioningPage } from "./views/pages-docs.js";
