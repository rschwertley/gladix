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
    // [2026-12-23] Tells Gradle where to download the JDK 17 that jvmToolchain(17) asks for in app, common and
    // deezer-extension, if the PC has none. Without it, using a JDK Gradle once downloaded is an error in Gradle 10.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

@Suppress("UnstableApiUsage")
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}

rootProject.name = "Echo"
include(":app")
include(":common")
include(":deezer-extension")
project(":deezer-extension").projectDir = file("deezer-extension/ext")
