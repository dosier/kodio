package space.kodio.core.io.files

import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import space.kodio.core.AudioFormat
import space.kodio.core.Channels
import space.kodio.core.FloatPrecision
import space.kodio.core.IntBitDepth
import space.kodio.core.SampleEncoding
import space.kodio.core.SampleLayout
import space.kodio.core.io.AudioSource
import space.kodio.core.io.files.aiff.readAiff
import space.kodio.core.io.files.aiff.writeAiff
import space.kodio.core.io.files.au.readAu
import space.kodio.core.io.files.au.writeAu
import space.kodio.core.io.files.wav.readWav
import space.kodio.core.io.files.wav.writeWav
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MultichannelFileTest {

    private val pcm = ByteArray(6 * 2 * 8) { (it * 7).toByte() } // 8 frames of 5.1 PCM16

    @Test
    fun wavRoundTripsSixChannels() {
        val format = AudioFormat(48_000, Channels.of(6), SampleEncoding.PcmInt(IntBitDepth.Sixteen))
        assertContainerRoundTrip(format, pcm, ::writeWav) { readWav(it) }
    }

    @Test
    fun wavRoundTripsSixChannelFloat() {
        val format = AudioFormat(48_000, Channels.of(6), SampleEncoding.PcmFloat(FloatPrecision.F32, SampleLayout.Interleaved))
        assertContainerRoundTrip(format, ByteArray(6 * 4 * 4), ::writeWav) { readWav(it) }
    }

    @Test
    fun multichannelWavUsesExtensibleHeader() {
        val format = AudioFormat(48_000, Channels.of(6), SampleEncoding.PcmInt(IntBitDepth.TwentyFour))
        val bytes = Buffer().also { writeWav(AudioSource.of(format, *ByteArray(6 * 3)), it) }.readByteArray()

        assertEquals(40, readIntLe(bytes, 16), "fmt chunk size")
        assertEquals(0xFFFE, readShortLe(bytes, 20), "format tag")
        assertEquals(6, readShortLe(bytes, 22), "channels")
        assertEquals(22, readShortLe(bytes, 36), "cbSize")
        assertEquals(24, readShortLe(bytes, 38), "valid bits")
        assertEquals(0x3F, readIntLe(bytes, 40), "channel mask (5.1)")
        assertEquals(1, readShortLe(bytes, 44), "SubFormat = PCM")
        assertEquals(bytes.size - 8, readIntLe(bytes, 4), "RIFF size")
        assertEquals("data", bytes.decodeToString(60, 64))
    }

    @Test
    fun stereoWavKeepsPlainHeader() {
        val format = AudioFormat(48_000, Channels.Stereo, SampleEncoding.PcmInt(IntBitDepth.Sixteen))
        val bytes = Buffer().also { writeWav(AudioSource.of(format, *ByteArray(4)), it) }.readByteArray()
        assertEquals(16, readIntLe(bytes, 16))
        assertEquals(1, readShortLe(bytes, 20))
        assertEquals(44 + 4, bytes.size)
    }

    @Test
    fun aiffRoundTripsSixChannels() {
        val format = AudioFormat(48_000, Channels.of(6), SampleEncoding.PcmInt(IntBitDepth.Sixteen))
        assertContainerRoundTrip(format, pcm, ::writeAiff) { readAiff(it) }
    }

    @Test
    fun multichannelAiffDeclaresSpeakersInChanChunk() {
        val format = AudioFormat(48_000, Channels.of(6), SampleEncoding.PcmInt(IntBitDepth.Sixteen))
        val bytes = Buffer().also { writeAiff(AudioSource.of(format, *pcm), it) }.readByteArray()
        val chan = bytes.indexOfChunk("CHAN")
        assertTrue(chan > 0, "CHAN chunk missing")
        assertEquals(12, readIntBe(bytes, chan + 4))
        assertEquals(0x10000, readIntBe(bytes, chan + 8), "UseChannelBitmap tag")
        assertEquals(0x3F, readIntBe(bytes, chan + 12), "5.1 bitmap")
        assertEquals(bytes.size - 8, readIntBe(bytes, 4), "FORM size")

        val stereo = AudioFormat(48_000, Channels.Stereo, SampleEncoding.PcmInt(IntBitDepth.Sixteen))
        val stereoBytes = Buffer().also { writeAiff(AudioSource.of(stereo, *ByteArray(8)), it) }.readByteArray()
        assertEquals(-1, stereoBytes.indexOfChunk("CHAN"))
    }

    @Test
    fun speakerMaskAcceptsStandardAndSideVariants() {
        assertTrue(SpeakerMask.matchesStandard(0x3F, 6))
        assertTrue(SpeakerMask.matchesStandard(0x60F, 6)) // 5.1 (side)
        assertTrue(SpeakerMask.matchesStandard(0, 6))     // unspecified
        assertFalse(SpeakerMask.matchesStandard(0x107, 4)) // LCRS is not quad
    }

    @Test
    fun auRoundTripsSixChannels() {
        val format = AudioFormat(48_000, Channels.of(6), SampleEncoding.PcmInt(IntBitDepth.Sixteen))
        assertContainerRoundTrip(format, pcm, ::writeAu) { readAu(it) }
    }

    private fun ByteArray.indexOfChunk(id: String): Int {
        val target = id.encodeToByteArray()
        for (i in 0..size - target.size) if (target.indices.all { this[i + it] == target[it] }) return i
        return -1
    }

    private fun readIntBe(b: ByteArray, o: Int) =
        ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)

    private fun readShortLe(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
    private fun readIntLe(b: ByteArray, o: Int) = readShortLe(b, o) or (readShortLe(b, o + 2) shl 16)
}
