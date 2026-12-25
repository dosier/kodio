package space.kodio.core.io.files.mp3

import java.io.File
import java.security.MessageDigest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.io.Buffer
import kotlinx.io.RawSource
import kotlinx.io.buffered
import space.kodio.core.io.collectToByteArray
import space.kodio.core.io.files.AudioFileReadError
import space.kodio.core.io.files.AudioFileReader
import space.kodio.core.io.files.TrackingSource
import space.kodio.core.io.files.concat
import space.kodio.core.io.files.testResource

/**
 * Streaming MP3 over a [kotlinx.io.Source] must decode exactly like the whole-array decode,
 * whatever the window: same PCM, same errors. Inputs longer than the window, with damage and
 * resync scans that cross window boundaries, exercise the window logic.
 */
class Mp3StreamDecoderTest {

    /** 1 is raised to the decoder's minimum window; 0 is the default. */
    private val windows = listOf(1, 200_000, 0)

    private fun resource(name: String): ByteArray = testResource("mp3-vectors/$name")

    private val vectors: List<String> =
        File(javaClass.classLoader.getResource("mp3-vectors")!!.toURI()).list()!!
            .filter { it.endsWith(".bit") || it.endsWith(".mp3") }.sorted()

    /** Format, length and digest of the PCM, or the error: holds no PCM, so long local files fit the test heap. */
    private fun outcome(block: () -> Pair<String, Sequence<ByteArray>>): String = try {
        val (format, chunks) = block()
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        for (chunk in chunks) {
            digest.update(chunk)
            size += chunk.size
        }
        "$format, $size bytes, ${digest.digest().toHexString()}"
    } catch (e: AudioFileReadError) {
        "${e::class.simpleName}: ${e.message}"
    }

    private fun stream(bytes: ByteArray, window: Int, chunkBytes: Int): Pair<String, ByteArray> {
        val (format, chunks) = streamChunks(bytes, window, chunkBytes)
        return format to concat(chunks.toList())
    }

    private fun streamChunks(bytes: ByteArray, window: Int, chunkBytes: Int): Pair<String, Sequence<ByteArray>> {
        val decoder = streamMp3(Buffer().apply { write(bytes) }, { chunkBytes }, expectedByteCount = null, windowBytes = window)
        val frameBytes = decoder.format.bytesPerFrame
        val format = "${decoder.format.sampleRate} Hz, ${decoder.format.channels.count} ch"
        return format to generateSequence { decoder.nextChunk() }.onEach {
            assertTrue(it.isNotEmpty() && it.size % frameBytes == 0, "chunks must hold whole frames")
        }
    }

    /**
     * The chunks [decodeMp3ToPcm] collects (the in-place decode), one by one so that long files
     * fit the test heap, with its error mapping.
     */
    private fun wholeChunks(bytes: ByteArray): Pair<String, Sequence<ByteArray>> {
        val decoder = try {
            Mp3StreamDecoder.of(bytes) { _, _ -> 1 shl 20 }
        } catch (e: Exception) {
            throw AudioFileReadError.InvalidFile("Failed to decode MP3: ${e.message}", e)
        }
        return "${decoder.sampleRate} Hz, ${decoder.channels} ch" to generateSequence { decoder.nextChunk() }
    }

    private fun assertStreamsLikeWholeFile(name: String, bytes: ByteArray) {
        val whole = outcome { wholeChunks(bytes) }
        for (window in windows) {
            for (chunkBytes in listOf(4096, 1 shl 20)) {
                val streamed = outcome { streamChunks(bytes, window, chunkBytes) }
                assertEquals(whole, streamed, "$name, window $window, chunks $chunkBytes")
            }
        }
    }

    /** Every vector back to back: about 900 KB with format changes and tags in the middle. */
    private fun allVectors(): ByteArray = vectors.map { resource(it) }.reduce { a, b -> a + b }

    private fun sine(): ByteArray = resource("l3-sin1k0db.bit")

    @Test
    fun vectorsStreamLikeWholeFiles() {
        for (name in vectors) assertStreamsLikeWholeFile(name, resource(name))
    }

    @Test
    fun longStreamsCrossingWindowsStreamLikeWholeFiles() {
        val sine = sine()
        assertStreamsLikeWholeFile("sine x6", sine + sine + sine + sine + sine + sine)
        assertStreamsLikeWholeFile("all vectors", allVectors())
    }

    @Test
    fun resyncAcrossLongGapsStreamsLikeWholeFile() {
        val sine = sine()
        val head = sine + sine
        val random = Random(42)
        for (gap in listOf(1, 3000, 40_000, 100_000, 300_000)) {
            assertStreamsLikeWholeFile("zeros $gap", head + ByteArray(gap) + sine)
            assertStreamsLikeWholeFile("noise $gap", head + random.nextBytes(gap) + sine)
        }
        // Resume the audio at many alignments.
        for (gap in 0 until 140_000 step 1231) {
            val bytes = head + random.nextBytes(gap) + sine
            val whole = decodeMp3ToPcm(bytes)
            assertContentEquals(concat(whole.chunks), stream(bytes, window = 1, chunkBytes = 1 shl 20).second, "gap $gap")
        }
        // Noise up to the end: the final scan finds nothing.
        assertStreamsLikeWholeFile("noise tail", head + random.nextBytes(250_000))
    }

    /**
     * Resumes the audio at the end of the bytes the decoder holds, where a resync scan sees too few
     * of the frames that follow and must read on before it gives up on the first one. A source that
     * hands out single bytes puts that end at exactly 2 * MAX_FRAME_REACH.
     */
    @Test
    fun resyncAtTheEndOfTheWindowStreamsLikeWholeFile() {
        val sine = sine()
        val random = Random(42)
        val end = 2 * Mp3StreamDecoder.MAX_FRAME_REACH
        for (gap in end - 1200 until end step 100) {
            val bytes = sine + random.nextBytes(gap) + sine
            val decoder = streamMp3(TrackingSource(bytes, maxRead = 1).buffered(), { 1 shl 20 }, expectedByteCount = null)
            val streamed = concat(generateSequence { decoder.nextChunk() }.toList())
            assertContentEquals(concat(decodeMp3ToPcm(bytes).chunks), streamed, "gap $gap")
        }
    }

    @Test
    fun fakeSyncWordsStreamLikeWholeFile() {
        val random = Random(7)
        val base = allVectors()
        repeat(6) { round ->
            val bytes = base.copyOf()
            repeat(listOf(5, 50, 500)[round % 3]) {
                val p = random.nextInt(bytes.size - 4)
                bytes[p] = 0xFF.toByte()
                bytes[p + 1] = listOf(0xFB, 0xFA, 0xF3, 0xE3)[random.nextInt(4)].toByte()
                bytes[p + 2] = random.nextInt(256).toByte()
                bytes[p + 3] = random.nextInt(256).toByte()
            }
            assertStreamsLikeWholeFile("fake syncs $round", bytes)
        }
    }

    @Test
    fun truncationsStreamLikeWholeFile() {
        val bytes = allVectors()
        val random = Random(3)
        val cuts = listOf(1, 3, 4, 10, 127, 128, 129, 5000) + List(8) { random.nextInt(bytes.size) }
        for (cut in cuts) assertStreamsLikeWholeFile("cut at $cut", bytes.copyOf(cut))
        for (cut in listOf(1, 100, 127, 128, 129, 2000)) {
            assertStreamsLikeWholeFile("cut $cut from end", bytes.copyOf(bytes.size - cut))
        }
    }

    @Test
    fun id3TagsStreamLikeWholeFile() {
        val sine = sine()
        fun id3v2(bodySize: Int) = byteArrayOf(
            'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0,
            ((bodySize shr 21) and 0x7F).toByte(), ((bodySize shr 14) and 0x7F).toByte(),
            ((bodySize shr 7) and 0x7F).toByte(), (bodySize and 0x7F).toByte(),
        )
        val id3v1 = "TAG".encodeToByteArray() + ByteArray(125)
        assertStreamsLikeWholeFile("small id3v2", id3v2(100) + ByteArray(100) + sine)
        assertStreamsLikeWholeFile("id3v2 over the window", id3v2(400_000) + ByteArray(400_000) + sine)
        assertStreamsLikeWholeFile("id3v2 past the end", id3v2(1_000_000) + sine)
        assertStreamsLikeWholeFile("id3v2 header only", id3v2(0))
        assertStreamsLikeWholeFile("id3v1", sine + sine + id3v1)
        assertStreamsLikeWholeFile("id3v1 only", id3v1)
        assertStreamsLikeWholeFile("both", id3v2(50) + ByteArray(50) + sine + id3v1)
        assertStreamsLikeWholeFile("empty", ByteArray(0))
        assertStreamsLikeWholeFile("tiny", byteArrayOf(-1, -5, -112))
    }

    @Test
    fun lengthIsKnownWithAFrameCount() {
        fun openedLength(bytes: ByteArray) = openMp3Stream(Buffer().apply { write(bytes) }, { 4096 }).expectedByteCount

        // LAME Info header: announces the decoded length.
        for (name in listOf("lame-stereo-vbr.mp3", "l3-nonstandard-sin1k0db_lame_vbrtag.bit")) {
            val bytes = resource(name)
            assertEquals(decodeMp3ToPcm(bytes).chunks.sumOf { it.size.toLong() }, openedLength(bytes), name)
        }
        // Also behind an ID3v2 tag larger than the probe.
        val tagged = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0, 0, 2, 0, 0) +
            ByteArray(32768) + resource("lame-stereo-vbr.mp3")
        assertNotNull(openedLength(tagged))
        // No Xing/VBRI header.
        assertNull(openedLength(sine()))
    }

    @Test
    fun readerStreamsFilesWithAndWithoutALength() = runTest {
        for (name in listOf("lame-stereo-vbr.mp3", "l3-sin1k0db.bit")) {
            val bytes = resource(name)
            val expected = concat(decodeMp3ToPcm(bytes).chunks)
            val flows = mapOf(
                "bytes" to AudioFileReader.stream(bytes, fileName = "x.mp3"),
                "source" to AudioFileReader.stream(Buffer().apply { write(bytes) }, fileName = "x.mp3"),
            )
            for ((input, flow) in flows) {
                val known = if (name.startsWith("lame")) expected.size.toLong() else null
                assertEquals(known, flow.knownByteCount, "$name from $input")
                assertContentEquals(expected, flow.collectToByteArray(), "$name from $input")
            }
        }
    }

    /**
     * Regression: an MP3 without a length header was read to its end before the first chunk, so
     * an endless one (internet radio) never started and filled the memory.
     */
    @Test
    fun endlessSourceWithoutALengthStartsStreaming() = runTest {
        val frames = sine()
        val endless = object : RawSource {
            var served = 0L
            override fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
                check(served < 50L * frames.size) { "stream() must not read a source to its end first" }
                sink.write(frames)
                served += frames.size
                return frames.size.toLong()
            }
            override fun close() = Unit
        }
        val chunks = AudioFileReader.stream(endless.buffered(), fileName = "radio.mp3").take(3).toList()
        assertEquals(3, chunks.size)
    }

    /** Local MP3 files (not committed): set KODIO_MP3_TEST_FILES to a directory of them. */
    @Test
    fun localFilesStreamLikeWholeFiles() {
        val dir = System.getenv("KODIO_MP3_TEST_FILES")?.let(::File) ?: return
        val files = dir.listFiles { f -> f.isFile }!!.sortedBy { it.name }
        for (file in files) assertStreamsLikeWholeFile(file.name, file.readBytes())
    }
}
