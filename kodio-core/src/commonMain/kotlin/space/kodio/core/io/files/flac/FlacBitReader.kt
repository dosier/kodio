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

    val isByteAligned: Boolean get() = bitPos == 0

    fun alignToByte() {
        if (bitPos != 0) {
            bitPos = 0
            bytePos++
        }
    }

    /** Reads [n] (0..32) bits as an unsigned value. */
    fun readUInt(n: Int): Long {
        if (n == 0) return 0L
        var result = 0L
        var remaining = n
        while (remaining > 0) {
            if (bytePos >= end) throw FlacEndOfDataException()
            val available = 8 - bitPos
            val take = if (remaining < available) remaining else available
            val shift = available - take
            val bits = ((data[bytePos].toInt() and 0xFF) ushr shift) and ((1 shl take) - 1)
            result = (result shl take) or bits.toLong()
            remaining -= take
            bitPos += take
            if (bitPos == 8) {
                bitPos = 0
                bytePos++
            }
        }
        return result
    }

    fun readInt(n: Int): Int = readUInt(n).toInt()

    /** Reads [n] (0..33) bits as a two's complement signed value. */
    fun readSigned(n: Int): Long {
        if (n == 0) return 0L
        val value = if (n > 32) (readUInt(n - 32) shl 32) or readUInt(32) else readUInt(n)
        val signBit = 1L shl (n - 1)
        return (value xor signBit) - signBit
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
}

internal open class FlacFormatException(message: String) : Exception(message)

/** A read ran past the end of the data: the frame (or file) is truncated. */
internal class FlacEndOfDataException : FlacFormatException("Unexpected end of FLAC data")

/**
 * The stream changes sample rate, channel count or bit depth between frames (or its frames
 * disagree with STREAMINFO). Valid FLAC, but not representable as one AudioRecording.
 */
internal class FlacFormatChangeException(message: String) : Exception(message)
