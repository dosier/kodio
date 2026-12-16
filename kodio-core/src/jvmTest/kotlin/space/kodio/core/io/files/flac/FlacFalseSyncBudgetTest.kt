package space.kodio.core.io.files.flac

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime
import kotlin.time.measureTimedValue
import kotlinx.io.Buffer
import space.kodio.core.io.files.flac.FlacFixtures.pcmBytes

/**
 * Crafted false syncs, and crafted frames that fail to decode, must not cost a full frame body each
 * (JVM only: a wall-clock bound is the observable symptom).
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

        val (streamed, streamTook) = measureTimedValue {
            val source = Buffer().apply { write(bytes) }
            val decoder = FlacStreamDecoder.open(source, readFlacStreamHeader(source), chunkBytes = 1 shl 16)
            val out = java.io.ByteArrayOutputStream()
            while (true) out.write(decoder.nextChunk() ?: break)
            out.toByteArray()
        }
        assertContentEquals(clean, streamed)
        assertTrue(streamTook < 5.seconds, "streaming decode took $streamTook")
    }

    /**
     * Packed 8-byte units that each pass CRC-8 and are next in sequence (4096-sample stereo
     * frames numbered from 128), so each is concealed through a trusted header. Each one's first
     * subframe is VERBATIM, which reads 8 KiB past all later units; its second subframe header
     * then lands on a 0x10 byte (FIXED order 0, Rice), and a residual of zero bytes reads unary
     * codes up to the end of the data. Failed trusted decodes share the budget of all failed
     * decodes, so once it is spent each unit reads only its 16 KiB VERBATIM size.
     */
    @Test
    fun packedTrustedHeadersThatFailAreReadWithinABudget() {
        val units = 1000
        val unitBytes = 8
        val header = FlacFixtures.tinyHeader()
        val tail = 48 shl 20
        val bytes = header.copyOf(header.size + units * unitBytes + 2 * 4096 + units * unitBytes + tail)
        for (k in 0 until units) {
            val frameHeader = byteArrayOf(0xFF.toByte(), 0xF8.toByte(), 0xC0.toByte(), 0x10) + FlacFixtures.codedNumber(128 + k)
            val unit = frameHeader + byteArrayOf(crc8(frameHeader, 0, frameHeader.size).toByte(), 0x02)
            check(unit.size == unitBytes)
            unit.copyInto(bytes, header.size + k * unitBytes)
            // Second subframe header: right after this unit's 8 KiB VERBATIM first subframe.
            bytes[header.size + k * unitBytes + unitBytes + 2 * 4096] = 0x10
        }

        // Five decodes take about 0.3 s. Capping each failed frame at 4 MiB without the shared
        // budget reads about 1000 x 4 MiB per decode, about 4 s for five; with no cap, 1000 x 48 MiB.
        // Several decodes keep JIT warm-up from deciding the bound.
        val took = measureTime {
            repeat(5) { assertFailsWith<FlacFormatException> { FlacDecoder.decode(bytes) } }
        }
        assertTrue(took < 2.seconds, "five whole-array decodes took $took")

        val streamTook = measureTime {
            repeat(5) {
                val source = Buffer().apply { write(bytes) }
                val decoder = FlacStreamDecoder.open(source, readFlacStreamHeader(source), chunkBytes = 1 shl 16)
                assertFailsWith<FlacFormatException> { while (decoder.nextChunk() != null) Unit }
            }
        }
        assertTrue(streamTook < 2.seconds, "five streaming decodes took $streamTook")
    }
}
