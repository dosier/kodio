rootProject.name = "kodio"

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

pluginManagement {
    includeBuild("build-logic")
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}


include(":kodio-benchmark")
include(":kodio-core")
include(":kodio-extensions:compose")
include(":kodio-extensions:compose-recording")
include(":kodio-extensions:compose-material3")
include(":kodio-extensions:compose-material3-recording")
include(":kodio-extensions:ktor")
include(":kodio-extensions:transcription")
include(":kodio-native:audio-permissions")
include(":kodio-native:audio-processing")
include(":kodio-recording")
include(":kodio-sample-app")
include(":kodio-sample-app-android")
