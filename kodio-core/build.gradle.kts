@file:OptIn(ExperimentalWasmDsl::class)

import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kotlinJsPlainObjects)
    alias(libs.plugins.androidKotlinMultiplatformLibrary)
    id("kodio-publish-convention")
    id("kodio-dokka-convention")
}

group = "space.kodio"

kodioPublishing {
    artifactId = "core"
    description = "A multiplatform library for audio playback, formats and file I/O"
}

kotlin {
    jvm()
    // JDK 22 finalized the Foreign Function and Memory API (JEP 454) used by the
    // native macOS path. Building on 22+ compiles those calls as a final (non-preview)
    // API. Consumers of the jvm artifact therefore need a Java 22+ runtime.
    jvmToolchain(22)
    android {
        namespace = "space.kodio.core"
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
    listOf(
        macosArm64()
    ).forEach { macosTarget ->
        macosTarget.binaries.executable {
            entryPoint = "main"  // Change to "main" for full recording+playback test
        }
    }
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
            languageSettings.optIn("kotlin.experimental.ExperimentalObjCRefinement")
        }
        commonMain {
            dependencies {
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.kotlinx.io)
                api(libs.bignum)
            }
        }
        commonTest {
            dependencies {
                implementation(libs.kotlin.test)
                implementation(libs.kotlinx.coroutines.test)
            }
        }
        webMain {
            dependencies {
                implementation(libs.kotlin.browser.v202575)
            }
        }
    }
}

// recording calls core's @InternalKodioApi helpers, some of them inline, so it
// only works against the core it was built with. recording already requires
// that core; this constraint makes core pull recording up to its own version
// too, so whichever of the two a consumer bumps, Gradle resolves both to one
// version.
dependencies {
    constraints {
        add("commonMainApi", "space.kodio:recording:${property("kodio.version")}")
    }
}

val nativeLibsDir = "space/kodio/core/natives"
val nativeProcessingProject = project(":kodio-native:audio-processing")

// macOS native targets can only be cross-compiled on macOS hosts. On Linux/Windows
// CI we still want jvmTest / publishing to work without dragging in (and failing)
// the macOS dylib build. Skip those dependencies & copy steps when off-host.
// See: https://github.com/dosier/kodio/issues/15
val isMacOsHost = org.gradle.internal.os.OperatingSystem.current().isMacOsX

tasks.named<Copy>("jvmProcessResources") {
    if (isMacOsHost) {
        dependsOn(nativeProcessingProject.tasks.named("macosArm64Binaries"))
    }

    fun processing(target: String) =
        nativeProcessingProject.layout.buildDirectory.dir("bin/$target/audioprocessingReleaseShared")

    if (isMacOsHost) {
        from(processing("macosArm64")) {
            include("libaudioprocessing.dylib")
            into("$nativeLibsDir/macos-aarch64")
        }
    }
}

// Memory tests measure retained heap as most desktop apps see it: G1 with 1 MB regions (heaps
// under 4 GB), where any array of 512 KiB or more is a "humongous" object with its own regions.
tasks.named<Test>("jvmTest") {
    jvmArgs("-XX:+UseG1GC", "-XX:G1HeapRegionSize=1m")
}
