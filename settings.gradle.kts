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

rootProject.name = "android-telegram-uploader-native"

include(":app")
include(":core:common")
include(":core:database")
include(":core:network")
include(":core:storage")
include(":core:ui")
include(":domain:model")
include(":domain:upload")
include(":domain:usecase")
include(":data:media")
include(":data:telegram")
include(":data:repository")
include(":feature:dashboard")
include(":feature:library")
include(":feature:queue")
include(":feature:history")
include(":feature:recovery")
include(":feature:authentication")
include(":feature:settings")
