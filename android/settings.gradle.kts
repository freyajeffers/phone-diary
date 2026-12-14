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
