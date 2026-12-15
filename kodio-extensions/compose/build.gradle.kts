@file:OptIn(ExperimentalWasmDsl::class)

import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidKotlinMultiplatformLibrary)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    id("kodio-publish-convention")
    id("kodio-dokka-convention")
}

group = "space.kodio.extensions"

kodioPublishing {
    artifactId = "compose"
    description = "Compose UI components for Kodio audio library"
}

kotlin {
    jvm()
    // Match kodio-core, whose JVM classes target Java 22 (FFM API); otherwise
    // jvmTest runs on whatever JDK launches Gradle and can't load them.
    jvmToolchain(22)
    android {
        namespace = "space.kodio.extensions.compose"
        compileSdk = libs.versions.android.compileSdk.get().toInt()
        minSdk = libs.versions.android.minSdk.get().toInt()
        @OptIn(ExperimentalKotlinGradlePluginApi::class)
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_11)
        }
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
                // Project Libraries
                // Playback and waveform only: no kodio-recording, so a playback-only
                // app links no microphone API. RecorderState lives in compose-recording.
                // api: PlayerState and waveformPeaks expose AudioRecording and AudioError.
                api(projects.kodio.kodioCore)
                // Compose Libraries
                implementation(libs.compose.ui)
                implementation(libs.compose.foundation)
                implementation(libs.compose.components.resources)
                implementation(libs.compose.components.uiToolingPreview)
            }
        }
        commonTest {
            dependencies {
                implementation(libs.kotlin.test)
                implementation(libs.kotlinx.coroutines.test)
                implementation(libs.compose.ui.test)
            }
        }
        jvmTest {
            dependencies {
                // Skiko runtime needed for Compose UI tests on JVM
                implementation(compose.desktop.currentOs)
            }
        }
        androidMain {
            dependencies {
                implementation(libs.androidx.core.ktx)
            }
        }
        webMain {
            dependencies {
                implementation(libs.kotlin.browser.v202575)
            }
        }
    }
}

// Compose UI tests (`runComposeUiTest`) only have a working harness on
// the JVM target in this matrix:
//   * `jsBrowserTest` / `wasmJsBrowserTest`: fail with a ReferenceError
//     sourced from karma+webpack-generated commons.js (43/43 tests).
//   * `testDebugUnitTest` / `testReleaseUnitTest` (Android unit tests on
//     the host JVM): blow up with NullPointerException because the
//     Android stub runtime does not implement the Compose UI test
//     environment.
// Keep the commonTest sources unchanged so these tests still run under
// `:kodio-extensions:compose:jvmTest`, but disable the broken browser
// and Android unit-test tasks until upstream Compose Multiplatform
// support stabilises. Tracked in GitHub issues #12 / #14 follow-ups.
tasks.matching {
    it.name == "jsBrowserTest" ||
        it.name == "wasmJsBrowserTest" ||
        // CMP 1.12+ pre-flight check for the (disabled) browser UI tests.
        it.name == "checkComposeUiTestConfigurationForJs" ||
        it.name == "checkComposeUiTestConfigurationForWasmJs" ||
        it.name == "testDebugUnitTest" ||
        it.name == "testReleaseUnitTest"
}.configureEach { enabled = false }

// Compose ui-uikit (CMP 1.11) references iOS 26 SDK symbols (e.g. UIViewLayoutRegion)
// that are unavailable in CI's Xcode toolchain, so linking the Apple test
// binaries fails. These modules have no real Kotlin/Native tests (Compose UI
// tests only run on the JVM target), so disable the Apple native test tasks.
val appleNativeTestTaskNames = setOf(
    "linkDebugTestMacosArm64",
    "linkDebugTestIosArm64",
    "linkDebugTestIosSimulatorArm64",
    "macosArm64Test",
    "iosSimulatorArm64Test",
)
tasks.matching { it.name in appleNativeTestTaskNames }.configureEach { enabled = false }

// compose-recording calls compose's @InternalKodioApi calculateRmsAmplitude, so it
// only works against the compose it was built with. compose-recording already
// requires that compose; this constraint makes compose pull compose-recording up
// to its own version too, so whichever of the two a consumer bumps, Gradle
// resolves both to one version. A playback-only app without compose-recording
// is unaffected: a constraint adds nothing to the graph on its own.
dependencies {
    constraints {
        add("commonMainApi", "space.kodio.extensions:compose-recording:${property("kodio.version")}")
    }
}
