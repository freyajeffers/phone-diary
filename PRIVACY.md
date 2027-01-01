# Privacy notice

Phone Diary is parental-control software: it runs on a child's phone and keeps a diary of
what that phone did. This file says in plain language what is recorded, what is never
recorded, who can read it, and how it is deleted. The design documents are the authority
when the two disagree — [docs/01](docs/01-product-and-scope.md) §1–§3 for scope,
[docs/06](docs/06-security-and-integrity.md) §17 for the security model, and
[docs/15](docs/15-threat-model.md) §25 for what this build does **not** defend.

**The short version.** The diary lives on your family's own server, not ours. There is no
analytics SDK, no advertising library, no crash reporter, no Google Play Services and no
Firebase in the app — the licence audit refuses them by coordinate. The phone shows what
it is doing: the Accessibility service appears in Android's settings, every limit produces
a block screen that says why, and the child can read the policy and export their own
diary. Notification text, screen text, message and call detail, and location beyond a
coarse grid each require a consent record the **server** enforces: without it the field is
stripped before it is stored, whatever the app says.

## 1. Who is the controller

The app has no service of its own. It talks to a Supabase backend (`supabase/`) and a
parent portal (`portal/`) that someone runs — usually the parent, on a host they choose,
which is what "self-hosted" means here. **That operator is the data controller**, not the
author of this repository: they decide who is invited to the family, how long they keep
backups of their own server, and who can read the database at the filesystem level. The
published APK points at the author's instance so a family can try the product without
running a server, and the same rules apply there.

## 2. What the phone records

Collection follows the signed policy exactly: the phone generates an event only for a
category the policy's `rules.collection.required` lists. It never records first and
suppresses afterwards, and it keeps no count of what it withheld.

| What | Detail | Default |
| --- | --- | --- |
| App installs, updates, removals | package name, time | on |
| App opens, screen on/off, unlocks, restarts | package name, timestamps — no content | on |
| App usage | foreground seconds per app, from Android's own usage store | on |
| Notification **metadata** | app, time, count | on |
| Notification **text** | title and body as posted | consent |
| Screen **text** | the visible text of the foreground app | consent |
| Location | one sample per interval that the policy sets | consent, and coarse by default |
| Calls and messages | **metadata only**: kind, direction, duration, and the peer as a family-salted hash | policy + consent + permission |
| File details | **metadata only**: name, path, size, MIME type, modified time and a short hash of the first 64 KiB of each file. Contents are never read past that sample and never sent | policy + consent + permission |
| Capture requests | a photo, screenshot, or up to 30 seconds of audio or video, **only** when a parent asks and the child answers | per request, off by default |
| Device facts | model, Android version, capabilities, fold posture, whether it is Device Owner | on |

Three of those deserve their own sentence.

- **Angle and distance, not an address.** A location sample is rounded to two decimal
  places (about 1.1 km) on the *phone*, before upload, unless the family has consented to
  exact coordinates. The server rounds again, so a coarse sample and a coarsened one are
  indistinguishable in the database. Background location needs Android's "Allow all the
  time"; until it is granted the phone reports `location_background: denied` and the portal
  names that one setting instead of showing a silent gap.
- **Communication metadata is not communication content.** No message body, no attachment,
  no raw phone number and no contact name is written. The peer is hashed with a per-family
  salt, and the salt label is stored beside the hash so the same peer is recognisable
  within one family and meaningless outside it.
- **Screen layout is structural, not an image.** With the child's consent, `screen_text` may
  also store a monochrome structural box layout of the visible screen. It contains no pixel
  screenshot, password fields, blocked apps, or keyboard internals. The layout is retained
  for up to 72 hours and never for more than 7 days; both the parent and the child can see
  it, and every parent read is logged as `READ_SENSITIVE_DATA`.
- **A capture is visible and bounded.** The child sees the request and answers it; silence
  never counts as consent, an unanswered request lapses after five minutes, and an expired
  request is recorded as expired rather than accepted late. Android's own camera and
  microphone indicators are never suppressed. Artifacts are capped at 30 seconds, stored in
  a private bucket under a path the *server* names, and deleted after 72 hours.

## 3. What is never recorded

- Keystrokes typed into password fields. Screen text skips them, and skips any app on the
  parent's block list.
- The content of messages, emails, or calls. Only the metadata row above.
- Contact lists, photo libraries, calendars, or browsing history.
- Audio or video other than a capture request the child answered. There is no always-on
  microphone or camera path in this app, and no hidden indicator.
- Advertising identifiers, and anything at all sent to a third-party analytics, crash, or
  attribution service. The Edge Functions may not import a CDN or a bare module, and the
  licence audit refuses the SDKs by coordinate.
- Anything belonging to another family. Every table is row-level-secured and every
  mutation is a `security definer` RPC that re-checks membership; a red-team sweep calls
  sixteen of them as the wrong household on every push.

## 4. Who can read it

Members of the family, according to their role (`owner`, `adult`, `child`), through the
portal. Database access is row-level-secured on `family_id`, and co-parents see the same
family, not each other's other families. A child with a paired device can export their own
diary: exports are available to both the parent and the child.

Reading diary content is itself recorded. Any path that returns diary, screen text,
location, media, or a backup first appends a `READ_SENSITIVE_DATA` row to the audit log —
that ordering is enforced on the server, not by the caller's good manners — and the
portal's audit page shows the result. The audit log is append-only: a trigger refuses
`UPDATE` and `DELETE` except for the one legal case, a family deletion.

## 5. How long it is kept

- **Live events:** 72 hours, or the newest 2,000 rows per device, whichever comes first.
  Expiry is an *offload*, not a delete: the row moves to `archived_device_events` and every
  read path unions the two, so "old" never means "gone".
- **Rollups:** one daily summary row per device per day (usage seconds and up to three
  package names, no labels) for 90 days. That is the year-scale history a free tier can
  afford, and a day that never arrived is recorded as *unknown*, never as zero.
- **Media captures:** 72 hours after the artifact is written, then the row and the object
  are removed.
- **Portal sessions:** 30 minutes of idle time, 12 hours at most, revocable from
  `/account/sessions`.
- **The phone:** the device is the system of record for its own history. Unpairing stops
  the sync, not the local diary.
- **Deletion:** a family deletion request is carried out by a purge job 72 hours after it is
  requested, which is the grace period for a change of mind. The purge removes the events,
  the archive, the media, the enrollment and provisioning material, and the family row in
  one transaction, and returns a signed receipt — `delete from audit_log` is legal only
  while that job is running.

## 6. What the child can see and do

- Read the policy that is being enforced, and the block list.
- See why a limit fired; the block screen names the rule.
- Ask for more time from the block screen; a parent answers in the portal.
- Export their own diary.
- Read this notice. The app's own **Licences and attribution** card shows the third-party
  notices that ship in the APK.

A child who reflashes the phone, or hands it to someone who does, leaves the threat model:
after a factory reset the phone is a different phone, and the portal shows it silent. That
is a limitation of the design, not a claim that it cannot happen.

## 7. Android permissions and why

Every one of these is declared in `android/app/src/main/AndroidManifest.xml` with the
reason beside it. Declaring a permission grants nothing; Android asks the user separately,
and the app reports what it actually holds.

| Permission | Why it is there |
| --- | --- |
| `INTERNET`, `ACCESS_NETWORK_STATE` | talk to the family's server; no other network use |
| `CAMERA`, `RECORD_AUDIO` | a photo, a video, or up to 30 seconds of audio — only for a capture request the child accepted, while the capture notification is on screen; Android asks for each sensor at the moment of use, and nothing records between requests |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CAMERA`, `FOREGROUND_SERVICE_MICROPHONE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION` | declaring a service type grants nothing by itself: it is what makes the visible capture notification legal on Android 14+, so a capture cannot run without something on screen saying it is running. A screenshot additionally needs Android's own screen-capture consent dialog, every time |
| `POST_NOTIFICATIONS` | the watchdog says on the phone itself when limits are switched off |
| `PACKAGE_USAGE_STATS` | app opens and foreground time, which is the diary's core |
| `QUERY_ALL_PACKAGES` | Device Owner offboarding must find and restore stripped system packages; the manifest comment explains why the narrower `<queries>` scope does not cover it |
| `RECEIVE_BOOT_COMPLETED` | one `BOOT` event, which is what explains a gap in the diary |
| `SCHEDULE_EXACT_ALARM` | bedtime and Focus Mode boundaries; falls back to an idle alarm |
| `READ_CALL_LOG`, `READ_SMS` | the metadata row in §2 — never bodies, never raw peers |
| `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, `READ_MEDIA_AUDIO` (Android 13+), `READ_EXTERNAL_STORAGE` (Android 12 and below only, `maxSdkVersion="32"`), `MANAGE_EXTERNAL_STORAGE` (all-files access, Android 11+) | the `file_system` category: a file's name, path, size, MIME type and modification time, for the files in shared storage, Downloads, Documents and the media collections. File contents are never read and never sent. All-files access is granted only from Android's own "All files access" switch, and it is what makes the whole storage tree visible instead of only the media folders. Opt-in per category, off by default |
| `ACCESS_COARSE_LOCATION`, `ACCESS_FINE_LOCATION`, `ACCESS_BACKGROUND_LOCATION` | location samples, coarsened unless exact coordinates are consented to |
| `REQUEST_INSTALL_PACKAGES` | the self-updater; ordinary installs use the visible confirmation flow |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | the per-app dialog the battery guidance opens; it exempts nothing by itself |
| `SYSTEM_ALERT_WINDOW` | draws the block screen and the visible guard overlay above other apps; the user grants "display over other apps" separately, and the overlay reads no screen content |
| `HIDE_OVERLAY_WINDOWS` | a normal permission that lets the block screen, the provisioning hand-off and the consent screen refuse a touch-stealing overlay |

Two more are not permissions but are disclosed because they are unusual: the app uses an
**Accessibility service** (to enforce limits and, with consent, read screen text) and may
be a **Device Owner** (to suspend new apps and apply device restrictions). Both are
visible in Android's settings, and neither can be granted silently.

## 8. Android on-device protections

Phone Diary hardens local storage, secrets, transport, and sensitive screens on the child's
Android phone:

- **Encrypted local diary (`SQLCipher`):** The local Room database (`diary.db`) is encrypted
  with SQLCipher using a 32-byte key wrapped by Android Keystore. Every connection enables
  `PRAGMA cipher_memory_security = ON`, `PRAGMA secure_delete = ON` (overwriting deleted rows
  and freed pages), and `PRAGMA temp_store = MEMORY`, and zeroes the raw passphrase in memory
  after opening. If the wrapping key is wiped or cannot be unwrapped, the app **fails closed**
  rather than creating a fresh empty database over encrypted records; synced records on the
  family's server remain safe.
- **Hardware-backed key wrapping and domain separation:** Release builds require a
  **StrongBox** hardware-backed AES-256-GCM wrapping key (`DeviceKeyVault`) and refuse
  software keys or silent TEE downgrades; debug builds allow TEE fallback for emulators while
  still rejecting software keys. Every local secret slot in `VaultDomains` (such as the
  database key, device private key, session tokens, break-glass seed, zero-touch token, boot
  identity, clock anchor, push endpoint/cleanup, and cached screenshots) is sealed with its
  own `pdkv1:<domain>:` prefix and AEAD associated data so ciphertext cannot be transplanted
  between slots.
- **Android cloud backup and cable transfer disabled:** `AndroidManifest.xml` sets
  `allowBackup="false"` and `fullBackupContent="false"`, and `data_extraction_rules.xml`
  excludes all five storage domains (`root`, `sharedpref`, `database`, `file`, `external`)
  from both cloud backup and cable device-to-device transfer. To move settings to a new phone
  or across builds, use the app's manual encrypted `.pdb` export in Settings.
- **HTTPS-only transport with system CAs:** Release builds set `cleartextTrafficPermitted="false"`
  in `network_security_config.xml` and trust only the system certificate store (`system`),
  blocking plaintext HTTP and user-installed CA certificates.
- **Scoped screenshot protection:** Overlay hiding (`setHideOverlayWindows(true)`) and
  obscured-touch filtering (`filterTouchesWhenObscured = true`) stay active on every screen.
  Screenshot and recents-thumbnail blocking (`FLAG_SECURE` and
  `setRecentsScreenshotEnabled(false)`) is enabled on sensitive screens and dialogs —
  onboarding, pairing/recovery, transfer, confirmation dialogs, the block screen, wipe
  cancellation, provisioning, and graduation export — and cleared on standard paired tabs
  (`Home`, `Diary`, `Recorded`, `Settings`, `About`) so families can take support screenshots.

## 9. F-Droid AntiFeatures

No AntiFeature applies, and the reasoning is worth stating because a reviewer will look for
each one:

- **No `Tracking`** — no analytics, telemetry, crash reporting, or advertising SDK is
  present; the licence audit refuses Google Play Services, Firebase, Crashlytics, Play Core
  and advertising libraries by coordinate, and the Edge Functions may not import a CDN.
- **No `Ads`** — there is no ad library and no ad network.
- **No `NonFreeNet`** — the app talks to a Supabase instance the family runs, over HTTPS;
  no service is required by the app's licence or by a proprietary API.
- **No `NonFreeAssets`/`NonFreeAdd`** — every shipped component is under an allowed licence
  and named in [NOTICE](NOTICE); the licence audit fails the build otherwise.
- **No `UpstreamNonFree`** — the source in this repository is the source of the build.

The unusual permissions above (`QUERY_ALL_PACKAGES`, the Accessibility service, Device
Owner) are disclosed here and in the store description; none of them is an AntiFeature.

## 10. What this notice does not promise

- Backups of the operator's own server. If the family's host loses a disk, that is their
  backup policy, not this app's.
- Anything about a phone whose owner has root, the signing key, and no interest in the
  child's privacy. The threat model is a child who does not control the key.
- The retention of a *self-hosted* deployment, if its operator changes the defaults. The
  numbers above are what the migrations implement.

## 11. Changes and contact

This file changes with the product; the changelog entry for a release says when it did.
Report a privacy or security problem privately through [SECURITY.md](SECURITY.md) — never
in a public issue, because a bypass described in public has already told every child who
reads the repository how to use it.
