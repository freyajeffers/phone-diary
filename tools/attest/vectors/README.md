# Real Android attestation chains

These are genuine key-attestation chains captured from Pixel devices, not fixtures this
repository built. They exist because `portal/src/lib/attest.js` and
`tools/attest/synthetic-chain.mjs` are written by the same hand: a tag number that is
wrong in the parser is wrong in the builder too, and a test that only compares the two
passes happily while every real phone is refused. The parser is checked against these.

## Provenance

Copied unchanged from [`android/keyattestation`](https://github.com/android/keyattestation),
the official Kotlin verifier, at `testdata/`:

| Local file | Upstream path | Device | Android | Security level |
| --- | --- | --- | --- | --- |
| `akita-sdk34-tee-ec.pem` / `.json` | `testdata/akita/sdk34/TEE_EC_NONE.pem` / `.json` | Pixel 8a ("akita") | 14 (SDK 34) | TEE, EC P-256, no ID attestation |
| `caiman-sdk36-strongbox-ec.pem` / `.json` | `testdata/caiman/sdk36/SB_EC_RKP.pem` / `.json` | Pixel 9 Pro ("caiman") | 16 (SDK 36) | StrongBox, EC P-256 |

Both are `NONE` variants: no ID attestation, so the chains carry no serial number, IMEI or
MEID of the person who recorded them.

`LICENSE-apache-2.0.txt` is the licence of the upstream repository. The chains are
certificates, which are public by construction; the `.json` files are the upstream
verifier's own decode of each chain and are the expected values the tests assert against.

## What each vector pins

- `akita` — an unlocked test device (`deviceLocked: false`, `verifiedBootState:
  UNVERIFIED`). It must parse perfectly and still be **refused**: that is the difference
  between reading an attestation and trusting one.
- `caiman` — a locked, verified, StrongBox chain with `attestationId*` hardware fields
  present and a provisioning-information extension on the certificate above the leaf. It
  must parse, chain to the pinned factory root, pass the CA and revocation checks, and be
  refused only for the two things a third-party app cannot satisfy: it names Google's
  package, and it names Google's signing certificate.

Refreshing these is a deliberate act: take a newer `testdata` set from upstream, keep the
JSON beside the PEM, and update the hashes below.

## Hashes

```
f07de8201fa0a87c9ea490a525986eb1adc0c4bdd532052f80f1b694a1c54a94  akita-sdk34-tee-ec.json
9de2ca8e1cefe445d614c799b6d79babb044910ab4bdd0dd124fdf9d99cf8ff5  akita-sdk34-tee-ec.pem
3747ae3e892cf348ed3508c64150712c3df8b248525e7e556da8897776ba8b3c  caiman-sdk36-strongbox-ec.json
10f5cfd3259272de52a300a0b01e0ae26b8b1f16b859c2fda1e68336e41220d2  caiman-sdk36-strongbox-ec.pem
```
