package space.kodio.core.io.files.flac

import kotlinx.io.Buffer
import kotlinx.io.Source
import kotlinx.io.readByteArray
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import space.kodio.core.AudioFormat
import space.kodio.core.Channels
import space.kodio.core.Endianness
import space.kodio.core.IntBitDepth
import space.kodio.core.SampleEncoding
import space.kodio.core.SampleLayout
import space.kodio.core.io.AudioSource
import space.kodio.core.io.files.AudioFileFormat
import space.kodio.core.io.files.AudioFileReadError
import space.kodio.core.io.files.DecodedPcm
import space.kodio.core.io.files.StreamingPcmDecoder
import space.kodio.core.io.files.metadata.AudioEncodingInfo
import space.kodio.core.io.files.metadata.AudioFileMetadata
import space.kodio.core.io.files.metadata.vorbisCommentsToTags
import space.kodio.core.util.namedLogger

private val logger = namedLogger("AudioFlac")

internal fun readFlac(source: Source): AudioSource {
    val pcm = decodeFlacToPcm(source.readByteArray())
    return AudioSource.of(pcm.format, Buffer().apply { pcm.chunks.forEach { write(it) } })
}

internal fun readFlacMetadata(source: Source): AudioFileMetadata = readFlacMetadataBytes(source.readByteArray())

/** Decodes a whole FLAC file; the PCM chunks come straight from [FlacDecoder], uncopied. */
internal fun decodeFlacToPcm(bytes: ByteArray): DecodedPcm {
    val decoded = flacErrors {
        val header = parseFlacStreamHeader(bytes)
        // Reject >2 channels before spending time decoding: Kodio's Channels is mono/stereo only.
        channelsFor(header.streamInfo.channels)
        FlacDecoder.decode(bytes, header)
    }
    val format = pcmFormat(decoded.sampleRate, decoded.channels, decoded.bitsPerSample)
    logger.info {
        "Decoded FLAC: ${decoded.sizeInBytes} PCM bytes, ${format.sampleRate}Hz ${format.channels}"
    }
    return DecodedPcm(format, decoded.chunks)
}

/**
 * Reads the FLAC header from [source] and returns a decoder for the frames that follow; see
 * [space.kodio.core.io.files.AudioFileCodec.openStream]. [windowBytes] overrides the initial
 * input window (tests). [inputBytes], the size of the whole file if known, rules out a STREAMINFO
 * total that cannot be right; see [plausibleTotalBytes].
 */
internal fun openFlacStream(
    source: Source,
    chunkBytes: (AudioFormat) -> Int,
    windowBytes: Int = 0,
    inputBytes: Long? = null,
): StreamingPcmDecoder {
    val header = flacErrors { readFlacStreamHeader(source) }
    val info = header.streamInfo
    val format = pcmFormat(info.sampleRate, info.channels, FlacDecoder.outputBitsFor(info.bitsPerSample))
    val decoder = FlacStreamDecoder.open(source, header, chunkBytes(format), windowBytes)
    return FlacPcmStream(decoder, format, plausibleTotalBytes(header, decoder.frameBytes, inputBytes))
}

/**
 * The PCM bytes STREAMINFO's total announces, or null if it gives none or cannot be right: the
 * frames of a file take at most about their uncompressed size (VERBATIM subframes, a side
 * channel's extra bit, frame headers), so frame data beyond 9/8 of the announced PCM (plus 4 KiB)
 * means the total is too small (IETF faulty/05).
 */
private fun plausibleTotalBytes(header: FlacStreamHeader, frameBytes: Int, inputBytes: Long?): Long? {
    val announced = header.streamInfo.totalSamples.takeIf { it > 0 }?.let { it * frameBytes } ?: return null
    if (inputBytes != null && inputBytes - header.firstFrameOffset > announced + announced / 8 + 4096) {
        logger.debug { "FLAC STREAMINFO announces $announced PCM bytes for ${inputBytes - header.firstFrameOffset} bytes of frames" }
        return null
    }
    return announced
}

private class FlacPcmStream(
    private val decoder: FlacStreamDecoder,
    override val format: AudioFormat,
    override val expectedByteCount: Long?,
) : StreamingPcmDecoder {

    override fun nextChunk(): ByteArray? = flacErrors { decoder.nextChunk() }
}

/** Maps decoder exceptions to the public [AudioFileReadError]s. */
private inline fun <T> flacErrors(block: () -> T): T = try {
    block()
} catch (e: FlacFormatException) {
    throw AudioFileReadError.InvalidFile("Failed to decode FLAC: ${e.message}", e)
} catch (e: FlacFormatChangeException) {
    throw AudioFileReadError.UnsupportedFormat("Unsupported FLAC stream: ${e.message}", e)
}

/** Interleaved signed little-endian PCM as [FlacDecoder] writes it. */
private fun pcmFormat(sampleRate: Int, channels: Int, bitsPerSample: Int): AudioFormat = AudioFormat(
    sampleRate = sampleRate,
    channels = channelsFor(channels),
    encoding = SampleEncoding.PcmInt(
        bitDepth = when (bitsPerSample) {
            16 -> IntBitDepth.Sixteen
            24 -> IntBitDepth.TwentyFour
            else -> IntBitDepth.ThirtyTwo
        },
        endianness = Endianness.Little,
        layout = SampleLayout.Interleaved,
        signed = true,
    ),
)

internal fun readFlacMetadataBytes(bytes: ByteArray): AudioFileMetadata {
    val header = try {
        parseFlacStreamHeader(bytes)
    } catch (e: FlacFormatException) {
        throw AudioFileReadError.InvalidFile("Invalid FLAC header: ${e.message}", e)
    }
    val info = header.streamInfo
    val duration: Duration? = if (info.totalSamples > 0) {
        (info.totalSamples * 1_000_000L / info.sampleRate).microseconds
    } else {
        null
    }
    val audioBytes = (bytes.size - header.firstFrameOffset).toLong()
    // Null when STREAMINFO under-reports the length so much that the rate does not fit an Int.
    val bitrate = if (info.totalSamples > 0 && audioBytes > 0) {
        (audioBytes * 8L * info.sampleRate / info.totalSamples).takeIf { it <= Int.MAX_VALUE }?.toInt()
    } else {
        null
    }

    return AudioFileMetadata(
        container = AudioFileFormat.Flac,
        sampleRate = info.sampleRate,
        channels = channelsFor(info.channels),
        encoding = AudioEncodingInfo.Compressed.Flac(
            bitrate = bitrate,
            bitsPerSample = info.bitsPerSample,
            totalSamples = info.totalSamples.takeIf { it > 0 },
            minBlockSize = info.minBlockSize,
            maxBlockSize = info.maxBlockSize,
            md5 = info.md5?.toHex(),
        ),
        duration = duration,
        tags = vorbisCommentsToTags(header.comments),
    )
}

private fun channelsFor(count: Int): Channels = try {
    Channels.fromInt(count)
} catch (e: IllegalArgumentException) {
    throw AudioFileReadError.UnsupportedFormat("FLAC with $count channels is not supported", e)
}

private fun ByteArray.toHex(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
