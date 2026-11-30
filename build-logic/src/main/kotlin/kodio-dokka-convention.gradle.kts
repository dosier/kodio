/**
 * Applies the Dokka Gradle plugin to Kodio library modules.
 *
 * Root project aggregation is configured in the root build.gradle.kts.
 */
plugins {
    id("org.jetbrains.dokka")
}

dokka {
    dokkaSourceSets.configureEach {
        suppressAnnotatedWith.add("space.kodio.core.InternalKodioApi")
    }
}
