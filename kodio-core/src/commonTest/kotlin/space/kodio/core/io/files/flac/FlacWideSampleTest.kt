package space.kodio.core.io.files.flac

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import space.kodio.core.io.files.flac.FlacFixtures.pcmBytes
import space.kodio.core.io.files.flac.FlacTestEncoder.Subframe

/**
 * Sources of up to 24 bits decode with 32-bit samples, and LPC sums that can exceed 32 bits go to
 * a wide restore (Double on Kotlin/JS). These check both against 64-bit references.
 */
class FlacWideSampleTest {

    @Test
    fun wideLpcRestoreMatchesLongReferenceForAnyInput() {
        val random = Random(1234)
        repeat(400) { round ->
            val order = 1 + round % 32
            val shift = round % 16
            val blockSize = order + 64
            val coefs = IntArray(order) { random.nextInt(-(1 shl 14), 1 shl 14) }
            // Any 32-bit history, not only valid samples: all variants must still agree.
            val samples = IntArray(blockSize) {
                if (round % 2 == 0) random.nextInt() else random.nextInt(-(1 shl 24), 1 shl 24)
            }
            val expected = samples.copyOf().also { restoreLpcWithLongSum(it, coefs, order, shift, blockSize) }
            assertContentEquals(expected, samples.copyOf().also { restoreLpcWide(it, coefs, order, shift, blockSize) })
            assertContentEquals(expected, samples.copyOf().also { restoreLpcWithDoubleSum(it, coefs, order, shift, blockSize) })
        }
    }

    @Test
    fun lpcRestoreIsExactAtTheIntSumLimit() {
        // bits + precision + ceil(log2(order)) == 32 still takes the Int sum: worst-case operands.
        val bits = 12
        val order = 32
        val shift = 14
        val blockSize = 512
        val random = Random(12)
        val full = (1 shl (bits - 1)) - 1
        val coefs = IntArray(order) { j -> if (j % 2 == 0) -(1 shl 14) else (1 shl 14) - 1 }
        val target = IntArray(blockSize) { i ->
            val v = full - random.nextInt(0, 8)
            if (i % 2 == 0) v else -v - 1
        }
        // Residuals from a 64-bit prediction, as an encoder would write them.
        val samples = target.copyOf()
        for (i in order until blockSize) {
            var sum = 0L
            for (j in 0 until order) sum += coefs[j].toLong() * target[i - 1 - j]
            samples[i] = (target[i] - (sum shr shift)).toInt()
        }
        restoreLpc(samples, coefs, order, shift, blockSize, bits, precision = 15)
        assertContentEquals(target, samples)
    }

    @Test
    fun twentyFourBitOrder32LpcWithFullScaleSamplesIsBitExact() {
        val blockSize = 1024
        val random = Random(24)
        val full = (1 shl 23) - 1
        // Alternating near-full-scale samples with coefficients of matching alternating sign:
        // every product has the same sign, so the sum reaches about 2^42, far past 32 bits.
        val left = LongArray(blockSize) { i ->
            val v = full - random.nextInt(0, 1 shl 12)
            (if (i % 2 == 0) v else -v).toLong()
        }
        val right = LongArray(blockSize) { i -> -left[i] / 2 + random.nextInt(-1000, 1000) }
        val side = LongArray(blockSize) { left[it] - right[it] } // 25 bits
        val coefs = IntArray(32) { j -> if (j % 2 == 0) -((1 shl 14) - 1 - j) else (1 shl 14) - 1 - j }
        val lpc = Subframe.Lpc(coefs, precision = 15, shift = 15)
        val frame = FlacTestEncoder.frame(0, 24, channelCode = 8, listOf(left, side), listOf(lpc, lpc))
        val bytes = FlacTestEncoder.streamHeader(96_000, 2, 24, blockSize, blockSize.toLong()) + frame

        val result = FlacDecoder.decode(bytes)
        assertEquals(24, result.bitsPerSample)
        assertEquals(0L, result.damage.concealedSamples)
        assertContentEquals(interleave(listOf(left, right), bytesPerSample = 3, shift = 0), result.pcmBytes())
    }

    @Test
    fun thirtyTwoBitStreamIsBitExact() {
        val blockSize = 2048
        val random = Random(32)
        val amplitude = Int.MAX_VALUE - (1 shl 20)
        val left = LongArray(blockSize) { i ->
            (amplitude * kotlin.math.sin(i * 0.01)).toLong() + random.nextInt(-64, 64)
        }
        val right = LongArray(blockSize) { i -> -left[i] + random.nextInt(-64, 64) }
        val side = LongArray(blockSize) { left[it] - right[it] } // up to 33 bits
        // x[n] ~ 2cos(w) x[n-1] - x[n-2], in 15-bit coefficients with shift 13.
        val c0 = kotlin.math.round(2 * kotlin.math.cos(0.01) * (1 shl 13)).toInt()
        val lpc = Subframe.Lpc(intArrayOf(c0, -(1 shl 13)), precision = 15, shift = 13)
        val frame0 = FlacTestEncoder.frame(0, 32, channelCode = 8, listOf(left, side), listOf(lpc, Subframe.Fixed(2)))
        val frame1 = FlacTestEncoder.frame(1, 32, channelCode = 1, listOf(left, right), listOf(Subframe.Fixed(3), lpc))
        val bytes = FlacTestEncoder.streamHeader(48_000, 2, 32, blockSize, 2L * blockSize) + frame0 + frame1

        val result = FlacDecoder.decode(bytes)
        assertEquals(32, result.bitsPerSample)
        assertEquals(0L, result.damage.concealedSamples)
        val expectedFrame = interleave(listOf(left, right), bytesPerSample = 4, shift = 0)
        assertContentEquals(expectedFrame + expectedFrame, result.pcmBytes())
    }

    private fun interleave(channels: List<LongArray>, bytesPerSample: Int, shift: Int): ByteArray {
        val n = channels[0].size
        val out = ByteArray(n * channels.size * bytesPerSample)
        var p = 0
        for (i in 0 until n) {
            for (ch in channels) {
                val v = ch[i] shl shift
                for (b in 0 until bytesPerSample) out[p++] = (v shr (8 * b)).toByte()
            }
        }
        return out
    }
}
