pluginManagement {
    repositories {
        google()
        // Google-hosted Maven Central mirror: reduces failures when Maven Central
        // rate-limits GitHub Actions runners (HTTP 429).
        maven {
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Keep the mirror before Maven Central so Gradle tries it first.
        maven {
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
    }
}
rootProject.name = "AEmulator-Plus"
include(":app")
