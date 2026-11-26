pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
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

rootProject.name = "hermes-companion-app"

include(":app")
include(":core-model")
include(":core-design")
include(":domain")
include(":data-local")
include(":data-remote")
include(":feature-connect")
include(":feature-threads")
include(":feature-chat")
include(":feature-profiles")
include(":feature-gateway")
include(":feature-device")

include(":core-voice")
include(":feature-desk")
include(":desk-app")

include(":core-backend")

// Agent-neutral phone controller; Companion is an optional client.
include(":hands-engine")
include(":hands-client")
include(":hands-recorder")
include(":hands-app")
