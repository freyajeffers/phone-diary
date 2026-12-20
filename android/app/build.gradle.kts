import java.security.KeyFactory
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.detekt)
    alias(libs.plugins.roborazzi)
}

apply(from = rootProject.file("versioning.gradle.kts"))
val phoneDiaryVersionCode = rootProject.extensions.extraProperties["phoneDiaryVersionCode"] as Int

/*
 * The policy signing keys this build pins (R12-A2-02).
 *
 * One string of `keyId:base64(PEM)` pairs: a buildConfigField is a single string, and a
 * PEM's newlines cannot survive in it. Base64 is the transport, and a pair the app cannot
 * decode is dropped rather than kept half-read (see `PinnedSigningKeys.parse`).
 *
 * Empty is a real state and a dangerous one: with no pin, `PolicyAcceptance` falls back to
 * trust-on-first-use for the first policy a phone sees, which is exactly the substitution
 * this pin exists to stop. It is allowed because a developer build has no production key to
 * pin, and it is announced — the release path warns below and `tools/build-release.sh`
 * refuses to hide it.
 */
val pinnedSigningKeys = (project.findProperty("pdPinnedSigningKeys") as String?)?.trim().orEmpty()
require(pinnedSigningKeys.none { it == '"' || it == '\\' || it == '$' }) {
    "pdPinnedSigningKeys may only hold keyId:base64(PEM) pairs; see tools/pinned-signing-keys.sh"
}

fun validPinnedSigningKeys(encoded: String): Boolean =
    encoded.isNotBlank() &&
        encoded.split(',').all { entry ->
            val separator = entry.indexOf(':')
            if (separator <= 0 || separator == entry.lastIndex) return@all false
            val keyId = entry.substring(0, separator)
            val payload = entry.substring(separator + 1)
            if (!keyId.matches(Regex("[A-Za-z0-9._-]{1,64}"))) return@all false
            val pem =
                runCatching {
                    String(Base64.getDecoder().decode(payload), Charsets.UTF_8)
                }.getOrNull() ?: return@all false
            if (!pem.contains("-----BEGIN PUBLIC KEY-----") ||
                !pem.contains("-----END PUBLIC KEY-----")
            ) {
                return@all false
            }
            val der =
                pem
                    .replace("-----BEGIN PUBLIC KEY-----", "")
                    .replace("-----END PUBLIC KEY-----", "")
                    .replace(Regex("\\s"), "")
            runCatching {
                KeyFactory
                    .getInstance("Ed25519")
                    .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(der)))
            }.isSuccess
        }

if (pinnedSigningKeys.isBlank()) {
    logger.warn(
        "warning: no -PpdPinnedSigningKeys: this app will trust the first policy signing key it " +
            "sees instead of refusing a key it was not built with (R12-A2-02).",
    )
}

android {
    namespace = "com.jeffers.phonediary"
    compileSdk = 37
    compileSdkMinor = 2

    // The internationalization gate: hardcoded text, a missing content description, a
    // physical direction, an undersized target and a drifted catalog fail the build rather
    // than printing a warning (see lint.xml at the root for what each one holds).
    lint {
        lintConfig = rootProject.file("lint.xml")
    }

    defaultConfig {
        applicationId = "com.jeffers.phonediary"
        minSdk = 33
        targetSdk = 36
        // §20.5: YYYYMMDDNN, strictly increasing, never reused. A rollback is a
        // higher versionCode built from an older tag, never a lower one.
        // §20.5's YYYYMMDDNN scheme is monotonic and auditable, at the cost of nearing
        // the 2.1e9 ceiling around the year 2100. A smaller scheme now would go
        // backwards against published builds, which F-Droid treats as no update at all.
        //noinspection HighAppVersionCode
        versionCode = phoneDiaryVersionCode
        versionName = "0.32.2"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Supplied at build time, never committed:
        //   ./gradlew assembleDebug -PpdSupabaseUrl=https://<ref>.supabase.co -PpdAnonKey=...
        // The default is the emulator's loopback to the local stack. A *release* build has no
        // default: `tools/build-release.sh` must pass an https URL, and this file refuses a
        // plaintext one at configuration time (R10-NET-01) rather than shipping a build whose
        // diary crosses the network in the clear.
        buildConfigField(
            "String",
            "SUPABASE_URL",
            "\"${project.findProperty("pdSupabaseUrl") ?: "http://10.0.2.2:54321"}\"",
        )
        buildConfigField(
            "String",
            "SUPABASE_ANON_KEY",
            "\"${project.findProperty("pdAnonKey") ?: ""}\"",
        )
        // Where key attestation happens (§19.3). Blank is a real state: a phone built
        // without it enrolls unattested, which the server records as `unknown` rather
        // than refusing the pairing.
        buildConfigField(
            "String",
            "PORTAL_URL",
            "\"${project.findProperty("pdPortalUrl") ?: ""}\"",
        )
        // The policy signing keys this build pins (R12-A2-02), `keyId:base64(PEM)` pairs.
        buildConfigField("String", "PINNED_SIGNING_KEYS", "\"$pinnedSigningKeys\"")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    /**
     * The release key is supplied from outside the repository
     * (~/.config/phone-diary/release.env, mode 0600). Without it the release build is
     * unsigned rather than signed with a debug key — a debug-signed APK that reaches
     * a user can never be updated, because Android will not accept a different
     * signature later.
     */
    signingConfigs {
        create("release") {
            val storePath = System.getenv("PD_RELEASE_KEYSTORE")
            if (!storePath.isNullOrBlank()) {
                storeFile = file(storePath)
                storePassword = System.getenv("PD_RELEASE_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("PD_RELEASE_KEY_ALIAS") ?: "phonediary"
                keyPassword = System.getenv("PD_RELEASE_KEYSTORE_PASSWORD")
                // §20.4: v2 and v3, never v1-only. v3 is the scheme that carries the
                // signing-certificate rotation lineage, every supported phone is API 33+
                // (minSdk 33) and therefore verifies it, and the phone's own updater
                // reads the signing block to refuse a scheme downgrade (R9-UP-01). v2 is
                // kept beside it so an older verifier outside Android still reads the APK.
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        /**
         * A device can only move between debug and release in place if both are
         * signed with the same key: same applicationId plus different signatures
         * means the installer refuses the update, and the only way forward is an
         * uninstall, which deletes the diary.
         *
         * PD_SIGN_DEBUG_WITH_RELEASE=1 makes a debug build carry the release key, so
         * a test device can move between the two without losing data. Off by default
         * because it puts the release key in the debug build path.
         */
        debug {
            val storePath = System.getenv("PD_RELEASE_KEYSTORE")
            if (System.getenv("PD_SIGN_DEBUG_WITH_RELEASE") == "1" && !storePath.isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // R10-NET-01: a release build talks only over TLS. The URL is supplied at build
            // time; refusing it here is the one check that cannot be forgotten at runtime,
            // because the APK does not exist until it passes.
            val releaseBackend = (project.findProperty("pdSupabaseUrl") as String?)?.trim().orEmpty()
            require(releaseBackend.isEmpty() || releaseBackend.startsWith("https://")) {
                "pdSupabaseUrl must be an https:// URL for a release build; got '$releaseBackend'"
            }
            // And there is no emulator default here. `defaultConfig` points at the local stack
            // because that is what a debug build talks to; a release build that inherited it
            // would ship a plaintext loopback address as its backend, which TransportSecurity
            // then refuses at runtime. An empty backend is refused too — but by a sentence that
            // says "no backend is configured", which is the truth about the build.
            val releasePortal = (project.findProperty("pdPortalUrl") as String?)?.trim().orEmpty()
            if (gradle.startParameter.taskNames.any { it.contains("Release", ignoreCase = true) }) {
                require(validPinnedSigningKeys(pinnedSigningKeys)) {
                    "pdPinnedSigningKeys must contain valid Ed25519 public-key PEM entries"
                }
                require(releasePortal.isNotBlank() && releasePortal.startsWith("https://")) {
                    "pdPortalUrl must be an https:// URL for a release build"
                }
            }
            buildConfigField("String", "PORTAL_URL", "\"$releasePortal\"")
            buildConfigField("String", "SUPABASE_URL", "\"$releaseBackend\"")
            val storePath = System.getenv("PD_RELEASE_KEYSTORE")
            if (!storePath.isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        // The visual matrix renders real Compose through Robolectric, which needs the
        // merged resources and the debug manifest (the latter supplies the empty
        // ComponentActivity `createComposeRule` launches). Without this the screenshots are
        // a blank window rather than the screen under test.
        unitTests.isIncludeAndroidResources = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

/*
 * A release build must never fall back to the debug key. `signingConfig` above is set
 * only when PD_RELEASE_KEYSTORE is present, and with it absent AGP produces an APK that
 * is *debug signed and debuggable* while carrying the release package name — which is
 * how 0.2.0 shipped: users could install it, and no later release-signed build could
 * ever update it. Failing at configuration time is the only place this cannot be missed.
 */
gradle.taskGraph.whenReady {
    val buildingRelease =
        allTasks.any {
            it.name == "assembleRelease" ||
                it.name == "bundleRelease" ||
                it.name == "packageRelease" ||
                it.name == "packageReleaseBundle"
        }
    if (buildingRelease && System.getenv("PD_RELEASE_KEYSTORE").isNullOrBlank()) {
        throw GradleException(
            "Refusing to build a release APK without PD_RELEASE_KEYSTORE. A release " +
                "built without it is signed with the debug key and is debuggable, and " +
                "no correctly signed update can replace it. Use tools/build-release.sh, " +
                "which loads ~/.config/phone-diary/release.env.",
        )
    }
}

dependencies {
    // The module graph, one direction only:
    //   :app -> :feature-admin -> :feature-guard -> :core-data -> :core-security
    //   :core-ui is a leaf the three modules above :core-data share for rendering.
    implementation(project(":core-security"))
    implementation(project(":core-data"))
    implementation(project(":core-ui"))
    implementation(project(":feature-guard"))
    implementation(project(":feature-admin"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    // Already on the app's runtime classpath (activity-compose pulls it), declared here
    // because the fold-posture reporter is the first thing to name it directly. A
    // transitive dependency used as an API is a dependency nobody declared, and Gradle's
    // dependency verification hashes the artifact either way.
    implementation(libs.androidx.window)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)

    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.unifiedpush.connector)

    // Ed25519 verification below API 33. The provider is shared by :core-security;
    // keep the app dependency explicit because the policy verifier needs it at runtime.
    implementation(libs.bouncycastle.bcprov)

    // Release 0.3 capture backends are injected into MediaCaptureController; these CameraX
    // artifacts provide the production camera implementation without putting sensor access in
    // the service lifecycle itself.
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.video)
    implementation(libs.androidx.camera.view)
    // The QR decoder behind the code scanner: pure Java, so it works on a phone
    // without Google Play Services, and its own error correction means a slightly
    // blurred photograph still reads.
    implementation(libs.zxing.core)

    testImplementation(libs.junit)
    // Robolectric's BOM asks for BC 1.86 in unit tests; keep the test classpath on the
    // verified provider used by :core-security without shipping a second app provider.
    testImplementation(libs.bouncycastle.bcprov)
    testImplementation(libs.androidx.test.core)
    // Instrumentation: the setup screen's rendering is the thing that crashed in the
    // field, and a preference-shape unit test cannot prove the screen survives it.
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.uiautomator)
    testImplementation(libs.kotlinx.coroutines.test)

    // The visual matrix (W02-34). This is the repository's only Compose *runtime* test:
    // every other UI contract is a source-level assertion because the host was thought to
    // have no way to render a composable. Robolectric 4.18 ships the native graphics
    // runtime for linux-aarch64 as well as x86_64, so the matrix records and verifies on
    // the same machine the other gates run on, and in CI. The versions are the ones this
    // AGP/Kotlin/Compose triple was built against: Robolectric's own SDK jars include API 37.
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    testImplementation(libs.roborazzi.core)
    testImplementation(libs.roborazzi.compose)
}

// Detekt judges the code that ships. Test sources carry fixture literals and long
// arrange blocks that the rules would flag forever without telling anyone anything.
detekt {
    buildUponDefaultConfig = true
    config.setFrom(files("$rootDir/config/detekt/detekt.yml"))
    source.setFrom(files("src/main/java"))
    parallel = true
}

tasks.withType<dev.detekt.gradle.Detekt>().configureEach {
    jvmTarget = "17"
    reports {
        html.required.set(true)
        markdown.required.set(true)
    }
}

/*
 * W02-34's visual matrix. Roborazzi writes and compares the golden PNGs beside the test
 * sources, so a snapshot review is part of the diff: a screen that changed appearance
 * shows the changed image in the same commit that changed the code.
 *
 * The matrix is recorded and verified on Linux, the platform CI runs it on. A golden
 * recorded on another OS would differ in font rasterisation on every image and turn the
 * gate into a rubber stamp.
 */
roborazzi {
    outputDir.set(layout.projectDirectory.dir("src/test/screenshots"))
}
