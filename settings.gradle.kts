pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "openbot-satellite-android"

include(
    ":app",
    ":core:contracts",
    ":feature:ambient-ui",
    ":feature:kiosk",
    ":feature:voice-local",
    ":feature:protocol-ha",
    ":feature:protocol-openbot"
)
