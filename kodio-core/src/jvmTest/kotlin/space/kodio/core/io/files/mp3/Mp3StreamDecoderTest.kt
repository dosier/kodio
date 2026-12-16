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
import kotlinx.coroutines.test.runTest
import kotlinx.io.Buffer
import space.kodio.core.io.collectToByteArray
import space.kodio.core.io.files.AudioFileReadError
import space.kodio.core.io.files.AudioFileReader

/**
 * Streaming MP3 over a [kotlinx.io.Source] must decode exactly like the whole-array decode,
 * whatever the window: same PCM, same errors. Inputs longer than the window, with damage and
 * resync scans that cross window boundaries, exercise the window logic.
 */
class Mp3StreamDecoderTest {

    /** 1 is raised to the decoder's minimum window; 0 is the default. */
    private val windows = listOf(1, 200_000, 0)

    private fun resource(name: String): ByteArray =
        javaClass.classLoader.getResourceAsStream("mp3-vectors/$name")!!.use { it.readBytes() }

    private val vectors: List<String> =
        File(javaClass.classLoader.getResource("mp3-vectors")!!.toURI()).list()!!
            .filter { it.endsWith(".bit") || it.endsWith(".mp3") }.sorted()

    private fun concat(chunks: List<ByteArray>): ByteArray {
        val out = ByteArray(chunks.sumOf { it.size })
        var p = 0
        for (c in chunks) {
            c.copyInto(out, p)
            p += c.size
        }
        return out
    }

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
        // Resume the audio at many alignments against the window edge, where a scan limited to the
        // window would see too few of the frames that follow. The listed gaps put it right there
        // for the minimum window (found with a sweep in steps of 61 bytes).
        for (gap in (0 until 140_000 step 1231) + listOf(128_100, 128_283, 128_466)) {
            val bytes = head + random.nextBytes(gap) + sine
            val whole = decodeMp3ToPcm(bytes)
            assertContentEquals(concat(whole.chunks), stream(bytes, window = 1, chunkBytes = 1 shl 20).second, "gap $gap")
        }
        // Noise up to the end: the final scan finds nothing.
        assertStreamsLikeWholeFile("noise tail", head + random.nextBytes(250_000))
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
    fun onlyFilesWithAFrameCountStream() {
        // LAME Info header: streams, and announces the decoded length.
        for (name in listOf("lame-stereo-vbr.mp3", "l3-nonstandard-sin1k0db_lame_vbrtag.bit")) {
            val bytes = resource(name)
            val decoder = openMp3Stream(Buffer().apply { write(bytes) }, { 4096 })
            assertNotNull(decoder, name)
            val pcm = ArrayList<ByteArray>()
            while (true) pcm += decoder.nextChunk() ?: break
            assertContentEquals(concat(decodeMp3ToPcm(bytes).chunks), concat(pcm), name)
            assertEquals(pcm.sumOf { it.size.toLong() }, decoder.expectedByteCount, name)
        }
        // Also behind an ID3v2 tag larger than the probe.
        val tagged = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0, 0, 2, 0, 0) +
            ByteArray(32768) + resource("lame-stereo-vbr.mp3")
        assertNotNull(openMp3Stream(Buffer().apply { write(tagged) }, { 4096 })?.expectedByteCount)

        // No Xing/VBRI header: decoded whole, and the source is left unread.
        val plain = sine()
        val source = Buffer().apply { write(plain) }
        assertNull(openMp3Stream(source, { 4096 }))
        assertEquals(plain.size.toLong(), source.size)
    }

    @Test
    fun readerStreamsAnnounceTheLength() = runTest {
        for (name in listOf("lame-stereo-vbr.mp3", "l3-sin1k0db.bit")) {
            val bytes = resource(name)
            val flow = AudioFileReader.stream(bytes, fileName = "x.mp3")
            val pcm = flow.collectToByteArray()
            assertContentEquals(concat(decodeMp3ToPcm(bytes).chunks), pcm, name)
            assertEquals(pcm.size.toLong(), flow.knownByteCount, name)
        }
    }

    /** Local MP3 files (not committed): set KODIO_MP3_TEST_FILES to a directory of them. */
    @Test
    fun localFilesStreamLikeWholeFiles() {
        val dir = System.getenv("KODIO_MP3_TEST_FILES")?.let(::File) ?: return
        val files = dir.listFiles { f -> f.isFile }!!.sortedBy { it.name }
        for (file in files) assertStreamsLikeWholeFile(file.name, file.readBytes())
    }
}
