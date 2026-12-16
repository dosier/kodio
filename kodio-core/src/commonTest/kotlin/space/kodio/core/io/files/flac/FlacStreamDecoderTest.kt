package space.kodio.core.io.files.flac

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import space.kodio.core.io.files.AudioFileReadError
import space.kodio.core.io.files.asUncopiedSource
import space.kodio.core.io.files.flac.FlacFixtures.pcmBytes

/**
 * The streaming engine over a [kotlinx.io.Source] must decode exactly like the whole-array
 * decode, whatever the window size: same PCM, same damage, same errors.
 */
class FlacStreamDecoderTest {

    /** Windows from the 16-byte minimum (a refill per frame header) to the default. */
    private val windows = listOf(16, 37, 256, 4096, 0)

    private class Streamed(val pcm: ByteArray, val chunks: List<ByteArray>, val damage: FlacDecoder.FlacDamage, val window: Int)

    private fun stream(bytes: ByteArray, windowBytes: Int, chunkBytes: Int = FlacDecoder.DEFAULT_CHUNK_BYTES): Streamed {
        val source = bytes.asUncopiedSource()
        val decoder = FlacStreamDecoder.open(source, readFlacStreamHeader(source), chunkBytes, windowBytes)
        val chunks = ArrayList<ByteArray>()
        while (true) chunks += decoder.nextChunk() ?: break
        val pcm = ByteArray(chunks.sumOf { it.size })
        var p = 0
        for (c in chunks) {
            c.copyInto(pcm, p)
            p += c.size
        }
        assertEquals(pcm.size.toLong(), decoder.sizeInBytes)
        return Streamed(pcm, chunks, decoder.damage(), decoder.windowSize)
    }

    private fun outcome(block: () -> Any): String = try {
        block().toString()
    } catch (e: FlacFormatException) {
        "${e::class.simpleName}: ${e.message}"
    } catch (e: FlacFormatChangeException) {
        "${e::class.simpleName}: ${e.message}"
    }

    /** Asserts every window size streams [bytes] exactly like [FlacDecoder.decode]. */
    private fun assertStreamsLikeWholeFile(name: String, bytes: ByteArray) {
        var whole: FlacDecoder.Result? = null
        val expected = outcome { FlacDecoder.decode(bytes).also { whole = it }.sizeInBytes }
        for (window in windows) {
            var streamed: Streamed? = null
            val actual = outcome { stream(bytes, window).also { streamed = it }.pcm.size.toLong() }
            assertEquals(expected, actual, "$name, window $window")
            val w = whole ?: continue
            val s = streamed!!
            assertContentEquals(w.pcmBytes(), s.pcm, "$name, window $window")
            assertEquals(w.damage.concealedRanges, s.damage.concealedRanges, "$name, window $window")
            assertEquals(w.damage.lostSyncBytes, s.damage.lostSyncBytes, "$name, window $window")
            assertEquals(w.damage.streamInfoMismatch, s.damage.streamInfoMismatch, "$name, window $window")
            assertEquals(w.chunks.map { it.size }, s.chunks.map { it.size }, "$name, window $window")
        }
    }

    private fun tinyFrames(count: Int) = List(count) { FlacFixtures.tinyFrame(it) }

    private fun corrupt(frame: ByteArray, at: Int): ByteArray =
        frame.copyOf().also { it[at] = (it[at].toInt() xor 0x55).toByte() }

    @Test
    fun streamedDecodeMatchesWholeFileDecode() {
        val block = FlacFixtures.TINY_BLOCK.toLong()
        val cases = mapOf(
            "tiny" to FlacFixtures.tinyFlac(),
            "50 tiny frames" to FlacFixtures.multiFrameTiny(50),
            "verbatim 4096" to FlacFixtures.stream(
                List(12) { n -> FlacFixtures.verbatimFrame(n, 4096) { ch, i -> (n * 31 + i * 7 + ch) and 0xFFFF } },
                totalSamples = 12L * 4096,
            ),
            "damaged frame body" to FlacFixtures.stream(
                tinyFrames(6).mapIndexed { i, f -> if (i == 3) corrupt(f, 100) else f }, totalSamples = 6 * block,
            ),
            "garbage between frames" to FlacFixtures.stream(
                tinyFrames(6).flatMapIndexed { i, f -> if (i == 2) listOf(ByteArray(700) { (it * 13).toByte() }, f) else listOf(f) },
                totalSamples = 6 * block,
            ),
            "lost header" to FlacFixtures.stream(
                tinyFrames(6).mapIndexed { i, f -> if (i == 4) corrupt(f, 1) else f }, totalSamples = 6 * block,
            ),
            "lost final frame" to FlacFixtures.stream(
                tinyFrames(6).mapIndexed { i, f -> if (i == 5) corrupt(f, 2) else f }, totalSamples = 6 * block,
            ),
            "truncated" to FlacFixtures.multiFrameTiny(8).let { it.copyOf(it.size - 77) },
            "unknown total" to FlacFixtures.stream(tinyFrames(5), totalSamples = 0),
            "too damaged" to FlacFixtures.stream(
                tinyFrames(3).mapIndexed { i, f -> if (i < 2) corrupt(f, 100) else f }, totalSamples = 3 * block,
            ),
            "format change" to FlacFixtures.stream(
                listOf(FlacFixtures.tinyFrame(0), FlacFixtures.tinyFrame(1).also {
                    it[2] = ((it[2].toInt() and 0xF0) or 5).toByte()
                    FlacFixtures.fixCrcs(it, headerLength = 6)
                }),
                totalSamples = 2 * block,
            ),
        )
        for ((name, bytes) in cases) assertStreamsLikeWholeFile(name, bytes)
    }

    @Test
    fun smallChunksAreFrameAlignedAndConcatenateToTheWholeDecode() {
        val bytes = FlacFixtures.multiFrameTiny(20)
        val streamed = stream(bytes, windowBytes = 0, chunkBytes = 1000)
        assertTrue(streamed.chunks.size > 10)
        assertTrue(streamed.chunks.all { it.size % FlacFixtures.TINY_FRAME_BYTES == 0 })
        assertContentEquals(FlacDecoder.decode(bytes).pcmBytes(), streamed.pcm)
    }

    @Test
    fun windowGrowsForFrameLargerThanStreamInfoMaxFrameSize() {
        // 65535-sample VERBATIM frames are 262 KB; STREAMINFO claims frames of at most 100 bytes,
        // so the window starts at its minimum and must grow to hold a frame.
        val block = 65535
        val bytes = FlacFixtures.stream(
            List(3) { n -> FlacFixtures.verbatimFrame(n, block) { ch, i -> (i * 3 + ch * 5 + n) and 0xFFFF } },
            totalSamples = 3L * block,
        )
        setMaxFrameSize(bytes, 100)
        val streamed = stream(bytes, windowBytes = 0)
        assertTrue(streamed.window > FlacStreamDecoder.MIN_WINDOW_BYTES, "window ${streamed.window}")
        assertTrue(streamed.window <= FlacStreamDecoder.MAX_FRAME_BYTES)
        assertTrue(streamed.damage.concealedRanges.isEmpty())
        assertContentEquals(FlacDecoder.decode(bytes).pcmBytes(), streamed.pcm)
        assertStreamsLikeWholeFile("65535-sample frames", bytes)
    }

    @Test
    fun frameLongerThanTheLimitIsDamageInBothModes() {
        // A header in sequence, then a FIXED subframe whose first Rice code never ends: 5 MB of
        // zero bits. Both modes stop reading it at MAX_FRAME_BYTES and conceal the frame.
        val tiny = FlacFixtures.tinyFrame(1)
        val header = tiny.copyOf(7) // sync and codes (4), number 1, block size byte, CRC-8
        val endless = header + byteArrayOf(0x10, 0x00, 0x00) + ByteArray(5 shl 20)
        val bytes = FlacFixtures.stream(
            listOf(FlacFixtures.tinyFrame(0), endless, FlacFixtures.tinyFrame(2), FlacFixtures.tinyFrame(3)),
            totalSamples = 4L * FlacFixtures.TINY_BLOCK,
        )
        val whole = FlacDecoder.decode(bytes)
        val block = FlacFixtures.TINY_BLOCK.toLong()
        assertEquals(listOf(block until 2 * block), whole.damage.concealedRanges)
        for (window in listOf(64, 0)) {
            val streamed = stream(bytes, window)
            assertContentEquals(whole.pcmBytes(), streamed.pcm)
            assertEquals(whole.damage.concealedRanges, streamed.damage.concealedRanges)
            assertEquals(whole.damage.lostSyncBytes, streamed.damage.lostSyncBytes)
            assertEquals(FlacStreamDecoder.MAX_FRAME_BYTES, streamed.window)
        }
    }

    @Test
    fun headerReadFromSourceMatchesArrayParser() {
        val bytes = FlacFixtures.tinyFlac()
        val source = bytes.asUncopiedSource()
        val header = readFlacStreamHeader(source)
        val expected = parseFlacStreamHeader(bytes)
        assertEquals(expected.firstFrameOffset, header.firstFrameOffset)
        assertEquals(expected.comments, header.comments)
        // The source is left at the first frame.
        assertEquals(bytes.size - expected.firstFrameOffset, source.readByteArrayCount())
    }

    @Test
    fun invalidHeaderFailsBeforeDecoding() {
        for (bytes in listOf(byteArrayOf(), "fLaC".encodeToByteArray(), FlacFixtures.tinyFlac().copyOf(20))) {
            val source = bytes.asUncopiedSource()
            try {
                openFlacStream(source, { 1000 })
                fail("expected InvalidFile for ${bytes.size} bytes")
            } catch (e: AudioFileReadError.InvalidFile) {
                assertTrue(e.message!!.startsWith("Failed to decode FLAC"), e.message)
            }
        }
    }

    private fun kotlinx.io.Source.readByteArrayCount(): Int {
        var n = 0
        while (!exhausted()) {
            readByte()
            n++
        }
        return n
    }

    /** Sets STREAMINFO's maximum frame size (24 bits after min/max block and min frame size). */
    private fun setMaxFrameSize(bytes: ByteArray, size: Int) {
        val at = 8 + 7
        bytes[at] = (size ushr 16).toByte()
        bytes[at + 1] = (size ushr 8).toByte()
        bytes[at + 2] = size.toByte()
    }
}
