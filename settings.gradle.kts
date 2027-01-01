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

rootProject.name = "WearDo"

include(":shared:model")
include(":shared:caldav")
include(":shared:data")
include(":shared:sync")
include(":mobile")
include(":mobile:feature")
include(":wear")
include(":wear:feature")

project(":shared:model").projectDir = file("shared/model")
project(":shared:caldav").projectDir = file("shared/caldav")
project(":shared:data").projectDir = file("shared/data")
project(":shared:sync").projectDir = file("shared/sync")
project(":mobile").projectDir = file("WearDoCompanion/app")
project(":mobile:feature").projectDir = file("WearDoCompanion/feature")
project(":wear").projectDir = file("WearDoWatch/app")
project(":wear:feature").projectDir = file("WearDoWatch/feature")
