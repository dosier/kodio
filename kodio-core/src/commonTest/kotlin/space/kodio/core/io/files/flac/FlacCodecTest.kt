package space.kodio.core.io.files.flac

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import space.kodio.core.Channels
import space.kodio.core.IntBitDepth
import space.kodio.core.SampleEncoding
import space.kodio.core.io.files.AudioFileFormat
import space.kodio.core.io.files.AudioFileReadError
import space.kodio.core.io.files.AudioFileReader
import space.kodio.core.io.files.metadata.AudioEncodingInfo

/** Cross-platform FLAC smoke tests. Bit-exact conformance runs on JVM (FlacConformanceTest). */
@OptIn(ExperimentalEncodingApi::class)
class FlacCodecTest {

    /**
     * 20 ms stereo 16-bit 8 kHz tone (160 samples) with TITLE/ARTIST comments, made with ffmpeg.
     * Reference values below come from ffmpeg's own decode of the same file.
     */
    private fun tinyFlac(): ByteArray = Base64.decode(
        "ZkxhQwAAACIAoACgAAEyAAEyAfQC8AAAAKBFzYGTK7gpBSnFm3sw1hpxhAAALAYAAABmZm1wZWcCAAAA" +
            "CgAAAHRpdGxlPVRpbnkMAAAAYXJ0aXN0PUtvZGlv//hkGACflU4AABWuKMw3Fj7ePzY4FSpT5ZltvFRr" +
            "c2pY2n7P4W9/AgCEXSPe0844aeKJJVqu+6VbT/axJY4QINcplVcu2TT/DDTRggUYSlFdUq6RZ3fDCxpw" +
            "4oxS+23yJNdWMGlCxQo01SiK7Zdl/94LJFihAoghHbLJdsj/+MNEiBh5ZKc30zLrq+Y8YaNPFlkpVXXK" +
            "ukVfwonAAAMPRLcENMHEfoRb8ps8/LLYN2zP9+agJK3M8C/f37ARZw81BM2yqk8aekmXfT88ca0qRL/s" +
            "QNOeXbN/o4ccSVdMpyaOPKJsm15LHnGPtl24LGiS22zK92ChpKbpdnbTx5KLJln7BA4tBcy2is4eagmb" +
            "ZVSeNPSTLvp+eONaVIl/2IGnPLtm/0cOOJKumU5NHHlE2bA2"
    )

    @Test
    fun detectsFlacByMagicAndExtension() {
        assertEquals(AudioFileFormat.Flac, AudioFileFormat.detect(tinyFlac()))
        assertEquals(AudioFileFormat.Flac, AudioFileFormat.fromExtension("flac"))
        assertEquals(AudioFileFormat.Flac, AudioFileFormat.fromExtension(".FLAC"))
    }

    @Test
    fun decodesToReferencePcm() {
        val recording = AudioFileReader.read(tinyFlac())
        assertEquals(8000, recording.format.sampleRate)
        assertEquals(Channels.Stereo, recording.format.channels)
        assertEquals(IntBitDepth.Sixteen, (recording.format.encoding as SampleEncoding.PcmInt).bitDepth)

        val pcm = recording.toByteArray()
        assertEquals(640, pcm.size)
        val samples = IntArray(pcm.size / 2) { i ->
            ((pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 0xFF)).toShort().toInt()
        }
        assertEquals(listOf(0, 0, 5550, 6266, 10444, 9656, 14102, 8614), samples.take(8))
        assertEquals(67_813L, samples.sumOf { it.toLong() })
        assertEquals(2_661_425L, samples.sumOf { kotlin.math.abs(it).toLong() })
    }

    @Test
    fun readsMetadataAndTags() {
        val meta = AudioFileReader.readMetadata(tinyFlac())
        assertEquals(AudioFileFormat.Flac, meta.container)
        assertEquals(8000, meta.sampleRate)
        assertEquals(20L, meta.duration?.inWholeMilliseconds)
        val encoding = meta.encoding as AudioEncodingInfo.Compressed.Flac
        assertEquals(16, encoding.bitsPerSample)
        assertEquals(160L, encoding.totalSamples)
        assertEquals("45cd81932bb8290529c59b7b30d61a71", encoding.md5)
        assertEquals("Tiny", meta.tags.title)
        assertEquals("Kodio", meta.tags.artist)
        assertEquals("Tiny", meta.tags.raw["TITLE"])
    }

    @Test
    fun corruptFrameCrcIsRejected() {
        val bytes = tinyFlac()
        bytes[bytes.size - 20] = (bytes[bytes.size - 20].toInt() xor 0x55).toByte()
        val error = assertFailsWith<AudioFileReadError.InvalidFile> { AudioFileReader.read(bytes) }
        assertTrue(error.message!!.contains("FLAC"))
    }

    @Test
    fun truncatedHeaderIsRejected() {
        assertFailsWith<AudioFileReadError.InvalidFile> {
            AudioFileReader.read(tinyFlac().copyOf(20), fileName = "x.flac")
        }
    }

    @Test
    fun mpegLikeBytesInStreamInfoDoNotMakeDetectionAmbiguous() {
        // The STREAMINFO MD5 (bytes 26..41) is random; here it contains a valid MPEG-1 Layer III header.
        val bytes = tinyFlac()
        bytes[30] = 0xFF.toByte(); bytes[31] = 0xFB.toByte(); bytes[32] = 0x90.toByte(); bytes[33] = 0x64
        assertEquals(AudioFileFormat.Flac, AudioFileFormat.detect(bytes))
        assertEquals(640L, AudioFileReader.read(bytes).sizeInBytes)
    }

    @Test
    fun inflatedTotalSamplesDoesNotDriveAllocation() {
        // Claim 400M samples (1.6 GB of PCM) in a 396-byte file; decode must size by real frames.
        val bytes = tinyFlac()
        val total = 400_000_000L
        val body = 8 // STREAMINFO body offset: "fLaC" + block header
        bytes[body + 13] = ((bytes[body + 13].toInt() and 0xF0) or ((total ushr 32).toInt() and 0x0F)).toByte()
        for (i in 0 until 4) bytes[body + 14 + i] = (total ushr (24 - 8 * i)).toByte()
        val result = FlacDecoder.decode(bytes)
        assertEquals(total, result.header.streamInfo.totalSamples)
        assertEquals(640, result.pcm.size)
    }

    @Test
    fun encodeIsUnsupported() {
        assertTrue(!FlacCodec.canEncode)
    }

    @Test
    fun vorbisCommentsJoinRepeatedKeysCaseInsensitively() {
        val tags = space.kodio.core.io.files.metadata.vorbisCommentsToTags(
            listOf("artist" to "A", "ARTIST" to "B", "TrackNumber" to "7/9", "DATE" to "1999-01-01")
        )
        assertEquals("A; B", tags.artist)
        assertEquals(7, tags.trackNumber)
        assertEquals(1999, tags.year)
    }
}
