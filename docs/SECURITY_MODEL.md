# Phone Diary — security model

This is the public, plain-language security model: who is trusted with what, which actions
need two people, and how a parent, a child or an outside reader checks the claims for
themselves. The engineering detail lives in `docs/06-security-and-integrity.md`,
`docs/15-threat-model.md` and `docs/16-witnessing-and-verification.md`; what verification
cannot prove is in `docs/HONEST_LIMITS.md`.

## The shape of the custody

Phone Diary is built for one family: a child's phone, one or two parents, and a portal
running on a host the parents (or someone they trust) operate. Three adversaries dominate the
design:

| Actor | Capability | What stops them |
| --- | --- | --- |
| A compromised or hostile host (**ADV-7**) | Reads the database, rewrites rows, serves a different web page | Two-parent custody keys held outside the host; per-device ECDSA P-256 signing keys held in the phone's Android Keystore (legacy Ed25519 keys remain dual-accepted during refresh); hourly witness checkpoints; offline verification with an out-of-band pin |
| A parent acting behind the other parent's back (**ADV-8**) | Uses a session to read or act alone | Every sensitive read is written to the hash-chained audit log the child can read; destructive actions require both parents' keys when split custody is enforced |
| The child (**ADV-9**) | Wants to hide activity or deny what was recorded | Every event carries a capture-time monotonic `local_seq`, and deleting local rows does not erase the batches already accepted server-side or the signed `QUEUE_OVERFLOW` receipt for what was evicted |

Useful limits that are *not* attackers: a parent who is given the child's unlocked phone can
do what an unlocked phone allows; a child who reflashes the device leaves the managed state
(and the portal shows the phone missing); the host can stop serving — it cannot make the
family's own copies of the record disappear.

## The keys

- **Device key (`K_device`)**: new enrollments create a non-exportable ECDSA P-256 identity inside Android Keystore (StrongBox first, TEE fallback); the server stores its SPKI and fingerprint, and sync proofs sign the batch digest. Existing Ed25519 devices remain dual-accepted during key refresh and are identified by their recorded algorithm. The Ed25519 provider is retained only in `:core-security` for policy and legacy-key verification.
- **Server policy key (`K_server`)**: signs policy revisions (Ed25519). The public key is
  pinned in the app (`PolicyApplier` accepts only the pinned key id and PEM).
- **Parent custody keys (`K_parent`)**: one per parent, created either by a passkey in the
  browser (`webauthn_es256`) or as an offline card (`ed25519`, printed from
  `tools/signing/cosign-offline.mjs`). The private half never reaches the server.
- **Backup key**: backups are encrypted to the parent's public `age` recipient. The server
  holds only `age1…`; `tools/backup/run-backup.sh` refuses to run if `AGE-SECRET-KEY-…`
  appears in its config or environment. The matching identity lives offline, with the parent.

## Android on-device protections

Beyond server-side custody and device signing, the Android app enforces local storage,
Keystore, backup, transport, and window hardening on the handset:

- **SQLCipher local store (`DiaryDatabase`)**: `diary.db` is encrypted at rest with SQLCipher
  under a 32-byte key wrapped by `DeviceKeyVault`. On open, `postKey` enforces
  `PRAGMA cipher_memory_security = ON`, `PRAGMA secure_delete = ON`, and
  `PRAGMA temp_store = MEMORY`, and zeroes the raw database key in heap memory. If the
  wrapped key cannot be unwrapped or the database cannot be opened, startup fails closed with
  `StorageUnavailableException` (`StorageState.CORRUPTED_OR_WIPED`) rather than silently
  initializing a new empty database over ciphertext.
- **StrongBox wrapping and `VaultDomains` AEAD separation (`DeviceKeyVault`, `VaultDomains`)**:
  Release builds set `DeviceKeyVault.allowNonStrongBoxFallback = false` and refuse any wrapping
  key not backed by StrongBox (`InsecureKeyStore`); debug builds allow TEE fallback for
  emulators while rejecting software keys in every build type. Local secrets across every
  `VaultDomains` slot (`DEVICE_PRIVATE_KEY`, `ACCESS_TOKEN`, `REFRESH_TOKEN`, `DATABASE_KEY`,
  `BREAKGLASS_SEED`, `ZEROTOUCH_TOKEN`, `BOOT_IDENTITY`, `CLOCK_ANCHOR`, `PUSH_ENDPOINT`,
  `PUSH_CLEANUP`, `SCREEN_SCREENSHOT`) are sealed with AES-256-GCM using a `pdkv1:<domain>:`
  prefix and domain-specific AEAD associated data to block cross-slot ciphertext transplants.
- **Disabled Android backups and cable transfers (`data_extraction_rules.xml`)**:
  `AndroidManifest.xml` sets `allowBackup="false"` and `fullBackupContent="false"`, and
  `data_extraction_rules.xml` excludes `root`, `sharedpref`, `database`, `file`, and `external`
  from both `<cloud-backup>` and `<device-transfer>`. Moving a device across builds or phones
  requires the explicit encrypted `.pdb` export/restore flow.
- **System-CA HTTPS transport (`network_security_config.xml`)**: Release builds enforce
  `cleartextTrafficPermitted="false"` and trust only `<certificates src="system" />`, rejecting
  plaintext HTTP and user-installed CA certificates.
- **Scoped window and screenshot protection (`SecureWindow`)**: Every activity and Compose
  dialog window enforces `setHideOverlayWindows(true)` and `filterTouchesWhenObscured = true`.
  `FLAG_SECURE` and `setRecentsScreenshotEnabled(false)` are scoped to sensitive routes and
  activities (`OnboardingScreen` for pairing/recovery, `TransferScreen`, `AlertDialog` windows
  via `secureDialogProperties()` and `SecureDialogWindow()`, `BlockActivity`,
  `WipeCancelActivity`, `PolicyComplianceActivity`, `GetProvisioningModeActivity`, and
  `GraduationExportActivity`), while clearing on standard paired tabs (`Home`, `Diary`,
  `Recorded`, `Settings`, `About`) so support screenshots work without weakening tapjacking or
  overlay defenses.

## Two-key actions (2-of-2)

When a household is **in split custody** — two parents hold active custody keys — the
following need both parents' signatures over the exact bytes:

1. publishing a policy revision;
2. taking Device Owner off the phone (`UNENROLL_DEVICE_OWNER`);
3. resetting the phone (`RESET_DEVICE`);
4. deleting the household (`DELETE_FAMILY`, which also waits a 72-hour cooling-off window);
5. rotating the phone's break-glass seed.

Each co-sign page shows the **six-word Operation SAS** (`NN · word`, six words = 48 bits)
derived from the exact canonical bytes with PBKDF2-HMAC-SHA256 (200,000 iterations) over
`PD_COSIGN_V1|<operation>|sha256(canonical)`. Both screens — the co-signing parent's page and
the other co-signer's screen, the offline card tool or the standalone verifier — must show the
same six words; if any word differs, do not sign. Destructive co-signs (`DELETE_FAMILY`,
`UNENROLL_DEVICE_OWNER`) also require typing the household name or the phone's nickname and
showing a one-sentence consequence before the passkey prompt opens.

## Break-glass and emergencies

- The four offline parent codes are derived from a per-device seed sealed with the host-only
  `app.breakglass_kek`. The lesser scopes (extra time, short pause, release one app) stay
  available so a household is not locked out when the network is.
- **`unenroll` is disabled on the server once a household is in split custody.** The
  recovery path for removing management is the parent's offline Recovery Sheet and the
  2-of-2 ceremony; the host cannot mint a TOTP that bypasses it.
- An emergency stop (`EMERGENCY_STOP_COLLECTION`) halts collection immediately and blocks
  scheduled wipes for 72 hours. The Emergency Safety Floor keeps 911, 988, ICE and the
  lock-screen dialer reachable regardless of policy.

## Backups and deletion

- Backups are nightly `pg_dump | age` artifacts, encrypted to the parent's public key, whose
  size and SHA-256 are recorded in a completion record. Decryption happens with the offline
  identity (see `tools/backup/verify-restore.sh` for the drill). The drill re-hashes the
  artifact while it streams it into the restore and refuses the result on any mismatch
  (exit 65), so a corrupted or truncated backup is caught before it is treated as one.
- `DELETE_FAMILY` schedules a 72-hour cooling-off period and writes an immediate
  `FAMILY_DELETION_SCHEDULED` audit entry carrying a witness receipt digest
  (`sha256` over family, job, deadline, required approvals and intent). Every member —
  including the child's viewer account — can read the scheduled deadline and digest; the
  owner's receipt address is withheld from viewers. Cancelling within the window leaves the
  household as it was.

## Checking the claims yourself

Export the family's verification bundle (`/f/:familyId/audit/verify-bundle` or the Android
card) and check it in one of three places with nothing but the file:

- `node tools/verify-family-chain.mjs bundle.json` (zero-dependency Node);
- `tools/verify-standalone/verify.html` (a single readable page opened in a browser, no
  network, WebCrypto only);
- the portal's **Proof & integrity** page (for orientation, not as evidence).

The six links are:

1. the family's audit chain, from genesis to its head;
2. each phone's event chain (live and archived);
3. each upload batch: the server-recorded batch digest, event count and per-device
   `local_seq` window, plus the phone's signature over the batch digest when the bundle
   carries one (a bundle with no device signatures reports `0 with a verified device
   signature`, never a pass on the phone's behalf);
4. each policy revision: the server's signature, and the second parent's co-signature when
   custody is enforced;
5. the witness checkpoint chain;
6. software parity: each phone's reported running-APK SHA-256 against the release-gate
   hashes the latest signed policy pinned.

A bundle alone cannot defeat a host that recomputes every hash after rewriting; the
out-of-band pin file (`--write-pin` / `--pin`) and the witness checkpoints kept outside the
server are what make a full rewrite visible. The standalone verifier also derives the same
six Operation SAS words for any pasted canonical, so a co-signing pair can compare without
the portal.

## What you can rely on here, and what you cannot

`docs/HONEST_LIMITS.md` states the boundaries plainly, and the code says the same to the
people using it. Where a control is enforced by a database constraint or a signature the
server cannot forge, the document says so; where a claim depends on the host behaving (a
checkpoint being taken on time, a UI reporting a value) it says that too.

## Package visibility: why `QUERY_ALL_PACKAGES` is declared (R4-07)

`QUERY_ALL_PACKAGES` is requested for one job: the Device Owner offboarding path must
enumerate installed packages to find and restore system packages the policy stripped or
suspended, and package-visibility filtering would hide them. Every other reader — the
launcher query that lets a parent pick an app to limit — asks for launcher-visible
packages through an intent filter and does not depend on this permission. The manifest
comment beside each declaration says the same thing, and `tools/verify-dpc-manifest.sh`
is the gate that checks the compiled manifest keeps the Device Owner components.
