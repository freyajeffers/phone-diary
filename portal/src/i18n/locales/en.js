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
  // Page body translations (KB-W11-01B)
  "body.pages-overview.1": "Set up your child's phone",
  "body.time-requests.1": "A yes adds the minutes on top of today's limit for that app, on that phone.\nThe ask that has waited longest is first.",
  "body.time-requests.2": "This phone is no longer active, so this request cannot be answered.",
  "body.time-requests.3": "Asks waiting for an answer",
  "body.time-requests.4": "A yes adds the minutes on top of today's limit for that app.",
  "body.pages-reports.1": "Commands the family has sent that the device has not yet acknowledged.",
  "body.pages-reports.2": "What the phone reported, day by day, with how complete each day is. Missing days mean no report, not zero use.",
  "body.pages-reports.3": "No phones are connected yet.",
  "body.pages-reports.4": "to pair a phone and start receiving reports.",
  "body.pages-merge.1": "Two edits, one policy",
  "body.pages-merge.2": "Publish the merged policy",
  "body.pages-merge.3": "Discard my edits and start again",
  "body.pages-merge.4": "Discarding publishes nothing. The revision your co-parent published stays in\nforce, and the phone keeps obeying it.",
  "body.trust-presets.1": "Read them, then press Publish below to make them real.",
  "body.trust-presets.2": "Download the diary and the policy history before the phone is handed back.\n    Both files are built from what this portal already holds; nothing is deleted by downloading.",
  "body.trust-presets.3": "Device Owner status and policy history",
  "body.trust-presets.4": "Then, if the phone should stop being managed, use “Remove Device Owner” on the\n    phone's own page. That step is separate because it cannot be undone from the portal.",
  "body.breakglass.1": "A removed phone keeps its history but takes no new codes.",
  "body.breakglass.2": "What the code is for",
  "body.breakglass.3": "The code is eight digits, lasts about thirty seconds, and works once. It is checked\non the phone itself, so neither side needs the internet.",
  "body.breakglass.4": "When the phone cannot reach the internet, read it a code instead — for a pause, a\nbonus, or to let one blocked app open.",
  "body.breakglass.5": "This phone has not set up an offline code yet. It makes one the next time it\nchecks in; reload this page after it does.",
  "body.breakglass.6": "A code is spent when the phone accepts it, so the same digits will not work twice.\nEvery request is recorded in the family's activity log.",
  "body.device-sections.1": "It has not reported its details yet — they arrive with the next sync.",
  "body.device-sections.2": "How long things are kept",
  "body.device-sections.3": "Once an entry passes this window it moves out of the live set and stays readable —\nsearch and the diary still find it. The maximum is 90 days; shorter is safer.",
  "body.device-sections.4": "A blocked app is skipped before anything is read, and nothing new is recorded for it.\nWhat was already recorded is kept — a block is about what happens next, not about rewriting\nthe past. The phone shows this same list to whoever uses it.",
  "body.device-sections.5": "Location is switched on for this phone, but no position has arrived yet. A phone reports when it gets a fix — indoors, that can take a while.",
  "body.device-sections.6": "Location is switched off for this phone. Turn it on in the phone's limits if you want to know where it is.",
  "body.device-sections.7": "This position is marked as a mock location by the device, so it may not be real.",
  // Release 0.3 page body translations
  "body.pages-release03.1": "These controls are switched off until two approvals are on file.",
  "body.pages-release03.2": "Ask for a photo, set a trust level, or hand the phone back",
  "body.pages-release03.3": "Family pause is switched off until the Release 0.3 approvals are on file. No\n  form is shown, because a form the database would refuse is worse than none.",
  "body.pages-release03.4": "Each phone ends the pause on its own clock, so a phone that loses the network is\n    still free when the time you chose runs out.",
  "body.pages-release03.5": "No phone is paused. Only an owner or a parent can pause the family's phones.",
  "body.pages-release03.6": "One pause, every managed phone, in one step. Each phone ends it on its own clock.",
  "body.pages-release03.7": "If the phone does not answer in time, the request expires. Silence never counts as a yes.",
  "body.pages-release03.8": "The phone shows your ask and the child taps to allow it. Nothing is captured if\n    the phone is asleep, if they say no, or if five minutes pass.",
  "body.pages-release03.9": "A playback link lives sixty seconds and is recorded in the family's audit trail the\n  moment it is made.",
  "body.pages-release03.10": "This phone has graduated. It is not asked for media and it is not paused.",
  "body.pages-release03.11": "No level is recorded for this phone yet.",
  "body.pages-release03.12": "Graduation is final. The archive below is the record of what this phone was asked to do.",
  "body.pages-release03.13": "Only an owner or a parent can change this.",
  "body.pages-release03.14": "Graduated ends the ladder: no more asks, no more family pauses, and the archive\n    below is the record. It cannot be undone from this page.",
  "body.pages-release03.15": "Ask for a photo, a screen or a recording",
  "body.pages-release03.16": "How much each phone is managed",
  "body.pages-release03.17": "The archive a graduation hands over",
};
