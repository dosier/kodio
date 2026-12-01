package space.kodio.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertSame

class ChannelsTest {

    @Test
    fun ofReturnsCachedMonoAndStereo() {
        assertSame(Channels.Mono, Channels.of(1))
        assertSame(Channels.Stereo, Channels.of(2))
    }

    @Test
    fun equalityIsByCount() {
        assertEquals(Channels.of(6), Channels.of(6))
        assertEquals(Channels.of(6).hashCode(), Channels.of(6).hashCode())
        assertNotEquals(Channels.of(6), Channels.of(8))
        assertEquals(
            AudioFormat(48_000, Channels.of(6), SampleEncoding.PcmInt(IntBitDepth.Sixteen)),
            AudioFormat(48_000, Channels.of(6), SampleEncoding.PcmInt(IntBitDepth.Sixteen)),
        )
    }

    @Test
    fun toStringNamesCommonCounts() {
        assertEquals("Mono", Channels.Mono.toString())
        assertEquals("Stereo", Channels.Stereo.toString())
        assertEquals("Channels(6)", Channels.of(6).toString())
    }

    @Test
    fun rejectsOutOfRangeCounts() {
        assertFailsWith<IllegalArgumentException> { Channels.of(0) }
        assertFailsWith<IllegalArgumentException> { Channels.of(-1) }
        assertFailsWith<IllegalArgumentException> { Channels.of(Channels.MAX_COUNT + 1) }
        assertEquals(Channels.MAX_COUNT, Channels.of(Channels.MAX_COUNT).count)
    }

    @Test
    @Suppress("DEPRECATION")
    fun fromIntStillWorks() {
        assertSame(Channels.Stereo, Channels.fromInt(2))
        assertEquals(6, Channels.fromInt(6).count)
    }

    @Test
    fun recordingRejectsMoreThanTwoChannels() {
        val enc = SampleEncoding.PcmInt(IntBitDepth.Sixteen)
        val surround = AudioFormat(48_000, Channels.of(6), enc)
        val error = assertFailsWith<AudioError.FormatNotSupported> { requireRecordableFormat(surround) }
        assertEquals(surround, error.format)
        requireRecordableFormat(AudioFormat(48_000, Channels.Stereo, enc))
        requireRecordableFormat(null)
    }

    @Test
    fun playbackFormatDownmixesAboveStereo() {
        val enc = SampleEncoding.PcmInt(IntBitDepth.Sixteen)
        assertEquals(Channels.Stereo, AudioFormat(48_000, Channels.of(6), enc).downmixedForPlayback().channels)
        assertEquals(Channels.Mono, AudioFormat(48_000, Channels.Mono, enc).downmixedForPlayback().channels)
        assertEquals(Channels.Stereo, AudioFormat(48_000, Channels.Stereo, enc).downmixedForPlayback().channels)
    }
}
