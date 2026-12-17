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

rootProject.name = "AgentCore"
include(":app")
include(":core:domain")
include(":core:mvi")
include(":core:engine-rpc")
include(":core:proot")
include(":core:data")

include(":prootkit")
project(":prootkit").projectDir = file("third_party/prootkit/prootkit")
include(":prootkit-terminal")
project(":prootkit-terminal").projectDir = file("third_party/prootkit/prootkit-terminal")
