plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("org.jlleitschuh.gradle.ktlint")
    id("dev.detekt")
}

/*
 * What the phone knows and how it talks: the enrollment record, the policy and event
 * stores, the HTTP client, the sync envelope, and the text helpers the guard reads
 * with.
 *
 * The rule this module exists to enforce is that persistence and transport do not know
 * what a screen is. Everything that needs to *orchestrate* two features — applying a
 * parent's command (which touches the guard, the backup, and the notifier at once) or
 * pairing a phone — lives above this module, not inside it.
 */
android {
    namespace = "com.jeffers.phonediary.data"
    compileSdk = 37
    compileSdkMinor = 2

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
    implementation(project(":core-security"))

    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
}
