package space.kodio.core.io.files

import kotlinx.io.Buffer
import kotlinx.io.Source
import space.kodio.core.AudioFormat
import space.kodio.core.io.AudioSource
import space.kodio.core.util.namedLogger

private val logger = namedLogger("PcmPassThrough")

/**
 * Streams the uncompressed sample data of a WAV, AIFF or AU file: reads [source] (positioned at
 * the first sample) in chunks of whole sample frames and converts each chunk to [format].
 *
 * @param dataBytes length of the sample data the header gives, or null to read to the end of
 *   [source]. A trailing partial sample frame is dropped. Input that ends before [dataBytes]
 *   (a cut file) ends the stream with the whole frames read so far.
 * @param bigEndianSampleBytes the sample width to byte-swap from big-endian, or 0 if the data is
 *   already little-endian (as [format] says).
 * @param dataOffset bytes of [source] before the sample data (the header), and [inputBytes] the
 *   size of the whole input if known. With [inputBytes], [expectedByteCount] is exactly what the
 *   stream emits, also when [dataBytes] is unknown or runs past the input (a cut file); without
 *   it, [expectedByteCount] is [dataBytes] (null if unknown), and a cut source ends short of it.
 */
internal class PcmPassThroughStream(
    private val source: Source,
    override val format: AudioFormat,
    private val dataBytes: Long?,
    chunkBytes: Int,
    private val bigEndianSampleBytes: Int,
    private val label: String,
    dataOffset: Long,
    inputBytes: Long?,
) : StreamingPcmDecoder {
    private val frameBytes = format.bytesPerFrame
    private val chunkCapacity = maxOf(chunkBytes / frameBytes, 1) * frameBytes
    private val wholeFrameBytes: Long? = dataBytes?.let { it / frameBytes * frameBytes }
    private var remaining = wholeFrameBytes ?: Long.MAX_VALUE
    private var ended = false
    private var produced = 0L
    private var failure: Throwable? = null // thrown once the whole frames read before it are handed out

    override val expectedByteCount: Long? = when {
        inputBytes == null -> wholeFrameBytes
        else -> {
            // The stream reads to the header's length or the end of the input, whichever comes
            // first, and drops a trailing partial frame: that length is known now. Publishing it
            // (rather than null for an unknown or cut length) lets players buffer the whole file.
            val inputDataBytes = (inputBytes - dataOffset).coerceAtLeast(0L)
            if (dataBytes != null && dataBytes > inputDataBytes) {
                logger.debug { "$label header announces $dataBytes data bytes, the input holds $inputDataBytes" }
            }
            minOf(dataBytes ?: Long.MAX_VALUE, inputDataBytes) / frameBytes * frameBytes
        }
    }

    override fun nextChunk(): ByteArray? {
        failure?.let { throw it }
        if (ended || remaining == 0L) return null
        val want = minOf(chunkCapacity.toLong(), remaining).toInt()
        val chunk = ByteArray(want)
        var n = 0
        try {
            while (n < want) {
                val read = source.readAtMostTo(chunk, n, want)
                if (read < 0) break
                n += read
            }
        } catch (e: Throwable) {
            // As the other decoders do: hand out the whole frames read so far, then throw.
            failure = e
            if (n < frameBytes) throw e
        }
        var size = want
        if (n < want) {
            size = n / frameBytes * frameBytes
            if (failure == null) {
                ended = true
                if (dataBytes != null) {
                    logger.warn { "$label data ends after ${produced + n} of the $dataBytes bytes its header announces" }
                }
                if (size == 0) return null
            }
        }
        remaining -= size
        produced += size
        val out = if (size == want) chunk else chunk.copyOf(size)
        if (bigEndianSampleBytes > 1) out.swapSamplesInPlace(bigEndianSampleBytes)
        return out
    }
}

/** Reverses the bytes of each [width]-byte sample, in place. */
private fun ByteArray.swapSamplesInPlace(width: Int) {
    var i = 0
    val end = size - width
    while (i <= end) {
        var a = i
        var b = i + width - 1
        while (a < b) {
            val t = this[a]
            this[a] = this[b]
            this[b] = t
            a++
            b--
        }
        i += width
    }
}

/** Decodes the rest of this stream into one [AudioSource]. */
internal fun StreamingPcmDecoder.readAllToAudioSource(): AudioSource {
    val pcm = Buffer()
    while (true) pcm.write(nextChunk() ?: break)
    return AudioSource.of(format, pcm)
}

/** Decodes the rest of this stream into the chunks it produces. */
internal fun StreamingPcmDecoder.readAllToDecodedPcm(): DecodedPcm {
    val chunks = ArrayList<ByteArray>()
    while (true) chunks += nextChunk() ?: break
    return DecodedPcm(format, chunks)
}
