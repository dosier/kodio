package space.kodio.core.io.files.flac

import java.io.File
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.io.Buffer
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import space.kodio.core.Channels
import space.kodio.core.IntBitDepth
import space.kodio.core.SampleEncoding
import space.kodio.core.io.files.AudioFileFormat
import space.kodio.core.io.files.AudioFileReadError
import space.kodio.core.io.files.AudioFileReader
import space.kodio.core.io.files.flac.FlacFixtures.pcmBytes
import space.kodio.core.io.files.metadata.AudioEncodingInfo

/**
 * Lossless FLAC checks: the decoded PCM must hash to the MD5 the encoder stored in STREAMINFO.
 *
 * Bundled fixtures come from `resources/flac-vectors/generate.sh` (ffmpeg). To also run the
 * official IETF test suite (https://github.com/ietf-wg-cellar/flac-test-files, CC0), point
 * the `KODIO_FLAC_TEST_FILES` environment variable at its `subset` directory; the sibling
 * `faulty` and `uncommon` directories then run too, against [faultyExpectations] and
 * [uncommonExpectations].
 */
class FlacConformanceTest {

    private val bundled = listOf(
        "stereo16-indep",
        "stereo16-left_side",
        "stereo16-right_side",
        "stereo16-mid_side",
        "stereo16-tagged",
        "stereo16-blocksize192",
        "stereo16-wasted-bits",
        "mono16-fixed",
        "stereo24",
    )

    @Test
    fun bundledVectorsMatchStreamInfoMd5() {
        val failures = bundled.mapNotNull { name -> checkMd5(name, loadResource("$name.flac")) }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    @Test
    fun officialTestSuiteMatchesStreamInfoMd5() {
        val dir = System.getenv("KODIO_FLAC_TEST_FILES")?.let(::File) ?: return
        val files = dir.listFiles { f -> f.extension == "flac" }?.sortedBy { it.name }.orEmpty()
        assertTrue(files.isNotEmpty(), "No .flac files in $dir")
        val failures = files.mapNotNull { checkMd5(it.name, it.readBytes()) }
        println("FLAC test suite: ${files.size - failures.size}/${files.size} passed")
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    private enum class Expect { Md5, UnsupportedFormat, InvalidFile }

    /** IETF `faulty/` (see its README.txt), by file number. */
    private val faultyExpectations = mapOf(
        "01" to Expect.Md5, // max block size too small: decoded anyway
        "02" to Expect.Md5, // max frame size too small: not used
        "03" to Expect.UnsupportedFormat, // STREAMINFO bit depth disagrees with every frame
        "04" to Expect.UnsupportedFormat, // STREAMINFO says 5 channels
        "05" to Expect.Md5, // total samples too small: every frame still decoded
        "06" to Expect.InvalidFile, // no STREAMINFO
        "07" to Expect.InvalidFile, // STREAMINFO not first
        "08" to Expect.InvalidFile, // block size 65536
        "09" to Expect.InvalidFile, // block size 1 (STREAMINFO minimum below 16)
        "10" to Expect.Md5, // broken Vorbis comment: tags dropped, audio fine
        "11" to Expect.InvalidFile, // wrong metadata block length
    )

    /** IETF `uncommon/` (see its README.txt), by file number. */
    private val uncommonExpectations = mapOf(
        "01" to Expect.UnsupportedFormat, // sample rate changes mid-stream
        "02" to Expect.UnsupportedFormat, // channel count changes mid-stream
        "03" to Expect.UnsupportedFormat, // starts with 4 channels
        "04" to Expect.UnsupportedFormat, // bit depth changes mid-stream
        "05" to Expect.Md5, // 32 bits per sample
        "06" to Expect.Md5, // 768 kHz
        "07" to Expect.Md5, // 15 bits per sample
        "08" to Expect.Md5, // block size 65535
        "09" to Expect.Md5, // Rice partition order 15
        "10" to Expect.UnsupportedFormat, // headerless stream (no fLaC marker): not detected
        "11" to Expect.UnsupportedFormat, // headerless stream after junk: not detected
    )

    @Test
    fun officialFaultyAndUncommonFilesMatchExpectations() {
        val subset = System.getenv("KODIO_FLAC_TEST_FILES")?.let(::File) ?: return
        val failures = mutableListOf<String>()
        for ((folder, expectations) in listOf("faulty" to faultyExpectations, "uncommon" to uncommonExpectations)) {
            val dir = File(subset.parentFile, folder)
            val files = dir.listFiles { f -> f.extension == "flac" }?.sortedBy { it.name }.orEmpty()
            assertTrue(files.isNotEmpty(), "No .flac files in $dir")
            var passed = 0
            for (file in files) {
                val name = "$folder/${file.name}"
                val failure = when (expectations[file.name.take(2)]) {
                    null -> "$name: no expectation"
                    Expect.Md5 -> checkMd5(name, file.readBytes(), requireExactTotal = false)
                    Expect.UnsupportedFormat -> checkRejected<AudioFileReadError.UnsupportedFormat>(name, file.readBytes())
                    Expect.InvalidFile -> checkRejected<AudioFileReadError.InvalidFile>(name, file.readBytes())
                }
                if (failure == null) passed++ else failures += failure
            }
            println("FLAC test suite $folder: $passed/${files.size} as expected")
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    /**
     * Streaming must decode every vector exactly like [AudioFileReader.read]: same PCM, or the
     * same error (thrown by `stream()` for a bad header, else from the flow). Also through a
     * 4 KiB initial window, so frames straddle refills and the window grows.
     */
    @Test
    fun streamingMatchesWholeFileDecode() {
        val files = bundled.map { "$it.flac" to loadResource("$it.flac") } + officialSuiteFiles()
        val failures = files.mapNotNull { (name, bytes) -> checkStreamingMatches(name, bytes) }
        println("FLAC streaming: ${files.size - failures.size}/${files.size} match the whole-file decode")
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    private fun officialSuiteFiles(): List<Pair<String, ByteArray>> {
        val subset = System.getenv("KODIO_FLAC_TEST_FILES")?.let(::File) ?: return emptyList()
        return listOf(subset, File(subset.parentFile, "faulty"), File(subset.parentFile, "uncommon")).flatMap { dir ->
            dir.listFiles { f -> f.extension == "flac" }.orEmpty().sortedBy { it.name }.map { "${dir.name}/${it.name}" to it.readBytes() }
        }
    }

    private fun outcome(block: () -> ByteArray): String = try {
        val pcm = block()
        "${pcm.size} bytes, md5 ${MessageDigest.getInstance("MD5").digest(pcm).joinToString("") { "%02x".format(it) }}"
    } catch (e: AudioFileReadError) {
        "${e::class.simpleName}: ${e.message}"
    }

    private fun checkStreamingMatches(name: String, bytes: ByteArray): String? {
        val expected = outcome { AudioFileReader.read(bytes).toByteArray() }
        val streamed = outcome {
            runBlocking { AudioFileReader.stream(bytes).toList() }.fold(ByteArray(0)) { acc, c -> acc + c }
        }
        if (streamed != expected) return "$name: stream() gave $streamed, read() gave $expected"
        if (!isFlacMagic(bytes)) return null // not detected as FLAC: the decoder below skips detection
        val smallWindow = outcome {
            val source = Buffer().apply { write(bytes) }
            val decoder = openFlacStream(source, { 4096 }, windowBytes = 4096)
            val out = java.io.ByteArrayOutputStream()
            while (true) out.write(decoder.nextChunk() ?: break)
            out.toByteArray()
        }
        return if (smallWindow == expected) null else "$name: 4 KiB window gave $smallWindow, read() gave $expected"
    }

    private inline fun <reified E : AudioFileReadError> checkRejected(name: String, bytes: ByteArray): String? = try {
        AudioFileReader.read(bytes)
        "$name: decoded, expected ${E::class.simpleName}"
    } catch (e: AudioFileReadError) {
        if (e is E) null else "$name: ${e::class.simpleName} (${e.message}), expected ${E::class.simpleName}"
    }

    @Test
    fun blockSizeAboveStreamInfoMaximumStillMatchesMd5() {
        // IETF faulty/01 regression: STREAMINFO claims max block size 16, frames hold 192.
        val bytes = loadResource("stereo16-blocksize192.flac")
        FlacFixtures.setBlockSizes(bytes, min = 16, max = 16)
        checkMd5("stereo16-blocksize192 (max block 16)", bytes)?.let(::fail)
    }

    @Test
    fun chunkedDecodeOfMultiFrameFileIsFrameAligned() {
        val bytes = loadResource("stereo24.flac")
        val frameBytes = 2 * 3
        val single = FlacDecoder.decode(bytes, chunkBytes = Int.MAX_VALUE)
        val chunked = FlacDecoder.decode(bytes, chunkBytes = 3 * frameBytes * 192)
        assertEquals(1, single.chunks.size)
        assertTrue(chunked.chunks.size > 10)
        assertTrue(chunked.chunks.all { it.size % frameBytes == 0 })
        assertTrue(single.pcmBytes().contentEquals(chunked.pcmBytes()))

        val recording = AudioFileReader.read(bytes)
        assertEquals(single.sizeInBytes, recording.sizeInBytes)
        assertTrue(single.pcmBytes().contentEquals(recording.toByteArray()))
    }

    @Test
    fun readerDecodesThroughRegistry() {
        val bytes = loadResource("stereo24.flac")
        assertEquals(AudioFileFormat.Flac, AudioFileFormat.detect(bytes))

        val recording = AudioFileReader.read(bytes)
        assertEquals(48_000, recording.format.sampleRate)
        assertEquals(Channels.Stereo, recording.format.channels)
        val encoding = recording.format.encoding as SampleEncoding.PcmInt
        assertEquals(IntBitDepth.TwentyFour, encoding.bitDepth)
        // 0.25 s at 48 kHz, stereo, 3 bytes per sample
        assertEquals(12_000L * 2 * 3, recording.sizeInBytes)
    }

    @Test
    fun metadataIncludesStreamInfoAndVorbisComments() {
        val meta = AudioFileReader.readMetadata(loadResource("stereo16-tagged.flac"))
        assertEquals(AudioFileFormat.Flac, meta.container)
        assertEquals(44_100, meta.sampleRate)
        assertEquals(Channels.Stereo, meta.channels)
        assertEquals(250L, meta.duration?.inWholeMilliseconds)

        val encoding = meta.encoding as AudioEncodingInfo.Compressed.Flac
        assertEquals(16, encoding.bitsPerSample)
        assertEquals(11_025L, encoding.totalSamples)
        assertEquals(32, encoding.md5?.length)

        assertEquals("Fixture Title", meta.tags.title)
        assertEquals("Fixture Artist", meta.tags.artist)
        assertEquals("Fixture Album", meta.tags.album)
        assertEquals(3, meta.tags.trackNumber)
        assertEquals(2024, meta.tags.year)
        assertEquals("Test", meta.tags.genre)
    }

    /** Returns a failure description, or null if the decoded audio matches the stored MD5. */
    private fun checkMd5(name: String, bytes: ByteArray, requireExactTotal: Boolean = true): String? {
        val result = try {
            FlacDecoder.decode(bytes)
        } catch (e: Exception) {
            return "$name: ${e::class.simpleName}: ${e.message}"
        }
        val info = result.header.streamInfo
        val expected = info.md5 ?: return "$name: no MD5 in STREAMINFO"
        if (result.damage.concealedRanges.isNotEmpty()) {
            return "$name: concealed ${result.damage.concealedRanges}"
        }
        if (requireExactTotal && info.totalSamples > 0) {
            val samples = result.sizeInBytes / (result.channels * result.bitsPerSample / 8)
            if (samples != info.totalSamples) {
                return "$name: decoded $samples samples, STREAMINFO says ${info.totalSamples}"
            }
        }
        val actual = MessageDigest.getInstance("MD5").digest(toSourceFormat(result))
        return if (actual.contentEquals(expected)) null else "$name: MD5 mismatch"
    }

    /**
     * FLAC's MD5 covers samples at the source depth, little-endian, in ceil(bps / 8) bytes.
     * The decoder widens odd depths (8, 12, 20 bits) into 16/24/32-bit containers, so undo that.
     */
    private fun toSourceFormat(result: FlacDecoder.Result): ByteArray {
        val pcm = result.pcmBytes()
        val sourceBits = result.header.streamInfo.bitsPerSample
        val inBytes = result.bitsPerSample / 8
        val outBytes = (sourceBits + 7) / 8
        val shift = result.bitsPerSample - sourceBits
        if (inBytes == outBytes && shift == 0) return pcm

        val count = pcm.size / inBytes
        val out = ByteArray(count * outBytes)
        for (i in 0 until count) {
            var v = 0L
            for (b in 0 until inBytes) v = v or ((pcm[i * inBytes + b].toLong() and 0xFF) shl (8 * b))
            v = (v shl (64 - 8 * inBytes)) shr (64 - 8 * inBytes) // sign-extend
            v = v shr shift
            for (b in 0 until outBytes) out[i * outBytes + b] = (v shr (8 * b)).toByte()
        }
        return out
    }

    private fun loadResource(name: String): ByteArray =
        javaClass.classLoader.getResourceAsStream("flac-vectors/$name")?.use { it.readBytes() }
            ?: error("Missing test resource flac-vectors/$name")
}
