# Phone Diary — honest limits

Every security product is a list of things it stops and a list of things it only makes loud.
This file is the second list. If a claim you read elsewhere is not backed here, treat the
claim as marketing.

## What verification proves

- **A signature proves origin, not truth.** A signed event says this phone's key signed these
  bytes. It does not prove the event happened, or happened as described; the phone could be
  running malware.
- **The audit chain proves the order and integrity of what the server stored.** Recomputing
  links 1–5 from a verification bundle shows the rows are internally consistent and were not
  edited without the hash changing.
- **Link 4 proves which keys authorised a policy.** It proves the server key and — when split
  custody is on — a second parent's registered key signed the exact revision bytes.
- **Link 6 proves the reported build matches the pinned one.** It compares the running APK
  SHA-256 the *phone reported* with the hashes the latest signed policy pinned. A phone that
  lied in its report, or never reported one, is shown as unverified, not as approved.
- **Witness checkpoints prove the catalogue digest chain.** They do not name a family's audit
  head; a family's place in the chain is what the out-of-band pin records.

## What verification cannot prove

- **A full rewrite by the host, if every hash was recomputed.** A bundle on its own verifies
  against itself. The pin file (`--write-pin` / `--pin`, kept somewhere the server cannot
  write) and the hourly witness checkpoints kept outside the server are the only defence, and
  they only cover checkpoints that were actually taken. A host that never ships checkpoints
  is reported as `WITNESS_ABSENT` / `RELEASE_UNREPORTED` / stale, not as verified.
- **Deletions.** The 72-hour cooling-off window can be cancelled by the owner, and the portal
  can show the notice to every member, but a host that ignores its own database is outside
  what any software check can see. The signed receipt proves what the server says it deleted.
- **Nothing after the export.** A bundle is a snapshot of a window (defaults: newest 5,000
  events per phone, 20,000 audit entries, 10,000 checkpoints). Truncated windows are labelled,
  not silently passed.
- **The public log link.** A Rekor entry is shown only when the bundle carries a log index for
  it. The portal otherwise says plainly that none is attached; it never paints a green badge
  over a missing anchor.
- **The host's own UI.** The portal can display anything. That is why the six-word SAS is
  derived from the bytes being signed and compared on a second screen, and why the verifiers
  exist at all. A person who signs without comparing the words has not used the control.
- **The child's own phone, unlocked.** Anyone holding an unlocked phone can read what the
  app can read, and can uninstall or reflash it. The portal will show the phone missing and
  the signed batches already sent remain, but local enforcement cannot survive a reflash.
- **OEM quirks.** Device Owner behaviour varies by manufacturer; the HIL bench documents
  what was measured and what remains a manual check (`docs/13-guard-hardening.md`).
- **Break-glass recovery of `unenroll`.** Under split custody the server does not issue that
  code at all. If both parents lose their recovery keys and passkeys, the household has no
  remote way to remove management; that is the cost of removing the server's bypass.

## Screen layout snapshots are not screenshots

With the child's consent, the screen-text path can retain a monochrome structural box layout.
There are no pixel images or pixel screenshots. Custom canvas content, DRM-protected video, and
cross-origin WebViews appear as hatched placeholders rather than exposed content. The layout
does not provide color or speaker inference: the system makes no claim about either.

## What is not yet claimed

- No production hosted deployment has been probed end to end for every item in this
  repository; local, clean-room and unit gates are the evidence recorded in each change.
- On-device proof of every Android control is limited to the handsets and emulator images
  named in the test logs; no claim is made for an untested OEM or API level.
- The transparency log (`Rekor`) integration for family checkpoints is not wired into the
  bundle export yet: the verifier shows a link when a bundle carries a log index and says
  "none attached" otherwise.
- **Hardware-held device identity (R3-07).** New enrollments create `K_device` as a non-exportable ECDSA P-256 key inside Android Keystore (StrongBox first, TEE fallback), register its SPKI and attestation binding, and sign sync-batch digests. Existing Ed25519 enrollments remain accepted during the refresh window; their proof algorithm is recorded explicitly. The offline verifiers validate either algorithm against the enrolled public key. The Ed25519 provider remains only in `:core-security` for policy and legacy-key verification.
- The area of "who else can read this" beyond the host's database (for example, a cloud
  provider's control plane or a subpoena against the host) is outside this document's scope;
  the parent-owned WORM bucket and the pin file are the out-of-band copies that help.

## How to report something

`SECURITY.md` at the repository root explains what counts as a vulnerability, how to report
it privately and the response times promised. A rationale that names one of these limits is a
documented decision, not a vulnerability; a control that claims more than this file says is.
