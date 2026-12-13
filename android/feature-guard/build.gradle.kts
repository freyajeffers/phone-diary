plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("org.jlleitschuh.gradle.ktlint")
    id("dev.detekt")
}

/*
 * The guard: the accessibility service that enforces what a parent set, the limits
 * watchdog that says when enforcement is off, the pause and bonus ledgers, and the block
 * screen a child sees.
 *
 * Why it is its own module: this is the code that runs when the app is not open, and it
 * must be reason about-able without the onboarding screens, the self-updater, or the
 * network. It depends on what the phone stores and on the kit it draws with — nothing
 * above it.
 *
 * Two things it needs and cannot own — suspending a package as Device Owner, and asking
 * the sync engine for an immediate pass — arrive through the bridges in this module
 * (`DeviceOwner`, `Syncs`), which the app installs once at process start. That is what
 * keeps the arrow pointing one way.
 */
android {
    namespace = "com.jeffers.phonediary.guard"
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
        compose = true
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
    implementation(project(":core-ui"))

    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.compose.ui:ui:1.13.0")
    implementation("androidx.compose.foundation:foundation:1.13.0")
    implementation("androidx.compose.material3:material3:1.5.0")
    implementation("androidx.compose.runtime:runtime:1.13.0")
    implementation("androidx.compose.animation:animation:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
}
