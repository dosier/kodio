package space.kodio.core.io.files.flac

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.RawSource
import kotlinx.io.buffered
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

    /** Chunks [decoder] returns before it throws, and what it throws (null if it ends normally). */
    private fun drainUntilError(decoder: FlacStreamDecoder): Pair<ByteArray, Throwable?> {
        val chunks = ArrayList<ByteArray>()
        val error = try {
            while (true) chunks += decoder.nextChunk() ?: break
            null
        } catch (e: Throwable) {
            e
        }
        val pcm = ByteArray(chunks.sumOf { it.size })
        var p = 0
        for (c in chunks) {
            c.copyInto(pcm, p)
            p += c.size
        }
        return pcm to error
    }

    @Test
    fun pcmBeforeAMidChunkErrorIsReturnedBeforeTheError() {
        // Each case fails partway through a 1000-byte chunk. The PCM decoded before the error
        // (here not a whole number of chunks) must all come out first; the error follows, and
        // stays: every later call throws it again.
        val block = FlacFixtures.TINY_BLOCK.toLong()
        val frameBytes = block * FlacFixtures.TINY_FRAME_BYTES
        val formatChange = FlacFixtures.tinyFrame(5).also {
            it[2] = ((it[2].toInt() and 0xF0) or 5).toByte() // 16 kHz instead of 8 kHz
            FlacFixtures.fixCrcs(it, headerLength = 6)
        }
        val cases = listOf(
            // Five good frames (3200 bytes), then a complete frame in another format.
            Triple("format change", FlacFixtures.stream(tinyFrames(5) + formatChange, totalSamples = 6 * block), 5 * frameBytes),
            // Concealment outweighs the audio, found at the end: everything decoded came out.
            Triple(
                "too damaged",
                FlacFixtures.stream(
                    tinyFrames(5).mapIndexed { i, f -> if (i in 1..3) corrupt(f, 100) else f }, totalSamples = 5 * block,
                ),
                5 * frameBytes,
            ),
        )
        for ((name, bytes, expectedBytes) in cases) {
            val clean = FlacDecoder.decode(FlacFixtures.multiFrameTiny(5)).pcmBytes()
            for (window in listOf(16, 0)) {
                val source = bytes.asUncopiedSource()
                val decoder = FlacStreamDecoder.open(source, readFlacStreamHeader(source), 1000, window)
                val (pcm, error) = drainUntilError(decoder)
                assertTrue(error is FlacFormatException || error is FlacFormatChangeException, "$name: $error")
                assertEquals(expectedBytes, pcm.size.toLong(), "$name, window $window")
                if (name == "format change") assertContentEquals(clean, pcm, name)
                val again = runCatching { decoder.nextChunk() }.exceptionOrNull()
                assertEquals(error, again, "$name: a later call throws the same error")
            }
        }
    }

    /** Serves [bytes] up to [failAt], then fails as a broken connection or device would. */
    private class FailingSource(private val bytes: ByteArray, private val failAt: Int) : RawSource {
        private var pos = 0
        override fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
            if (pos >= failAt) throw IOException("read failed at $pos")
            val n = minOf(byteCount, (failAt - pos).toLong()).toInt()
            sink.write(bytes, pos, pos + n)
            pos += n
            return n.toLong()
        }

        override fun close() {}
    }

    @Test
    fun pcmBeforeASourceErrorIsReturnedBeforeTheError() {
        // The read fails in the middle of the stream, inside a chunk that is far from full.
        val bytes = FlacFixtures.multiFrameTiny(40)
        val clean = FlacDecoder.decode(bytes).pcmBytes()
        val source = FailingSource(bytes, failAt = bytes.size / 2).buffered()
        val decoder = FlacStreamDecoder.open(source, readFlacStreamHeader(source), 1 shl 20, 16)
        val (pcm, error) = drainUntilError(decoder)
        assertTrue(error is IOException, "$error")
        val frameBytes = FlacFixtures.TINY_BLOCK * FlacFixtures.TINY_FRAME_BYTES
        assertTrue(pcm.size >= 10 * frameBytes, "${pcm.size} bytes before the error")
        assertEquals(0, pcm.size % frameBytes)
        assertContentEquals(clean.copyOf(pcm.size), pcm)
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

    /** [bytes] with a metadata block of [type] and [length] zero bytes inserted after STREAMINFO. */
    private fun withBlock(bytes: ByteArray, type: Int, length: Int): ByteArray {
        val at = 4 + 4 + 34 // "fLaC", STREAMINFO block header and body
        val block = byteArrayOf(type.toByte(), (length ushr 16).toByte(), (length ushr 8).toByte(), length.toByte())
        return bytes.copyOf(at) + block + ByteArray(length) + bytes.copyOfRange(at, bytes.size)
    }

    /** The [Throwable] message of [block], or null if it returned. */
    private fun failure(block: () -> Unit): String? = try {
        block()
        null
    } catch (e: FlacFormatException) {
        e.message
    }

    @Test
    fun headerReadFromSourceSkipsBlocksItDoesNotNeed() {
        val id3 = byteArrayOf(0x49, 0x44, 0x33, 3, 0, 0, 0, 0, 0, 10) + ByteArray(10)
        val cases = listOf(
            withBlock(FlacFixtures.tinyFlac(), type = 1, length = 100_000), // PADDING
            withBlock(FlacFixtures.tinyFlac(), type = 6, length = 70_000), // PICTURE
            id3 + withBlock(FlacFixtures.tinyFlac(), type = 2, length = 5), // APPLICATION
        )
        for (bytes in cases) {
            val source = bytes.asUncopiedSource()
            val header = readFlacStreamHeader(source)
            val expected = parseFlacStreamHeader(bytes)
            assertEquals(expected.firstFrameOffset, header.firstFrameOffset)
            assertEquals(expected.comments, header.comments)
            assertEquals(bytes.size - expected.firstFrameOffset, source.readByteArrayCount())
            assertContentEquals(FlacDecoder.decode(bytes).pcmBytes(), stream(bytes, windowBytes = 0).pcm)
        }
    }

    @Test
    fun headerReadFromSourceRejectsWhatTheArrayParserRejects() {
        val tiny = FlacFixtures.tinyFlac()
        val streamInfoFirst = tiny.copyOf().also { it[4] = 1 } // PADDING type where STREAMINFO must be
        val cases = listOf(
            withBlock(tiny, type = 1, length = 100_000).copyOf(60_000), // truncated in a skipped block
            withBlock(tiny, type = 127, length = 3),
            // An earlier error wins over a block cut off later.
            withBlock(withBlock(tiny, type = 1, length = 100_000), type = 0, length = 0).copyOf(60_000),
            streamInfoFirst,
            byteArrayOf(0x49, 0x44, 0x33, 3, 0, 0, 0, 0, 1, 0) + tiny.copyOf(50), // tag runs past the end
            tiny.copyOf(44), // truncated in a block header
        )
        for (bytes in cases) {
            val expected = failure { parseFlacStreamHeader(bytes) }
            assertTrue(expected != null, "array parser accepted ${bytes.size} bytes")
            assertEquals(expected, failure { readFlacStreamHeader(bytes.asUncopiedSource()) })
        }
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
