package space.kodio.core.io.files.flac

/**
 * MSB-first bit reader over a [ByteArray], as used by FLAC frames.
 *
 * Reads past [end] throw [FlacEndOfDataException] so truncated files fail cleanly.
 */
internal class FlacBitReader(
    private val data: ByteArray,
    start: Int,
    private val end: Int = data.size,
) {
    /** Index of the byte holding the next unread bit. */
    var bytePos: Int = start
        private set

    /** Number of bits already consumed from [bytePos] (0..7). */
    private var bitPos: Int = 0

    fun alignToByte() {
        if (bitPos != 0) {
            bitPos = 0
            bytePos++
        }
    }

    /**
     * Reads [n] (0..32) bits and returns them right-aligned in an Int; for n = 32 that is the raw
     * bit pattern. Int-only arithmetic: Kotlin/JS emulates Long, so the hot paths avoid it.
     */
    fun readBits(n: Int): Int {
        if (n == 0) return 0
        val p = bytePos
        if (bitPos + n <= 32 && p + 4 <= end) {
            val word = word(p) shl bitPos
            val consumed = bitPos + n
            bytePos = p + (consumed ushr 3)
            bitPos = consumed and 7
            return word ushr (32 - n)
        }
        var result = 0
        var remaining = n
        while (remaining > 0) {
            if (bytePos >= end) throw FlacEndOfDataException()
            val available = 8 - bitPos
            val take = if (remaining < available) remaining else available
            val shift = available - take
            val bits = ((data[bytePos].toInt() and 0xFF) ushr shift) and ((1 shl take) - 1)
            result = (result shl take) or bits
            remaining -= take
            bitPos += take
            if (bitPos == 8) {
                bitPos = 0
                bytePos++
            }
        }
        return result
    }

    /** Big-endian 32-bit word at [p]; the caller checks `p + 4 <= end`. */
    private fun word(p: Int): Int =
        (data[p].toInt() shl 24) or ((data[p + 1].toInt() and 0xFF) shl 16) or
            ((data[p + 2].toInt() and 0xFF) shl 8) or (data[p + 3].toInt() and 0xFF)

    /** Reads [n] (0..63) bits as an unsigned value. */
    fun readUInt(n: Int): Long {
        if (n <= 32) return readBits(n).toLong() and 0xFFFFFFFFL
        val high = readBits(n - 32).toLong() and 0xFFFFFFFFL
        return (high shl 32) or (readBits(32).toLong() and 0xFFFFFFFFL)
    }

    fun readInt(n: Int): Int = readBits(n)

    /** Reads [n] (0..32) bits as a two's complement signed value. */
    fun readSignedInt(n: Int): Int {
        if (n == 0) return 0
        val shift = 32 - n
        return (readBits(n) shl shift) shr shift
    }

    /** Reads [n] (0..33) bits as a two's complement signed value. */
    fun readSigned(n: Int): Long {
        if (n <= 32) return readSignedInt(n).toLong()
        val high = readSignedInt(n - 32).toLong()
        return (high shl 32) or readUInt(32)
    }

    /** Counts zero bits up to (and consuming) the next one bit. */
    fun readUnary(): Int {
        var count = 0
        while (true) {
            if (bytePos >= end) throw FlacEndOfDataException()
            val current = (data[bytePos].toInt() shl bitPos) and 0xFF
            if (current == 0) {
                count += 8 - bitPos
                bitPos = 0
                bytePos++
                continue
            }
            val leadingZeros = current.countLeadingZeroBits() - 24
            count += leadingZeros
            bitPos += leadingZeros + 1
            if (bitPos == 8) {
                bitPos = 0
                bytePos++
            }
            return count
        }
    }

    /** Reads a Rice-coded, zigzag-folded signed residual with parameter [k]. */
    fun readRice(k: Int): Long {
        val quotient = readUnary().toLong()
        val folded = (quotient shl k) or readUInt(k)
        return (folded ushr 1) xor -(folded and 1L)
    }

    /**
     * Reads [count] Rice-coded residuals with parameter [k] (0..30) into `out[from until from + count]`,
     * in 32-bit arithmetic as libFLAC does: a residual of a valid stream fits in 32 bits.
     */
    fun readRiceBlock(out: IntArray, from: Int, count: Int, k: Int) {
        val data = data
        val end = end
        var p = bytePos
        var bo = bitPos
        for (i in from until from + count) {
            // Unary quotient, a 32-bit word at a time where the data allows.
            var q = 0
            while (true) {
                if (p + 4 <= end) {
                    val w = word(p) shl bo
                    if (w == 0) {
                        q += 32 - bo
                        p += 4
                        bo = 0
                        continue
                    }
                    val zeros = w.countLeadingZeroBits()
                    q += zeros
                    val consumed = bo + zeros + 1
                    p += consumed ushr 3
                    bo = consumed and 7
                    break
                }
                if (p >= end) {
                    bytePos = p; bitPos = bo
                    throw FlacEndOfDataException()
                }
                val current = (data[p].toInt() shl bo) and 0xFF
                if (current == 0) {
                    q += 8 - bo
                    p++
                    bo = 0
                    continue
                }
                val zeros = current.countLeadingZeroBits() - 24
                q += zeros
                bo += zeros + 1
                if (bo == 8) {
                    bo = 0
                    p++
                }
                break
            }
            var low = 0
            if (k > 0) {
                if (bo + k <= 32 && p + 4 <= end) {
                    low = (word(p) shl bo) ushr (32 - k)
                    val consumed = bo + k
                    p += consumed ushr 3
                    bo = consumed and 7
                } else {
                    bytePos = p; bitPos = bo
                    low = readBits(k)
                    p = bytePos; bo = bitPos
                }
            }
            val folded = (q shl k) or low
            out[i] = (folded ushr 1) xor -(folded and 1)
        }
        bytePos = p
        bitPos = bo
    }
}

internal open class FlacFormatException(message: String) : Exception(message)

/** A read ran past the end of the data: the frame (or file) is truncated. */
internal class FlacEndOfDataException : FlacFormatException("Unexpected end of FLAC data")

/**
 * The stream changes sample rate, channel count or bit depth between frames (or its frames
 * disagree with STREAMINFO). Valid FLAC, but not representable as one AudioRecording.
 */
internal class FlacFormatChangeException(message: String) : Exception(message)
