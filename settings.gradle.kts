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

rootProject.name = "hermes-companion"

include(
    ":app",
    ":core-backend",
    ":core-design",
    ":core-model",
    ":core-voice",
    ":data-local",
    ":data-remote",
    ":domain",
    ":feature-chat",
    ":feature-connect",
    ":feature-device",
    ":feature-gateway",
    ":feature-profiles",
    ":feature-threads",
    ":hands-client",
)
