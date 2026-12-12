plugins {
    id("com.android.library")
    id("org.jlleitschuh.gradle.ktlint")
    id("dev.detekt")
}

/*
 * The cryptographic core: the device's key material, the Ed25519 verifier for signed
 * policy, and the trusted clock that decides whether a signature is fresh.
 *
 * This module has no dependencies of its own beyond Bouncy Castle. That is the point of
 * it: everything above can be reasoned about without an Android lifecycle, and nothing
 * below can import its way back up into the app.
 */
android {
    namespace = "com.jeffers.phonediary.security"
    compileSdk = 37
    compileSdkMinor = 2

    // The internationalization gate: hardcoded text, a missing content description, a
    // physical direction, an undersized target and a drifted catalog fail the build rather
    // than printing a warning (see lint.xml at the root for what each one holds).
    lint {
        lintConfig = rootProject.file("lint.xml")
    }

    defaultConfig {
        minSdk = 31
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(files("$rootDir/config/detekt/detekt.yml"))
    source.setFrom(files("src/main/java"))
    parallel = true
}

tasks.withType<dev.detekt.gradle.Detekt>().configureEach {
    jvmTarget = "17"
}

dependencies {
    // Ed25519 verification below API 33: the platform provider only gained it in
    // Android 13 and minSdk stays 31, so the verifier carries its own provider.
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
}
