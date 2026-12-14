pluginManagement {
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
