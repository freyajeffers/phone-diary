// @ts-check
// The English catalog: the source every other catalog is written against.
//
// Keys are dotted and grouped by the surface that renders them. A value is either a
// sentence with `{named}` placeholders, or (for counted things) an object keyed by CLDR
// plural category. `portal/test/i18n.test.mjs` refuses a catalog that is missing a key,
// carries one the English source does not, or spells a placeholder differently.

/** @type {Record<string, string | Record<string, string>>} */
export default {
  // ---------------------------------------------------------------------------
  // The frame every page wears
  // ---------------------------------------------------------------------------
  "shell.brand": "Phone Diary",
  "shell.skip": "Skip to main content",
  "shell.menu": "Menu",
  "shell.nav.family": "Family navigation",
  "shell.nav.account": "Account navigation",
  "shell.nav.home": "Home",
  "shell.nav.requests": "Requests",
  "shell.nav.household": "Household",
  "shell.nav.reports": "Reports",
  "shell.nav.accountPage": "Account",
  "shell.nav.phone": "Phone navigation",
  "shell.nav.deviceStatus": "Device status",
  "shell.nav.limits": "Limits",
  "shell.nav.stats": "Stats",
  "shell.nav.advanced": "Advanced collection",
  "shell.nav.calendar": "School calendar",
  "shell.nav.diary": "Diary",
  "shell.nav.demo": "Demo sections",
  "shell.nav.thisPhone": "This phone",
  "shell.nav.lastSeven": "Last 7 days",
  "shell.nav.commands": "Recent commands",
  "shell.nav.accountSections": "Account navigation",
  "shell.nav.passkeys": "Passkeys",
  "shell.nav.sessions": "Sessions",
  "shell.pending": { one: "{count} pending", other: "{count} pending" },
  "shell.signOut": "Sign out",
  "shell.signOutHeading": "Sign out of Phone Diary?",
  "shell.signOutEmail": "This ends the sign-in for {email} in this browser only.",
  "shell.signOutThisBrowser": "This ends the sign-in for this browser only.",
  "shell.signOutMeta":
    "The phone keeps recording, and any other browser stays signed in. To end all of them, open {sessions}.",
  "shell.sessionsLink": "Sessions",
  "shell.staySignedIn": "Stay signed in",
  "shell.themeGroup": "Colour theme",
  "shell.theme.light": "Light",
  "shell.theme.dark": "Dark",
  "shell.theme.oled": "Black",
  "shell.theme.auto": "Auto",
  "shell.theme.hcLight": "Contrast light",
  "shell.theme.hcDark": "Contrast dark",
  "shell.footer": "Transparent, permission-scoped monitoring. The child can see what is recorded.",
  "shell.description": "Phone Diary: see what is recorded on the child’s phone, and set limits.",
  "shell.languageGroup": "Language",
  "shell.languageLabel": "Language",
  "shell.languageChange": "Change language",
  "shell.language.en": "English",
  "shell.language.es": "Español",

  // ---------------------------------------------------------------------------
  // Badge words that read as sentences rather than as a state
  // ---------------------------------------------------------------------------
  "badge.namedByPhone": "named by the phone",
  "badge.namedByPhoneNote": "The child renamed this phone. It is the name they chose, not one you set.",

  // ---------------------------------------------------------------------------
  // Redirect notices. Tone lives beside the sentence in views/copy.js.
  // ---------------------------------------------------------------------------
  "notice.family-created": "Your family is set up. The next step is your child's phone.",
  "notice.family-exists": "You already had a family, so here it is — nothing was duplicated.",
  "notice.joined": "You joined this family. You can see what it records, and so can the child.",
  "notice.device-removed": "That phone is removed from your list. Its history stays in the diary.",
  "notice.home-set": "Home is set. Each phone now says whether it is there.",
  "notice.home-cleared": "Home is forgotten. Nothing is inferred in its place.",
  "notice.home-no-location": "No phone has reported a location yet, so there is no place to use.",
  "notice.home-failed": "That did not save. Try again.",
  "notice.home-expired": "That form expired. Try again.",
  "notice.form-expired": "That form expired. Try again.",
  "notice.invite-failed": "An invite could not be created just now. Try again.",
  "notice.command-sent": "Command queued. The device applies it on its next check-in.",
  "notice.session-ended": "That browser is signed out. It stops on its next click.",
  "notice.sessions-ended": "The other browsers are signed out. They stop on their next click.",
  "notice.sessions-none": "Nothing was left to sign out. This browser is the only one signed in.",
  "notice.time-request-approved": "Time granted. The phone adds the minutes on its next check-in.",
  "notice.time-request-denied": "No time added. The phone keeps today's limit for that app.",
  "notice.capture-saved": "Capture settings saved. The phone applies them on its next check-in.",
  "notice.bundle-imported": "The bundle was imported. Its entries follow the same rules as a normal upload.",
  "notice.deletion-requested":
    "Deletion is scheduled. The family keeps working until the notice expires, and you can cancel it before then. Your receipt address is below.",
  "notice.deletion-cancelled": "The deletion is cancelled. The family and its phones are exactly as they were.",
  "notice.deletion-approved":
    "Your agreement is recorded. The deletion runs when the notice expires unless the owner cancels it.",
  "notice.alert-acknowledged":
    "Alert acknowledged. Nothing changed on the phone — this records that you have seen it.",
  "notice.member-role-saved": "That person's role is changed. The database enforces it from now on, not this page.",
  "notice.member-removed": "That adult is no longer part of the household. The diary still says who could read it.",
  "notice.child-created": "Child added. File screens under this child to share one budget.",
  "notice.child-updated": "Saved. The next check-in uses the new settings.",
  "notice.device-assigned": "That screen now reports into this child's budget.",
  "notice.pause-started":
    "Every managed phone is paused. Each one ends the pause on its own clock, so a phone without a network is still free when the time runs out.",
  "notice.pause-ended": "The pause is over. The phones resume on their next check-in.",
  "notice.media-requested":
    "The ask is queued. The phone shows it to the child, and it lapses in five minutes if nobody answers.",
  "notice.trust-recorded":
    "That level is recorded. The child can see it, and so can every later reader of the history.",

  // ---------------------------------------------------------------------------
  // Form refusals, addressed by the stable code in the URL
  // ---------------------------------------------------------------------------
  "error.session": "That form expired, so nothing was changed. Try again.",
  "error.csrf": "That form expired, so nothing was changed. Try again.",
  "error.confirm-name": "That is not this phone's name, so nothing was changed.",
  "error.confirm-reset": "That is not this phone's name, so the phone was not reset.",
  "error.confirm-family": "That is not this family's name, so nothing was deleted.",
  "error.delete-forbidden": "Only the owner can delete a family, so nothing was deleted.",
  "error.delete-no-key":
    "The server has no deletion key configured, so nothing was deleted. Whoever runs this portal has to set it first.",
  "error.delete-failed": "The deletion could not be started just now. Nothing was changed; try again.",
  "error.delete-not-pending": "That deletion is not waiting any more, so nothing was changed.",
  "error.delete-too-late":
    "The notice has already expired and the deletion has started, so it cannot be cancelled.",
  "error.approve-forbidden": "Only a parent in this family can agree to a deletion.",
  "error.approve-already": "You have already agreed to this deletion.",
  "error.approve-failed": "That agreement could not be recorded just now. Nothing was changed; try again.",
  "error.already": "That phone is already removed.",
  "error.missing": "That phone is not in this family any more.",
  "error.failed": "That phone could not be removed just now. Try again.",
  "error.role-last-owner":
    "A family always keeps one owner, so that change was refused. Give somebody else the owner role first.",
  "error.role-forbidden": "Only an owner can change an adult's role or remove that adult, so nothing was changed.",
  "error.child-invalid":
    "That child or limit setting was refused: a name is required, the timezone must be a real one, and the offline grace runs from 0 to 900 seconds.",
  "error.child-failed": "That did not save, so nothing was changed. Try again.",
  "error.sync-request-expired": "That sync form expired. Reload the page and try again.",
  "error.sync-request-failed": "The sync request could not be queued. The phone was not changed; try again.",
  "error.day-override-unknown":
    "That is not a snow day or a sick day, so nothing was sent. Use one of the two buttons.",
  "error.day-override-no-policy":
    "This phone has no managed-device controls yet, so there is no school day to override. Turn on managed-device controls first.",
  "error.lost-needs-managed": "Lost mode needs a fully managed phone, so nothing was sent.",
  "error.override-invalid":
    "That app or length could not be read, so nothing was sent. Pick an app from the list and 5 to 1,440 minutes.",
  "error.capture-failed": "That capture setting was not saved. Nothing changed; try again.",
  "error.breakglass-not-set-up":
    "That phone has not set up an offline code yet, so there is nothing to derive. Try again after it checks in.",
  "error.breakglass-unavailable": "The server has no break-glass key configured, so it cannot make a code.",
  "error.breakglass-forbidden": "That code is for the family owner, so nothing was issued.",
  "error.breakglass-rate-limited":
    "Too many codes were requested in the last five minutes. Wait a moment, then try again.",
  "error.breakglass-failed": "The code could not be made just now. Nothing changed on the phone; try again.",
  "error.bundle-passphrase":
    "That passphrase is too short. Use at least 12 characters, the same ones you type on the phone.",
  "error.bundle-no-policy": "This phone has no published policy to carry, so there is nothing to download yet.",
  "error.bundle-not-bundle": "That file could not be opened as a Phone Diary bundle. Check the file and the passphrase.",
  "error.bundle-wrong-device": "That bundle belongs to a different phone, so nothing was imported.",
  "error.bundle-import-failed":
    "The bundle was read but could not be imported just now. Nothing was lost; try again.",
  "error.session-missing": "That browser is not signed in any more. The list below is what is left.",
  "error.session-failed": "That browser could not be signed out just now. Nothing changed; try again.",
  "error.session-others-failed":
    "The other browsers could not be signed out just now. Nothing changed; try again.",
  "error.alert-expired": "That form expired, so the alert was not acknowledged. Try again.",
  "error.alert-failed": "That alert could not be acknowledged just now. Nothing changed; try again.",

  // ---------------------------------------------------------------------------
  // Error pages
  // ---------------------------------------------------------------------------
  "pageError.generic": "Something went wrong.",
  "pageError.notFoundHeading": "Not found",
  "pageError.returnHome": "Return to home",
  "pageError.tryAgain": "Try again",
  "pageError.notFoundTitle": "Page not found",
  "pageError.notFoundMessage":
    "That page is not here. It may be a link to a phone or family that was removed, or the address may have been mistyped.",
  "pageError.goToFamilies": "Go to your families",
  "pageError.signIn": "Sign in",
  "pageError.account": "Your account",
  "pageError.portalHome": "Portal home",
  "pageError.serverHeading": "Something went wrong",
  "pageError.serverMessage": "The portal hit an unexpected error.",
  "pageError.serverMessageRef": "The portal hit an unexpected error. Reference {requestId}.",
  "pageError.reload": "Reload this page",
  "pageError.signInAgain": "Sign in again",

  // ---------------------------------------------------------------------------
  // Phone acknowledgements and family state
  // ---------------------------------------------------------------------------
  "ack.accepted": "This phone accepted revision {revision} {when}.",
  "ack.refusedHeading": "This phone refused revision {revision}",
  "ack.refusedSuffix": "{when}: {reason}. The limits below are not in force until that is fixed.",
  "family.pendingDeletion":
    "This family is scheduled for deletion. Nothing new is being recorded into it, and the records are erased when the notice expires — the owner can still cancel it.",
  "family.deleted": "This family has been deleted. What is left here is read-only.",

  // ---------------------------------------------------------------------------
  // Policy rejection reasons, keyed by the phone's own code
  // ---------------------------------------------------------------------------
  "rejection.hash_mismatch": "the policy that arrived did not match its own hash — publish it again",
  "rejection.signature_invalid":
    "the signature did not verify against the key this phone pinned — publish it again, and pair the phone again if the family's signing key was rotated",
  "rejection.signature_not_base64": "the signature on it could not be read — publish it again",
  "rejection.key_changed":
    "it was signed with a different key than this phone trusts — pair the phone again so it accepts the new key",
  "rejection.incomplete_envelope": "it arrived without a signature to check — publish it again",
  "rejection.hardening_failed":
    "the phone could not switch on all of the phone-management rules that came with it",
  "rejection.invalid_policy": "the phone rejected the policy as invalid",
  "rejection.unknown": "the phone rejected this policy for an unspecified reason",
};
