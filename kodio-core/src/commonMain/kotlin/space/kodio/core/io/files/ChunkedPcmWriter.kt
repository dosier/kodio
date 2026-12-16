package space.kodio.core.io.files

/**
 * Collects interleaved little-endian PCM into chunks of whole sample frames.
 *
 * Each chunk holds `chunkBytes` rounded down to a multiple of [frameBytes]; a decoded block that
 * does not fit continues in the next chunk. Only the last chunk is trimmed. A chunk is ready
 * for [poll] as soon as it is full, so a streaming reader can hand it on before the next frame. [expectedBytes]
 * (from a header such as FLAC's STREAMINFO, untrusted) only caps the size of a chunk near the expected end,
 * so an exact value avoids that trim and a wrong one costs at most an extra chunk.
 */
internal class ChunkedPcmWriter(
    private val frameBytes: Int,
    chunkBytes: Int,
    private val expectedBytes: Long = 0L,
) {
    private val chunkCapacity = maxOf(chunkBytes / frameBytes, 1) * frameBytes
    private val ready = ArrayDeque<ByteArray>()
    private var current = EMPTY
    private var used = 0

    var sizeInBytes = 0L
        private set

    /** Returns how many whole sample frames fit in the current chunk, starting a new one if it is full. */
    private fun framesAvailable(): Int {
        if (used == current.size) {
            seal()
            val remainingExpected = expectedBytes - sizeInBytes
            val capacity = if (remainingExpected in frameBytes until chunkCapacity) {
                (remainingExpected / frameBytes * frameBytes).toInt()
            } else {
                chunkCapacity
            }
            current = ByteArray(capacity)
            used = 0
        }
        return (current.size - used) / frameBytes
    }

    private fun seal() {
        if (used == 0) return
        ready += if (used == current.size) current else current.copyOf(used)
    }

    /** Hands a full chunk on at once; the next write then starts a new one. */
    private fun sealIfFull() {
        if (used != 0 && used == current.size) {
            seal()
            current = EMPTY
            used = 0
        }
    }

    /** Removes and returns the oldest completed chunk, or null if none is complete yet. */
    fun poll(): ByteArray? = ready.removeFirstOrNull()

    fun writeInterleaved(channels: Array<IntArray>, blockSize: Int, channelCount: Int, bytesPerSample: Int, shift: Int) {
        var i = 0
        while (i < blockSize) {
            val n = minOf(blockSize - i, framesAvailable())
            val data = current
            var p = used
            val end = i + n
            while (i < end) {
                for (ch in 0 until channelCount) {
                    val v = channels[ch][i] shl shift
                    data[p] = v.toByte()
                    data[p + 1] = (v shr 8).toByte()
                    if (bytesPerSample > 2) data[p + 2] = (v shr 16).toByte()
                    if (bytesPerSample > 3) data[p + 3] = (v shr 24).toByte()
                    p += bytesPerSample
                }
                i++
            }
            sizeInBytes += p - used
            used = p
        }
        sealIfFull()
    }

    fun writeInterleaved(channels: Array<LongArray>, blockSize: Int, channelCount: Int, bytesPerSample: Int, shift: Int) {
        var i = 0
        while (i < blockSize) {
            val n = minOf(blockSize - i, framesAvailable())
            val data = current
            var p = used
            val end = i + n
            while (i < end) {
                for (ch in 0 until channelCount) {
                    val v = channels[ch][i] shl shift
                    data[p] = v.toByte()
                    data[p + 1] = (v shr 8).toByte()
                    if (bytesPerSample > 2) data[p + 2] = (v shr 16).toByte()
                    if (bytesPerSample > 3) data[p + 3] = (v shr 24).toByte()
                    p += bytesPerSample
                }
                i++
            }
            sizeInBytes += p - used
            used = p
        }
        sealIfFull()
    }

    /**
     * Writes the first [count] samples of [samples] as signed 16-bit little-endian. [count] must
     * fill whole sample frames.
     */
    fun writeS16Le(samples: ShortArray, count: Int) {
        val bytes = count * 2
        require(bytes % frameBytes == 0) { "$count samples do not fill whole $frameBytes-byte frames" }
        var i = 0
        while (i < count) {
            val n = minOf((count - i) * 2 / frameBytes, framesAvailable()) * frameBytes / 2
            val data = current
            var p = used
            val end = i + n
            while (i < end) {
                val v = samples[i].toInt()
                data[p] = v.toByte()
                data[p + 1] = (v shr 8).toByte()
                p += 2
                i++
            }
            sizeInBytes += p - used
            used = p
        }
        sealIfFull()
    }

    fun writeSilence(samples: Long) {
        var remaining = samples
        while (remaining > 0) {
            val n = minOf(remaining, framesAvailable().toLong()).toInt()
            // Chunks are fresh arrays and nothing is written past [used]: already silence.
            used += n * frameBytes
            sizeInBytes += n.toLong() * frameBytes
            remaining -= n
        }
        sealIfFull()
    }

    /** Completes the last, possibly partial, chunk; [poll] then returns it. */
    fun finish() {
        seal()
        current = EMPTY
        used = 0
    }

    companion object {
        private val EMPTY = ByteArray(0)

        /**
         * Target chunk size of whole-file decodes (the chunks an [space.kodio.core.AudioRecording]
         * keeps). Well under half of the smallest G1 heap region (1 MB), so no chunk is a JVM
         * "humongous" object: a 1 MiB chunk took two 1 MB regions, or a 2 MB region of its own,
         * which doubled the heap a decoded recording keeps.
         */
        const val WHOLE_FILE_CHUNK_BYTES = 256 shl 10
    }
}
