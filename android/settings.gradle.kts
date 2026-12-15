pluginManagement {
    resolutionStrategy {
        eachPlugin {
            if (requested.id.id == "io.github.takahirom.roborazzi") {
                // The plugin marker intermittently disappears from isolated CI caches;
                // resolve the pinned implementation module directly instead.
                useModule(
                    "io.github.takahirom.roborazzi:roborazzi-gradle-plugin:${requested.version}",
                )
            }
        }
    }
    repositories {
        google()
        // Mirrors avoid Maven Central 429s on shared CI runners; verification-metadata.xml
        // still enforces SHA-256 checksums for every artifact.
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2") }
        maven { url = uri("https://maven-central-eu.storage-download.googleapis.com/maven2") }
        mavenCentral()
        gradlePluginPortal {
            content {
                // Kotlin plugin marker POMs differ byte-for-byte between Maven Central
                // and the Gradle Plugin Portal; resolve Kotlin strictly from mavenCentral().
                excludeGroupAndSubgroups("org.jetbrains.kotlin")
            }
        }
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2") }
        maven { url = uri("https://maven-central-eu.storage-download.googleapis.com/maven2") }
        mavenCentral()
    }
}

rootProject.name = "phone-diary"
include(":core-security")
include(":core-data")
include(":core-ui")
include(":feature-guard")
include(":feature-admin")
include(":app")
