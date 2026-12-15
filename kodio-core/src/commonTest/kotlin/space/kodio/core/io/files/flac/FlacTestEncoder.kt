package space.kodio.core.io.files.flac

/**
 * A minimal FLAC encoder for decoder tests: frames of FIXED or LPC subframes whose residuals are
 * computed here with 64-bit arithmetic, so a correct decoder must reproduce the input samples.
 */
internal object FlacTestEncoder {

    class BitWriter {
        private var bytes = ByteArray(1024)
        private var bitCount = 0L

        val size: Int get() = ((bitCount + 7) / 8).toInt()

        /** Writes the low [n] (0..64) bits of [value], most significant first. */
        fun write(value: Long, n: Int) {
            for (i in n - 1 downTo 0) {
                val byte = (bitCount ushr 3).toInt()
                if (byte >= bytes.size) bytes = bytes.copyOf(bytes.size * 2)
                if ((value ushr i) and 1L != 0L) {
                    bytes[byte] = (bytes[byte].toInt() or (0x80 ushr (bitCount and 7).toInt())).toByte()
                }
                bitCount++
            }
        }

        fun write(value: Int, n: Int) = write(value.toLong(), n)

        fun alignToByte() {
            while (bitCount % 8 != 0L) bitCount++
        }

        fun toByteArray(): ByteArray = bytes.copyOf(size)
    }

    sealed interface Subframe {
        /** FIXED prediction of [order] (0..4). */
        class Fixed(val order: Int) : Subframe

        /** LPC prediction with quantized [coefs] (newest sample first), [precision] bits each. */
        class Lpc(val coefs: IntArray, val precision: Int, val shift: Int) : Subframe
    }

    /** "fLaC" and a STREAMINFO block (MD5 left zero). */
    fun streamHeader(sampleRate: Int, channels: Int, bitsPerSample: Int, blockSize: Int, totalSamples: Long): ByteArray {
        val w = BitWriter()
        for (c in "fLaC") w.write(c.code, 8)
        w.write(1, 1) // last metadata block
        w.write(0, 7) // STREAMINFO
        w.write(34, 24)
        w.write(blockSize, 16)
        w.write(blockSize, 16)
        w.write(0, 24)
        w.write(0, 24)
        w.write(sampleRate, 20)
        w.write(channels - 1, 3)
        w.write(bitsPerSample - 1, 5)
        w.write(totalSamples, 36)
        repeat(16) { w.write(0, 8) }
        return w.toByteArray()
    }

    /**
     * One frame (block size code 7, sample rate from STREAMINFO) coding [channels] (the coded
     * channels: for left/side the second is the side channel) with [subframes], numbered [number].
     */
    fun frame(
        number: Int,
        bitsPerSample: Int,
        channelCode: Int,
        channels: List<LongArray>,
        subframes: List<Subframe>,
    ): ByteArray {
        val blockSize = channels[0].size
        val sampleSizeCode = when (bitsPerSample) { 8 -> 1; 12 -> 2; 16 -> 4; 20 -> 5; 24 -> 6; 32 -> 7; else -> error("bits") }
        val w = BitWriter()
        w.write(0xFFF8, 16)
        w.write(7, 4)
        w.write(0, 4)
        w.write(channelCode, 4)
        w.write(sampleSizeCode, 3)
        w.write(0, 1)
        for (b in FlacFixtures.codedNumber(number)) w.write(b.toInt() and 0xFF, 8)
        w.write(blockSize - 1, 16)
        val headerBytes = w.toByteArray()
        w.write(crc8(headerBytes, 0, headerBytes.size), 8)
        for ((ch, samples) in channels.withIndex()) {
            val side = (channelCode == 8 && ch == 1) || (channelCode == 9 && ch == 0) || (channelCode == 10 && ch == 1)
            subframe(w, samples, bitsPerSample + if (side) 1 else 0, subframes[ch])
        }
        w.alignToByte()
        val body = w.toByteArray()
        w.write(crc16(body, 0, body.size), 16)
        return w.toByteArray()
    }

    private fun subframe(w: BitWriter, x: LongArray, bits: Int, subframe: Subframe) {
        w.write(0, 1)
        val order: Int
        val residual: LongArray
        when (subframe) {
            is Subframe.Fixed -> {
                order = subframe.order
                w.write(8 + order, 6)
                w.write(0, 1)
                for (i in 0 until order) w.write(x[i], bits)
                residual = LongArray(x.size - order) { n ->
                    val i = n + order
                    x[i] - when (order) {
                        0 -> 0L
                        1 -> x[i - 1]
                        2 -> 2 * x[i - 1] - x[i - 2]
                        3 -> 3 * x[i - 1] - 3 * x[i - 2] + x[i - 3]
                        else -> 4 * x[i - 1] - 6 * x[i - 2] + 4 * x[i - 3] - x[i - 4]
                    }
                }
            }
            is Subframe.Lpc -> {
                val c = subframe.coefs
                order = c.size
                w.write(31 + order, 6)
                w.write(0, 1)
                for (i in 0 until order) w.write(x[i], bits)
                w.write(subframe.precision - 1, 4)
                w.write(subframe.shift, 5)
                for (coef in c) w.write(coef, subframe.precision)
                residual = LongArray(x.size - order) { n ->
                    val i = n + order
                    var sum = 0L
                    for (j in 0 until order) sum += c[j].toLong() * x[i - 1 - j]
                    x[i] - (sum shr subframe.shift)
                }
            }
        }
        for (r in residual) require(r in Int.MIN_VALUE..Int.MAX_VALUE) { "residual $r does not fit in 32 bits" }
        // Rice coding, method 1 (5-bit parameters), partition order 0, best parameter.
        val folded = LongArray(residual.size) { if (residual[it] >= 0) 2 * residual[it] else -2 * residual[it] - 1 }
        val k = (0..30).minBy { k -> folded.sumOf { (it ushr k) + 1 + k } }
        w.write(1, 2)
        w.write(0, 4)
        w.write(k, 5)
        for (f in folded) {
            val q = f ushr k
            for (z in 0 until q) w.write(0, 1)
            w.write(1, 1)
            w.write(f, k)
        }
    }
}
