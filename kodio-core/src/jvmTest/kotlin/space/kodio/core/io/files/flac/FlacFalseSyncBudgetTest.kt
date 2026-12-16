package space.kodio.core.io.files.flac

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTimedValue
import space.kodio.core.io.files.flac.FlacFixtures.pcmBytes

/**
 * Crafted false syncs must not cost a full frame body each (JVM only: a wall-clock bound, with a
 * wide margin, is the observable symptom).
 */
class FlacFalseSyncBudgetTest {

    /**
     * A 9-byte unit: a frame header that passes CRC-8 (65535-sample block, stereo, rate and depth
     * from STREAMINFO, frame number 0) followed by a VERBATIM subframe header. Decoding its body
     * would read 65535 x 2 x 16 bits of whatever follows.
     */
    private fun falseSync(): ByteArray {
        val header = byteArrayOf(0xFF.toByte(), 0xF8.toByte(), 0x70, 0x10, 0x00, 0xFF.toByte(), 0xFE.toByte())
        return header + byteArrayOf(crc8(header, 0, header.size).toByte(), 0x02)
    }

    @Test
    fun packedFalseSyncsAreSkippedWithinAReadBudget() {
        val frame = FlacFixtures.constantFrame(0, blockSize = 4096, channels = 2, value = 5)
        val unit = falseSync()
        val copies = 100_000 // about 900 KB; without a budget each one reads a ~131 KB body
        val bytes = FlacFixtures.stream(listOf(frame) + List(copies) { unit }, totalSamples = 4096)
        val clean = FlacDecoder.decode(FlacFixtures.stream(listOf(frame), totalSamples = 4096)).pcmBytes()

        val (pcm, took) = measureTimedValue { FlacDecoder.decode(bytes).pcmBytes() }
        assertContentEquals(clean, pcm)
        assertTrue(took < 5.seconds, "whole-array decode took $took")
    }
}
