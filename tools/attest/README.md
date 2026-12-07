# Attestation verification

The host-side half of §19.3 and §19.8: given a certificate chain, a challenge and a pinned
root, decide whether an Android keymaster attested *this* app on *this* hardware, and say
at what security level.

This is no longer a prototype. `verify.mjs` imports the same module the portal's
`POST /attest` route uses (`portal/src/lib/attest.js`), so what an operator runs by hand
and what the server accepts cannot drift apart. The chain walking, the KeyDescription
decoder and the verdict rules live in that one file.

## What is checked

| Check | Failure reason |
| :-- | :-- |
| every certificate is issued and signed by the next | `not_issued_by_parent`, `signature_invalid` |
| the chain reaches one of Google's published anchors | `root_not_pinned` |
| every certificate is inside its validity window | `expired` |
| the leaf carries the attestation extension (`1.3.6.1.4.1.11129.2.1.17`) | `extension_missing` |
| the challenge in the extension is the one the server issued | `challenge_mismatch` |
| the attested package is `com.jeffers.phonediary` | `package_mismatch` |

Reported but **not** refused: `attestationSecurityLevel` (`software` / `tee` /
`strongbox`), `verifiedBootState`, `deviceLocked`, the attested OS version, and the
application version code. An unlocked bootloader or a software key is a signal for the
parent, not proof of tampering. `--allow-software=false` (the route's `allowSoftware`
option) turns a software key into a refusal when a deployment wants that.

Per §19.3, a chain that verifies cryptographically but whose extension cannot be decoded
is **accepted with `security_level = 'unknown'`**. A decoder gap degrades metadata; it
does not deny a real phone.

## Verify a chain you captured

```bash
node tools/attest/verify.mjs \
  --chain leaf.pem,intermediate.pem \
  --challenge <base64url-from-the-portal> \
  [--root extra-anchor.pem] [--package com.jeffers.phonediary] [--allow-software]
```

`--chain` takes a comma-separated list of PEM files (leaf first); each file may hold more
than one certificate. `--challenge` accepts base64url or hex. `--root` *adds* an anchor to
Google's two; it does not replace them. Exit status is 0 only when `accepted` is true, so
the command can gate a deployment step.

## Reproduce the whole matrix without a device

```bash
node tools/attest/verify.mjs --demo
```

`--demo` builds chains in memory with `synthetic-chain.mjs` — the same builder
`portal/test/attest.test.mjs` uses — and prints one verdict per case: trusted chain,
challenge the key was not created with, rogue root, missing extension, another package.
It exits non-zero if any case answers wrongly.

## The anchors

`portal/src/lib/attest-roots.js` pins Google's two published anchors
(`https://android.googleapis.com/attestation/root`, fetched 2026-12-07) by
SubjectPublicKeyInfo digest:

- the 2022 RSA root (`feb2ea75…`), which signs the classic TEE/StrongBox chains;
- the 2025 EC *Key Attestation CA1* (`3ee44512…`), which newer devices chain to.

Rotation means adding a digest, never loosening the check. A chain that reaches the same
public key is anchored by that key, so re-encoding a certificate does not matter.

## What this still does not do

- **No emulator chains.** Only Google's two hardware anchors are trusted, so the Android
  emulator's software attestation root is refused with `root_not_pinned` — which is the
  point of the check, and the reason `app.attestation_required` must stay off on a host
  that tests with Waydroid or an emulator.
- **No revocation.** A chain whose keys were reported compromised still verifies.
- **No replay window beyond the challenge.** A challenge token is valid for ten minutes;
  replaying the same token and chain inside that window produces the same verdict.
- **No device-generated chain has been validated here yet.** The decoder is exercised
  against chains built to the Keymaster schema (including the high-tag-number encoding
  and the nested DER in `attestationApplicationId`); the first real phone chain is what
  confirms it. A real chain that fails to decode is accepted as `unknown` and should be
  reported with the DER attached.
