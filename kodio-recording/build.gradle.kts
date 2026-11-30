@file:OptIn(ExperimentalWasmDsl::class)

import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidKotlinMultiplatformLibrary)
    id("kodio-publish-convention")
    id("kodio-dokka-convention")
}

group = "space.kodio"

kodioPublishing {
    artifactId = "recording"
    description = "Audio recording for the Kodio multiplatform audio library"
}

kotlin {
    jvm()
    jvmToolchain(22)
    androidLibrary {
        namespace = "space.kodio.recording"
        compileSdk = libs.versions.android.compileSdk.get().toInt()
        minSdk = libs.versions.android.minSdk.get().toInt()
        @OptIn(ExperimentalKotlinGradlePluginApi::class)
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_11)
        }
        withHostTest {}
    }
    iosArm64()
    iosSimulatorArm64()
    macosArm64()
    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    applyDefaultHierarchyTemplate {
        common {
            group("web") {
                withJs()
                withWasmJs()
            }
        }
    }
    js {
        browser()
    }
    wasmJs {
        browser()
    }

    sourceSets {
        all {
            languageSettings.optIn("space.kodio.core.InternalKodioApi")
        }
        commonMain {
            dependencies {
                api(projects.kodio.kodioCore)
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.kotlinx.io)
            }
        }
        commonTest {
            dependencies {
                implementation(libs.kotlin.test)
                implementation(libs.kotlinx.coroutines.test)
            }
        }
        androidMain {
            dependencies {
                implementation(libs.androidx.core.ktx)
            }
        }
        @Suppress("unused")
        val webMain by getting {
            dependencies {
                implementation(libs.kotlin.browser.v202575)
            }
        }
    }
}

val nativeLibsDir = "space/kodio/recording/natives"
val nativePermissionsProject = project(":kodio-native:audio-permissions")

// macOS native targets can only be cross-compiled on macOS hosts. On Linux/Windows
// CI we still want jvmTest / publishing to work without dragging in (and failing)
// the macOS dylib build. Skip those dependencies & copy steps when off-host.
// See: https://github.com/dosier/kodio/issues/15
val isMacOsHost = org.gradle.internal.os.OperatingSystem.current().isMacOsX
val isWindowsHost = org.gradle.internal.os.OperatingSystem.current().isWindows

tasks.named<Copy>("jvmProcessResources") {
    if (isMacOsHost) {
        dependsOn(nativePermissionsProject.tasks.named("macosArm64Binaries"))
    }
    if (isWindowsHost) {
        dependsOn(nativePermissionsProject.tasks.named("mingwX64Binaries"))
    }

    fun permissions(target: String) =
        nativePermissionsProject.layout.buildDirectory.dir("bin/$target/audiopermissionsReleaseShared")

    if (isMacOsHost) {
        from(permissions("macosArm64")) {
            include("libaudiopermissions.dylib")
            into("$nativeLibsDir/macos-aarch64")
        }
    }
    if (isWindowsHost) {
        from(permissions("mingwX64")) {
            include("audiopermissions.dll")
            into("$nativeLibsDir/windows-x86-64")
        }
    }
}
