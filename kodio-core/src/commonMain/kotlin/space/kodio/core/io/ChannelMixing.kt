package space.kodio.core.io

import space.kodio.core.AudioFormat
import space.kodio.core.Channels
import space.kodio.core.Endianness
import space.kodio.core.FloatPrecision
import space.kodio.core.SampleEncoding
import space.kodio.core.SampleLayout
import kotlin.math.round

private const val MINUS_3DB = 0.7071067811865476

/**
 * Gain matrix for converting [from] channels to [to] channels: `out[o] = Σ matrix[o][i] * in[i]`.
 *
 * - 1 → 2 duplicates, 2 → 1 averages (as before multichannel support).
 * - More than 2 → stereo uses the usual ITU-style downmix for the WAV/FLAC speaker order
 *   (FL, FR, FC, LFE, BL, BR, SL, SR): centre and surrounds at −3 dB, LFE dropped.
 *   Each output row is normalized so a full-scale input cannot clip.
 * - More than 2 → mono is the average of the stereo downmix.
 * - Mono or stereo → more channels fills the front left/right pair and leaves the rest silent.
 * - Any other N → M copies the first min(N, M) channels and silences the rest.
 */
internal fun channelMixMatrix(from: Channels, to: Channels): Array<DoubleArray> {
    val n = from.count
    val m = to.count
    if (n == m) return Array(m) { o -> DoubleArray(n) { i -> if (i == o) 1.0 else 0.0 } }

    return when {
        n == 1 && m == 2 -> arrayOf(doubleArrayOf(1.0), doubleArrayOf(1.0))
        n == 2 && m == 1 -> arrayOf(doubleArrayOf(0.5, 0.5))
        n > 2 && m == 2 -> stereoDownmix(n)
        n > 2 && m == 1 -> {
            val (left, right) = stereoDownmix(n)
            arrayOf(DoubleArray(n) { i -> (left[i] + right[i]) / 2 })
        }
        n == 1 -> Array(m) { o -> doubleArrayOf(if (o < 2) 1.0 else 0.0) }
        n == 2 -> Array(m) { o -> DoubleArray(2) { i -> if (i == o) 1.0 else 0.0 } }
        else -> Array(m) { o -> DoubleArray(n) { i -> if (i == o) 1.0 else 0.0 } }
    }
}

/** Left/right rows of a normalized downmix from [n] (> 2) channels in WAV/FLAC order. */
private fun stereoDownmix(n: Int): Array<DoubleArray> {
    val left = DoubleArray(n)
    val right = DoubleArray(n)
    fun both(i: Int, gain: Double) { left[i] = gain; right[i] = gain }

    when (n) {
        3 -> { // FL FR FC
            left[0] = 1.0; right[1] = 1.0; both(2, MINUS_3DB)
        }
        4 -> { // FL FR BL BR (quad)
            left[0] = 1.0; right[1] = 1.0; left[2] = MINUS_3DB; right[3] = MINUS_3DB
        }
        5 -> { // FL FR FC BL BR
            left[0] = 1.0; right[1] = 1.0; both(2, MINUS_3DB); left[3] = MINUS_3DB; right[4] = MINUS_3DB
        }
        6 -> { // FL FR FC LFE BL BR (5.1)
            left[0] = 1.0; right[1] = 1.0; both(2, MINUS_3DB); left[4] = MINUS_3DB; right[5] = MINUS_3DB
        }
        7 -> { // FL FR FC LFE BC SL SR (6.1)
            left[0] = 1.0; right[1] = 1.0; both(2, MINUS_3DB); both(4, 0.5); left[5] = MINUS_3DB; right[6] = MINUS_3DB
        }
        8 -> { // FL FR FC LFE BL BR SL SR (7.1)
            left[0] = 1.0; right[1] = 1.0; both(2, MINUS_3DB)
            left[4] = MINUS_3DB; right[5] = MINUS_3DB; left[6] = MINUS_3DB; right[7] = MINUS_3DB
        }
        else -> { // No standard layout: alternate channels left/right.
            for (i in 0 until n) if (i % 2 == 0) left[i] = 1.0 else right[i] = 1.0
        }
    }
    normalize(left)
    normalize(right)
    return arrayOf(left, right)
}

private fun normalize(row: DoubleArray) {
    val sum = row.sum()
    if (sum > 1.0) for (i in row.indices) row[i] /= sum
}

/** Applies [matrix] to interleaved [samples] with [inChannels] channels. */
internal fun mixInterleaved(samples: DoubleArray, inChannels: Int, matrix: Array<DoubleArray>): DoubleArray {
    val outChannels = matrix.size
    val frames = samples.size / inChannels
    val out = DoubleArray(frames * outChannels)
    for (f in 0 until frames) {
        val inBase = f * inChannels
        val outBase = f * outChannels
        for (o in 0 until outChannels) {
            val row = matrix[o]
            var acc = 0.0
            for (i in 0 until inChannels) {
                val g = row[i]
                if (g != 0.0) acc += g * samples[inBase + i]
            }
            out[outBase + o] = acc
        }
    }
    return out
}

/**
 * Fast same-rate channel conversion for multichannel audio (either side has more than two channels),
 * avoiding the BigDecimal pipeline. Returns null if the formats are not a pure channel remap of
 * interleaved signed PCM or float.
 *
 * The returned factory creates a stateful converter per collection: chunks need not be frame-aligned.
 */
internal fun fastMultichannelConverter(
    source: AudioFormat,
    target: AudioFormat,
): (() -> (ByteArray) -> ByteArray)? {
    if (source.sampleRate != target.sampleRate) return null
    if (source.channels == target.channels) return null
    if (source.channels.count <= 2 && target.channels.count <= 2) return null
    val reader = SampleCodec.of(source.encoding) ?: return null
    val writer = SampleCodec.of(target.encoding) ?: return null
    val matrix = channelMixMatrix(source.channels, target.channels)
    val inChannels = source.channels.count
    val outChannels = target.channels.count
    val inFrameBytes = inChannels * reader.bytes

    return {
        var carry = ByteArray(0)
        val converter: (ByteArray) -> ByteArray = { chunk ->
            val data = if (carry.isEmpty()) chunk else carry + chunk
            val frames = data.size / inFrameBytes
            val used = frames * inFrameBytes
            carry = if (used < data.size) data.copyOfRange(used, data.size) else ByteArray(0)

            val samples = DoubleArray(frames * inChannels) { i -> reader.read(data, i * reader.bytes) }
            val mixed = mixInterleaved(samples, inChannels, matrix)
            val out = ByteArray(frames * outChannels * writer.bytes)
            for (i in mixed.indices) writer.write(out, i * writer.bytes, mixed[i])
            out
        }
        converter
    }
}

/** Reads/writes one interleaved sample as a normalized double in [-1, 1]. */
private class SampleCodec(
    val bytes: Int,
    val read: (ByteArray, Int) -> Double,
    val write: (ByteArray, Int, Double) -> Unit,
) {
    companion object {
        fun of(encoding: SampleEncoding): SampleCodec? = when (encoding) {
            is SampleEncoding.PcmInt -> {
                if (!encoding.signed || !encoding.packed || encoding.layout != SampleLayout.Interleaved) null
                else intCodec(encoding.bitDepth.bits / 8, encoding.endianness == Endianness.Little)
            }
            is SampleEncoding.PcmFloat -> {
                if (encoding.layout != SampleLayout.Interleaved) null
                else when (encoding.precision) {
                    FloatPrecision.F32 -> SampleCodec(
                        4,
                        { b, o -> Float.fromBits(readLe(b, o, 4).toInt()).toDouble() },
                        { b, o, v -> writeLe(b, o, 4, v.coerceIn(-1.0, 1.0).toFloat().toRawBits().toLong()) },
                    )
                    FloatPrecision.F64 -> SampleCodec(
                        8,
                        { b, o -> Double.fromBits(readLe(b, o, 8)) },
                        { b, o, v -> writeLe(b, o, 8, v.coerceIn(-1.0, 1.0).toRawBits()) },
                    )
                }
            }
        }

        private fun intCodec(bytes: Int, littleEndian: Boolean): SampleCodec {
            val bits = bytes * 8
            val scale = (1L shl (bits - 1)).toDouble()
            val max = (1L shl (bits - 1)) - 1
            val min = -(1L shl (bits - 1))
            return SampleCodec(
                bytes,
                { b, o ->
                    val raw = if (littleEndian) readLe(b, o, bytes) else readBe(b, o, bytes)
                    val signed = (raw shl (64 - bits)) shr (64 - bits)
                    signed / scale
                },
                { b, o, v ->
                    val q = round(v.coerceIn(-1.0, 1.0) * scale).toLong().coerceIn(min, max)
                    if (littleEndian) writeLe(b, o, bytes, q) else writeBe(b, o, bytes, q)
                },
            )
        }

        private fun readLe(b: ByteArray, o: Int, n: Int): Long {
            var v = 0L
            for (k in 0 until n) v = v or ((b[o + k].toLong() and 0xFF) shl (8 * k))
            return v
        }

        private fun readBe(b: ByteArray, o: Int, n: Int): Long {
            var v = 0L
            for (k in 0 until n) v = (v shl 8) or (b[o + k].toLong() and 0xFF)
            return v
        }

        private fun writeLe(b: ByteArray, o: Int, n: Int, v: Long) {
            for (k in 0 until n) b[o + k] = (v shr (8 * k)).toByte()
        }

        private fun writeBe(b: ByteArray, o: Int, n: Int, v: Long) {
            for (k in 0 until n) b[o + k] = (v shr (8 * (n - 1 - k))).toByte()
        }
    }
}
