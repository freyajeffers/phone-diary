plugins {
    id("com.android.library")
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.detekt)
}

/*
 * The design system: the palette, the five appearance modes, the type and spacing
 * scales, motion tokens, the component kit, and the copy the kit renders.
 *
 * It has no dependency of its own, on purpose. A kit that can reach into the guard or
 * the API stops being a kit — every screen would then be free to arrive with its own
 * notion of what a card or a floor of 48dp is. The rule this module enforces is that
 * the app, the guard and the admin receiver all draw from the same vocabulary, and that
 * vocabulary cannot see any of them. The one exception is the preview tooling: it is an
 * authoring dependency, every app already carries it, and it reaches no screen at runtime.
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
        minSdk = 33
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
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.runtime)
    implementation(libs.androidx.compose.animation)
    // Previews for the accessibility primitives. An authoring dependency, not a runtime one:
    // the app already carries the artifact, and nothing on a screen calls into it.
    implementation(libs.androidx.compose.ui.tooling.preview)
}
