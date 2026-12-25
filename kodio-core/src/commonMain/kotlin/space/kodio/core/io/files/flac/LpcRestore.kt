package space.kodio.core.io.files.flac

import kotlin.math.floor

/**
 * LPC restore for 32-bit samples: `out[i] += (sum of coefs[j] * out[i - 1 - j]) shr shift` for
 * `i` in `order until blockSize`, where [bits] is the subframe's sample depth and [precision] the
 * coefficient precision.
 *
 * The sum fits in 32 bits when `bits + precision + ceil(log2(order)) <= 32` (libFLAC's rule), and
 * is then computed in Int. Otherwise (for example 24-bit audio with 15-bit coefficients) it needs
 * up to 25 + 15 + 5 = 45 bits and goes to [restoreLpcWide].
 */
internal fun restoreLpc(out: IntArray, coefs: IntArray, order: Int, shift: Int, blockSize: Int, bits: Int, precision: Int) {
    val orderBits = 32 - (order - 1).countLeadingZeroBits() // ceil(log2(order))
    if (bits + precision + orderBits <= 32) {
        restoreLpcWithIntSum(out, coefs, order, shift, blockSize)
    } else {
        restoreLpcWide(out, coefs, order, shift, blockSize)
    }
}

/**
 * [restoreLpc] for sums that may need more than 32 bits, computed exactly with the platform's
 * fastest wide arithmetic: Long where it is native, Double on Kotlin/JS (which emulates Long).
 * Every actual gives the same result as [restoreLpcWithLongSum] for all inputs.
 */
internal expect fun restoreLpcWide(out: IntArray, coefs: IntArray, order: Int, shift: Int, blockSize: Int)

internal fun restoreLpcWithIntSum(out: IntArray, coefs: IntArray, order: Int, shift: Int, blockSize: Int) {
    for (i in order until blockSize) {
        var sum = 0
        var k = i - 1
        for (j in 0 until order) {
            sum += coefs[j] * out[k]
            k--
        }
        out[i] += sum shr shift
    }
}

/** The reference: exact for any Int samples and coefficients of up to 32 bits. */
internal fun restoreLpcWithLongSum(out: IntArray, coefs: IntArray, order: Int, shift: Int, blockSize: Int) {
    for (i in order until blockSize) {
        var sum = 0L
        var k = i - 1
        for (j in 0 until order) {
            sum += coefs[j].toLong() * out[k]
            k--
        }
        out[i] += (sum shr shift).toInt()
    }
}

/**
 * Same result as [restoreLpcWithLongSum] for coefficients of up to 15 bits (FLAC's maximum
 * precision) and shifts of 0..31: each product is below 2^45 and a sum of 32 of them below 2^50,
 * so the Double sum is exact (53-bit mantissa), as are the power-of-two scaling and the floor.
 */
internal fun restoreLpcWithDoubleSum(out: IntArray, coefs: IntArray, order: Int, shift: Int, blockSize: Int) {
    val scale = 1.0 / (1L shl shift).toDouble()
    for (i in order until blockSize) {
        var sum = 0.0
        var k = i - 1
        for (j in 0 until order) {
            sum += coefs[j].toDouble() * out[k]
            k--
        }
        val q = floor(sum * scale)
        out[i] += if (q >= -2147483648.0 && q <= 2147483647.0) q.toInt() else wrapToInt(q)
    }
}

/** Low 32 bits of the integer [q] (|q| < 2^53), as Long.toInt() would give. */
private fun wrapToInt(q: Double): Int {
    val twoTo32 = 4294967296.0
    val low = q - twoTo32 * floor(q / twoTo32) // 0 until 2^32
    return (if (low >= 2147483648.0) low - twoTo32 else low).toInt()
}
