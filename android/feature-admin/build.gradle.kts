plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("org.jlleitschuh.gradle.ktlint")
    id("dev.detekt")
}

/*
 * The administrator: what this app may do once a family makes it the phone's Device Owner.
 *
 * Why it is its own module rather than part of the guard: being a Device Owner is a role,
 * not an enforcement path. The guard enforces a limit the moment a window changes and must
 * work on an ordinary install; this module holds the writes that only exist when the phone
 * was provisioned on purpose — suspending a package, blocking an uninstall, pinning DNS,
 * restoring the system apps a device-owner policy stripped. Keeping the two apart is what
 * lets the guard be reasoned about without a DevicePolicyManager in scope, and what keeps
 * "what an ordinary install does" honest: on an ordinary install none of this code runs.
 *
 * The two hard dependencies that made this the awkward corner of the split are resolved
 * here, not by a cycle:
 *
 * - the guard declares `DeviceOwnerActions`, and `AdminDeviceOwnerActions` implements it;
 * - the self-updater lives above this module, so its status is read from `:core-data`
 *   (persisted state belongs there) and its schedule is requested through the `Updates`
 *   bridge the guard already declares.
 */
android {
    namespace = "com.jeffers.phonediary.admin"
    compileSdk = 37
    compileSdkMinor = 2

    // The internationalization gate: hardcoded text, a missing content description, a
    // physical direction, an undersized target and a drifted catalog fail the build rather
    // than printing a warning (see lint.xml at the root for what each one holds).
    lint {
        lintConfig = rootProject.file("lint.xml")
    }

    defaultConfig {
        minSdk = 33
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
    implementation(project(":core-data"))
    implementation(project(":core-security"))
    implementation(project(":feature-guard"))

    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
}
