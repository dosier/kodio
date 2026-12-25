package space.kodio.core

import space.kodio.core.util.namedLogger
import java.io.File

private val logger = namedLogger("NativeLibLoader")

@InternalKodioApi
fun extractNativeLibraryFromJar(
    name: String,
    anchor: Class<*>,
    resourceRoot: String = "/space/kodio/core",
): String? {
    val osName = System.getProperty("os.name").lowercase()
    val osArch = System.getProperty("os.arch").lowercase()

    val (libPath, libName) = when {
        "mac" in osName -> {
            val arch = if (osArch == "aarch64") "macos-aarch64" else "macos-x86-64"
            "natives/$arch/lib$name.dylib" to "lib$name.dylib"
        }

        "windows" in osName && osArch == "amd64" -> {
            "natives/windows-x86-64/$name.dll" to "$name.dll"
        }

        else -> null to null
    }

    if (libPath == null || libName == null) {
        logger.warn { "Native library $name not supported on this platform: $osName ($osArch)" }
        return null
    }

    try {
        // The resource path must be absolute from the JAR root
        val fullResourcePath = "$resourceRoot/$libPath"
        val resourceStream = anchor.getResourceAsStream(fullResourcePath)
            ?: throw UnsatisfiedLinkError("Cannot find native library in JAR at: $fullResourcePath")

        val tempFile = File.createTempFile("lib", libName)
        tempFile.deleteOnExit()

        resourceStream.use { input -> tempFile.outputStream().use { it.write(input.readBytes()) } }

        return tempFile.absolutePath
    } catch (e: Throwable) {
        logger.error(e) { "Failed to extract native library: ${e.message}" }
    }

    return null
}

/** Extracts and loads one of kodio-core's own native libraries. */
@Suppress("UnsafeDynamicallyLoadedCode")
internal fun loadNativeLibraryFromJar(name: String): Boolean {
    val path = extractNativeLibraryFromJar(name, NativeMacosLib::class.java) ?: return false
    return try {
        System.load(path)
        true
    } catch (e: Throwable) {
        logger.error(e) { "Failed to load native library: ${e.message}" }
        false
    }
}
