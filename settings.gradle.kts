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
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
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
include(":e2e")
include(":e2e:core")
include(":e2e:mobile")
include(":e2e:wear")
include(":e2e:crossapp")

project(":shared:model").projectDir = file("shared/model")
project(":shared:caldav").projectDir = file("shared/caldav")
project(":shared:data").projectDir = file("shared/data")
project(":shared:sync").projectDir = file("shared/sync")
project(":mobile").projectDir = file("WearDoCompanion/app")
project(":mobile:feature").projectDir = file("WearDoCompanion/feature")
project(":wear").projectDir = file("WearDoWatch/app")
project(":wear:feature").projectDir = file("WearDoWatch/feature")
project(":e2e").projectDir = file("e2e")
project(":e2e:core").projectDir = file("e2e/core")
project(":e2e:mobile").projectDir = file("e2e/mobile")
project(":e2e:wear").projectDir = file("e2e/wear")
project(":e2e:crossapp").projectDir = file("e2e/crossapp")
