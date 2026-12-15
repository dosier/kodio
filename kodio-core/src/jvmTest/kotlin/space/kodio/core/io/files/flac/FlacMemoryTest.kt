package space.kodio.core.io.files.flac

import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import space.kodio.core.io.files.AudioFileReader

/** Allocation budget of the whole-file FLAC decode path (JVM only: needs the thread MXBean). */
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
    private fun largeFlac(totalSamples: Long?): ByteArray {
        val bytes = FlacFixtures.stream(
            List(frames) { n -> FlacFixtures.verbatimFrame(n, blockSize) { ch, i -> (n * 31 + i * 7 + ch) and 0xFFFF } },
            totalSamples = 0,
        )
        FlacFixtures.setTotalSamples(bytes, totalSamples ?: (frames.toLong() * blockSize))
        return bytes
    }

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
}
