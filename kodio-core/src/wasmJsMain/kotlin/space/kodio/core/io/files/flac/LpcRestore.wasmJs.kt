package space.kodio.core.io.files.flac

/** Wasm has native 64-bit integers; measured as fast as the Double sum used on Kotlin/JS. */
internal actual fun restoreLpcWide(out: IntArray, coefs: IntArray, order: Int, shift: Int, blockSize: Int) =
    restoreLpcWithLongSum(out, coefs, order, shift, blockSize)
