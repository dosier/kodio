package space.kodio.core.io.files.flac

/** Kotlin/JS emulates Long; a Double sum is exact here and many times faster. */
internal actual fun restoreLpcWide(out: IntArray, coefs: IntArray, order: Int, shift: Int, blockSize: Int) =
    restoreLpcWithDoubleSum(out, coefs, order, shift, blockSize)
