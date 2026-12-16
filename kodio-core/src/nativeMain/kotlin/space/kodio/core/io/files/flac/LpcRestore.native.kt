package space.kodio.core.io.files.flac

internal actual fun restoreLpcWide(out: IntArray, coefs: IntArray, order: Int, shift: Int, blockSize: Int) =
    restoreLpcWithLongSum(out, coefs, order, shift, blockSize)
