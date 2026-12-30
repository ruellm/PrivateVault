pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    plugins {
        id("com.android.application") version "8.9.3"
        // Kotlin 2.4: the Google ID library 1.2.1 is compiled with Kotlin 2.4
        // and the 2.1 compiler refuses its metadata (docs/PHASE5A_DESIGN.md 2.3).
        id("org.jetbrains.kotlin.android") version "2.4.21"
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "PrivateVault"
include(":app")
