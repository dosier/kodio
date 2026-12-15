package space.kodio.core.io.files.flac

import java.io.File
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import space.kodio.core.Channels
import space.kodio.core.IntBitDepth
import space.kodio.core.SampleEncoding
import space.kodio.core.io.files.AudioFileFormat
import space.kodio.core.io.files.AudioFileReader
import space.kodio.core.io.files.metadata.AudioEncodingInfo

/**
 * Lossless FLAC checks: the decoded PCM must hash to the MD5 the encoder stored in STREAMINFO.
 *
 * Bundled fixtures come from `resources/flac-vectors/generate.sh` (ffmpeg). To also run the
 * official IETF test suite (https://github.com/ietf-wg-cellar/flac-test-files, CC0), point
 * the `KODIO_FLAC_TEST_FILES` environment variable at its `subset` directory.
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

    @Test
    fun blockSizeAboveStreamInfoMaximumStillMatchesMd5() {
        // IETF faulty/01 regression: STREAMINFO claims max block size 16, frames hold 192.
        val bytes = loadResource("stereo16-blocksize192.flac")
        FlacFixtures.setBlockSizes(bytes, min = 16, max = 16)
        checkMd5("stereo16-blocksize192 (max block 16)", bytes)?.let(::fail)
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
    private fun checkMd5(name: String, bytes: ByteArray): String? {
        val result = try {
            FlacDecoder.decode(bytes)
        } catch (e: Exception) {
            return "$name: ${e::class.simpleName}: ${e.message}"
        }
        val info = result.header.streamInfo
        val expected = info.md5 ?: return "$name: no MD5 in STREAMINFO"
        if (info.totalSamples > 0) {
            val samples = result.pcm.size / (result.channels * result.bitsPerSample / 8)
            if (samples.toLong() != info.totalSamples) {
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
        val sourceBits = result.header.streamInfo.bitsPerSample
        val inBytes = result.bitsPerSample / 8
        val outBytes = (sourceBits + 7) / 8
        val shift = result.bitsPerSample - sourceBits
        if (inBytes == outBytes && shift == 0) return result.pcm

        val count = result.pcm.size / inBytes
        val out = ByteArray(count * outBytes)
        for (i in 0 until count) {
            var v = 0L
            for (b in 0 until inBytes) v = v or ((result.pcm[i * inBytes + b].toLong() and 0xFF) shl (8 * b))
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
