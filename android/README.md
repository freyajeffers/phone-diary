# Phone Diary — Android client

The device side. It is the system of record for the child's history, and the
place where the transparency promises are either kept or broken.

Built against the backend in `../supabase` and specified in `../docs`.

## Build

```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-arm64   # AGP fails on the host's JDK 25
export ANDROID_HOME=/home/freya/Android/Sdk
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

`local.properties` must point at the SDK (`sdk.dir=...`); it is gitignored.

Toolchain: AGP 9.5.0, Kotlin 2.4.21, Gradle 9.8.2, JDK 17, compileSdk 37,
targetSdk 36, **minSdk 31**. `android.builtInKotlin=false` and
`android.newDsl=false` must stay in `gradle.properties` — this AGP/Kotlin
pairing fails with duplicate Kotlin extension registration without them.

## What exists

| Area | State |
|---|---|
| Upload envelope (§16) | done — serializable `SyncEnvelope`, local cap checks, backlog chunking |
| Error contract | done — `PTxxx` → `ApiError` → `SyncAction` (retry / re-auth / drop / surface) |
| Pairing code entry | done — forgiving normalization, strict alphabet (no I, O, 0, 1) |
| Policy verification | done — Ed25519 over canonical bytes, plus hash agreement check |
| Onboarding screen | done — single consent disclosure, code entry, gated Pair button |
| API client | **not built** — no network calls yet |
| Sync worker | **not built** |
| Usage collection | **not built** |
| Accessibility-service blocking | **not built** |
| Notification listener | **not built** |
| Local database | **not built** |

The Onboarding screen's Pair button is deliberately inert rather than fake: it
says the API client is the next slice instead of pretending to enroll.

## Why BouncyCastle

`PolicyVerifier` verifies policy envelopes with Ed25519. The Android platform
only gained an Ed25519 provider in API 33, and minSdk stays 31, so a
`Build.VERSION` check would leave Android 12 devices with a verifier that
silently returns false — or worse, one that is skipped. BouncyCastle is the
smaller evil: an extra dependency for every device, and correct verification on
all of them.

## Tests

22 JVM unit tests, no emulator or Robolectric needed:

- `SyncEnvelopeTest` — pins every wire key against the server's columns, cap
  enforcement, and chunking. The server's pgTAP suite pins its side of the same
  contract, so a rename on either side fails a build.
- `ApiErrorTest` — every `PT` code maps to a named error, and the retry decision
  is explicit per code (retrying a stale revision forever would spin).
- `PairingCodeTest` — case, spaces, dashes, ambiguous glyphs, wrong lengths.
- `PolicyVerifierTest` — genuine signature verifies; one changed byte fails; a
  different key fails; malformed key material returns false instead of throwing.

The verifier tests matter most: if verification passes when it should fail, the
signature buys nothing and the device is trusting the server to be honest.
