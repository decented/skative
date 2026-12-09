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

rootProject.name = "skative"
include(":protocol")
include(":core")
include(":app")

// The git submodule pins the unpublished SDK; initialise it with
// git submodule update --init before building a fresh checkout.
includeBuild("third_party/signet-contacts-kotlin")
