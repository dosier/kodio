package space.kodio.core.io.files.flac

import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import space.kodio.core.io.files.AudioFileReader

/** Allocation budget of the FLAC decode paths (JVM only: needs the thread MXBean). */
class FlacMemoryTest {

    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private fun allocatedBytes(block: () -> Unit): Long {
        val id = Thread.currentThread().id
        val before = threads.getThreadAllocatedBytes(id)
        block()
        return threads.getThreadAllocatedBytes(id) - before
    }

    private val frames = 320
    private val blockSize = 4096

    /** About 5 MB of PCM in 4096-sample VERBATIM frames (the size real encoders use). */
    private fun largeFlac(totalSamples: Long?): ByteArray =
        FlacFixtures.verbatimStream(frames, blockSize, totalSamples ?: (frames.toLong() * blockSize))

    private fun assertReadAllocatesAboutPcmSize(bytes: ByteArray) {
        AudioFileReader.read(bytes) // warm up class loading and JIT
        var size = 0L
        val allocated = allocatedBytes { size = AudioFileReader.read(bytes).sizeInBytes }
        assertEquals(frames.toLong() * blockSize * 4, size)
        println("FLAC read: allocated $allocated bytes for $size bytes of PCM")
        assertTrue(
            allocated < size * 3 / 2,
            "AudioFileReader.read allocated $allocated bytes for $size bytes of PCM",
        )
    }

    @Test
    fun readFromBytesAllocatesLessThanOneAndAHalfTimesPcm() {
        assertReadAllocatesAboutPcmSize(largeFlac(totalSamples = null))
    }

    @Test
    fun unknownTotalSamplesDoesNotAddCopies() {
        assertReadAllocatesAboutPcmSize(largeFlac(totalSamples = 0))
    }

    @Test
    fun readFromFileDoesNotHoldTheFile() {
        // The FLAC is about as large as its PCM (VERBATIM frames): reading it whole first would
        // allocate about twice the PCM size.
        val file = kotlin.io.path.createTempFile(suffix = ".flac").toFile()
        try {
            file.writeBytes(largeFlac(totalSamples = null))
            val reader = AudioFileReader(kotlinx.io.files.Path(file.path))
            reader.read() // warm up
            var size = 0L
            val allocated = allocatedBytes { size = reader.read().sizeInBytes }
            println("FLAC read(path): allocated $allocated bytes for $size bytes of PCM from a ${file.length()}-byte file")
            assertTrue(allocated < size * 6 / 5, "AudioFileReader(path).read allocated $allocated bytes for $size bytes of PCM")
        } finally {
            file.delete()
        }
    }

    @Test
    fun headerReadFromSourceDoesNotHoldSkippedBlocks() {
        // An 8 MiB PICTURE block between STREAMINFO and the Vorbis comments.
        val tiny = FlacFixtures.tinyFlac()
        val at = 4 + 4 + 34
        val picture = 8 shl 20
        val bytes = tiny.copyOf(at) +
            byteArrayOf(6, (picture ushr 16).toByte(), (picture ushr 8).toByte(), picture.toByte()) +
            ByteArray(picture) + tiny.copyOfRange(at, tiny.size)
        fun read() = readFlacStreamHeader(java.io.ByteArrayInputStream(bytes).asSource().buffered())
        read() // warm up
        var header: FlacStreamHeader? = null
        val allocated = allocatedBytes { header = read() }
        assertEquals(parseFlacStreamHeader(bytes).firstFrameOffset, header!!.firstFrameOffset)
        assertTrue(allocated < 1 shl 20, "readFlacStreamHeader allocated $allocated bytes past an 8 MiB picture")
    }
}
