plugins {
    id("com.android.library")
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.detekt)
    alias(libs.plugins.ksp)
}

/*
 * What the phone knows and how it talks: the enrollment record, the encrypted local
 * store (queue, policy and receipt), the HTTP client, the sync envelope, and the text
 * helpers the guard reads with.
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

/*
 * Room's schema JSON is committed, not generated at release time. A version 2 will need
 * to prove what version 1 looked like, and the only trustworthy copy of that is the one
 * in the repository beside the migration test.
 */
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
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

    // The local store. Room generates the DAO implementations at build time through KSP;
    // SQLCipher supplies the encrypted page layer underneath Room's own SQLite
    // abstraction, so the DAOs never know the database is encrypted.
    // `api`, not `implementation`: [DiaryDatabase] hands out a `RoomDatabase` subtype and
    // `open` takes a `SupportSQLiteOpenHelper.Factory`, so both types are part of this
    // module's surface and a consumer that names a database needs them to compile.
    api(libs.androidx.room.runtime)
    ksp(libs.androidx.room.compiler)
    implementation(libs.sqlcipher.android)

    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
}
