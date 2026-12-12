plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jlleitschuh.gradle.ktlint")
    id("dev.detekt")
}

/*
 * The design system: the palette, the five appearance modes, the type and spacing
 * scales, motion tokens, the component kit, and the copy the kit renders.
 *
 * It has no dependency of its own, on purpose. A kit that can reach into the guard or
 * the API stops being a kit — every screen would then be free to arrive with its own
 * notion of what a card or a floor of 48dp is. The rule this module enforces is that
 * the app, the guard and the admin receiver all draw from the same vocabulary, and that
 * vocabulary cannot see any of them.
 *
 * The resources live here rather than in :app for the same reason: a library cannot
 * reference an app's resources, so the strings and icons a component draws have to
 * belong to the component.
 */
android {
    namespace = "com.jeffers.phonediary.ui"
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
    implementation("androidx.compose.ui:ui:1.13.0")
    implementation("androidx.compose.foundation:foundation:1.13.0")
    implementation("androidx.compose.material3:material3:1.5.0")
    implementation("androidx.compose.runtime:runtime:1.13.0")
    implementation("androidx.compose.animation:animation:1.13.0")
}
