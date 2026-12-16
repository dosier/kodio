package space.kodio.core.io.files

/** The bytes of the test resource at [path] (for example `mp3-vectors/l3-he_44khz.bit`). */
internal fun testResource(path: String): ByteArray =
    object {}.javaClass.classLoader.getResourceAsStream(path)?.use { it.readBytes() }
        ?: error("Missing test resource $path")
