package space.kodio.core.io

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import space.kodio.core.AudioFlow
import space.kodio.core.AudioFormat
import space.kodio.core.Channels
import space.kodio.core.Endianness
import space.kodio.core.FloatPrecision
import space.kodio.core.IntBitDepth
import space.kodio.core.SampleEncoding
import space.kodio.core.SampleLayout
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChannelMixingTest {

    private val pcm16 = SampleEncoding.PcmInt(IntBitDepth.Sixteen, Endianness.Little, SampleLayout.Interleaved, true)
    private val f32 = SampleEncoding.PcmFloat(FloatPrecision.F32, SampleLayout.Interleaved)

    @Test
    fun fivePointOneDownmixDropsLfeAndNormalizes() {
        val (left, right) = channelMixMatrix(Channels.of(6), Channels.Stereo)
        // FL FR FC LFE BL BR
        assertEquals(0.0, left[1]); assertEquals(0.0, left[3]); assertEquals(0.0, left[5])
        assertEquals(0.0, right[0]); assertEquals(0.0, right[3]); assertEquals(0.0, right[4])
        assertClose(1.0, left.sum())
        assertClose(1.0, right.sum())
        assertClose(left[2] / left[0], 0.70710678) // centre at -3 dB relative to front
        assertClose(left[4] / left[0], 0.70710678) // surround at -3 dB
    }

    @Test
    fun downmixToMonoAveragesStereoDownmix() {
        val (mono) = channelMixMatrix(Channels.of(6), Channels.Mono)
        assertClose(1.0, mono.sum())
        assertEquals(mono[0], mono[1])
        assertEquals(0.0, mono[3])
    }

    @Test
    fun monoAndStereoUpmixFillFrontPair() {
        val fromMono = channelMixMatrix(Channels.Mono, Channels.of(6))
        assertEquals(listOf(1.0, 1.0, 0.0, 0.0, 0.0, 0.0), fromMono.map { it[0] })
        val fromStereo = channelMixMatrix(Channels.Stereo, Channels.of(6))
        assertEquals(listOf(1.0, 0.0), fromStereo[0].toList())
        assertEquals(listOf(0.0, 1.0), fromStereo[1].toList())
        assertTrue(fromStereo.drop(2).all { row -> row.all { it == 0.0 } })
    }

    @Test
    fun fullScaleInputCannotClip() {
        for (n in 3..10) {
            for (row in channelMixMatrix(Channels.of(n), Channels.Stereo)) {
                assertTrue(row.sum() <= 1.0 + 1e-12, "row sum for $n channels")
            }
        }
    }

    @Test
    fun convertAudioDownmixesInt16FiveOneToStereo() = runTest {
        val source = AudioFormat(48_000, Channels.of(6), pcm16)
        val target = AudioFormat(48_000, Channels.Stereo, pcm16)
        // One frame: only the front left channel at half scale, then one frame of centre only.
        val frames = shortsToBytes(16384, 0, 0, 0, 0, 0, 0, 0, 16384, 0, 0, 0)

        val out = AudioFlow(source, flowOf(frames)).convertAudio(target).toList().reduce(ByteArray::plus)
        val samples = bytesToShorts(out)

        val (left, right) = channelMixMatrix(source.channels, target.channels)
        assertEquals(4, samples.size)
        assertEquals(kotlin.math.round(16384 * left[0]).toInt(), samples[0].toInt())
        assertEquals(0, samples[1].toInt())
        assertEquals(kotlin.math.round(16384 * left[2]).toInt(), samples[2].toInt())
        assertEquals(kotlin.math.round(16384 * right[2]).toInt(), samples[3].toInt())
    }

    @Test
    fun convertAudioHandlesChunksSplitMidFrame() = runTest {
        val source = AudioFormat(48_000, Channels.of(6), pcm16)
        val target = AudioFormat(48_000, Channels.Stereo, f32)
        val frames = shortsToBytes(*ShortArray(6 * 10) { (it * 300).toShort() })
        val whole = AudioFlow(source, flowOf(frames)).convertAudio(target).toList().reduce(ByteArray::plus)
        val chunks = listOf(frames.copyOfRange(0, 7), frames.copyOfRange(7, 50), frames.copyOfRange(50, frames.size))
        val split = AudioFlow(source, flowOf(*chunks.toTypedArray())).convertAudio(target).toList().reduce(ByteArray::plus)
        assertEquals(10 * 2 * 4, whole.size)
        assertTrue(whole.contentEquals(split))
    }

    @Test
    fun slowPathWithResampleUsesSameMatrix() = runTest {
        val source = AudioFormat(8_000, Channels.of(6), pcm16)
        val target = AudioFormat(16_000, Channels.Stereo, pcm16)
        val constant = shortsToBytes(*ShortArray(6 * 32) { if (it % 6 == 0) 16384 else 0 })
        val out = bytesToShorts(AudioFlow(source, flowOf(constant)).convertAudio(target).toList().reduce(ByteArray::plus))
        val expectedLeft = kotlin.math.round(16384 * channelMixMatrix(source.channels, target.channels)[0][0]).toInt()
        assertTrue(out.isNotEmpty())
        for (i in out.indices step 2) {
            assertTrue(abs(out[i] - expectedLeft) <= 1, "left sample $i = ${out[i]}, expected $expectedLeft")
            assertEquals(0, out[i + 1].toInt())
        }
    }

    private fun assertClose(expected: Double, actual: Double) =
        assertTrue(abs(expected - actual) < 1e-6, "expected $expected, got $actual")

    private fun shortsToBytes(vararg values: Short): ByteArray = ByteArray(values.size * 2).also { b ->
        values.forEachIndexed { i, v -> b[2 * i] = v.toByte(); b[2 * i + 1] = (v.toInt() shr 8).toByte() }
    }

    private fun shortsToBytes(vararg values: Int): ByteArray = shortsToBytes(*ShortArray(values.size) { values[it].toShort() })

    private fun bytesToShorts(b: ByteArray): ShortArray =
        ShortArray(b.size / 2) { i -> ((b[2 * i + 1].toInt() shl 8) or (b[2 * i].toInt() and 0xFF)).toShort() }
}
