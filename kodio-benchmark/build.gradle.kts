@file:OptIn(ExperimentalWasmDsl::class)

import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kotlinxBenchmark)
    alias(libs.plugins.kotlinAllopen)
}

group = "space.kodio"
version = property("kodio.version").toString()

kotlin {
    jvm()
    // Match kodio-core, whose JVM classes target Java 22 (FFM API); otherwise
    // jvmTest runs on whatever JDK launches Gradle and can't load them.
    jvmToolchain(22)

    sourceSets {
        commonMain {
            dependencies {
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.kotlinx.benchmark.runtime)
                implementation(projects.kodio.kodioCore)
            }
        }
    }
}

benchmark {
    targets {
        register("jvm")
    }
    configurations {
        named("main") {
            warmups = 3
            iterations = 5
            iterationTime = 1
            iterationTimeUnit = "s"
        }
    }
}

allOpen {
    annotation("org.openjdk.jmh.annotations.State")
}
