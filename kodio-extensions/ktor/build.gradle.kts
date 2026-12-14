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

group = "space.kodio.extensions"

kodioPublishing {
    artifactId = "ktor"
    description = "Ktor client/server extensions for streaming Kodio AudioFlow over WebSocket"
}

kotlin {
    jvm()
    // Match kodio-core, whose JVM classes target Java 22 (FFM API); otherwise
    // jvmTest runs on whatever JDK launches Gradle and can't load them.
    jvmToolchain(22)
    android {
        namespace = "space.kodio.extensions.ktor"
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
    js { browser() }
    wasmJs { browser() }

    sourceSets {
        commonMain {
            dependencies {
                api(projects.kodio.kodioCore)
                api(libs.ktor.client.core)
                api(libs.ktor.client.websockets)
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
        jvmMain {
            dependencies {
                implementation(libs.ktor.client.cio)
            }
        }
        jvmTest {
            dependencies {
                implementation(libs.ktor.server.core)
                implementation(libs.ktor.server.cio)
                implementation(libs.ktor.server.websockets)
            }
        }
        androidMain {
            dependencies {
                implementation(libs.ktor.client.cio)
                implementation(libs.androidx.core.ktx)
            }
        }
        appleMain {
            dependencies {
                implementation("io.ktor:ktor-client-darwin:${libs.versions.ktor3.get()}")
            }
        }
        webMain {
            dependencies {
                implementation("io.ktor:ktor-client-js:${libs.versions.ktor3.get()}")
            }
        }
    }
}

// Linking the Kotlin/Native test binaries for the Ktor extension on Apple
// targets currently trips an internal Kotlin/Native compiler assertion
// ("Lowering ReturnsInsertion: phases [Autobox] are required, but not
// satisfied"), pulled in via ktor-client-darwin. The main klibs link
// fine and the JVM tests (which exercise the actual round-trip wire
// format end-to-end) cover the same code paths. Disable the test
// link/run tasks on Apple targets until upstream Kotlin/Native is happy
// with this combination.
val nativeTestTaskNames = setOf(
    "linkDebugTestMacosArm64",
    "linkDebugTestIosArm64",
    "linkDebugTestIosSimulatorArm64",
    "macosArm64Test",
    "iosSimulatorArm64Test",
)
tasks.matching { it.name in nativeTestTaskNames }.configureEach { enabled = false }
