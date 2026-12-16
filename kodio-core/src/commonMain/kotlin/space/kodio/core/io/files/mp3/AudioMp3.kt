package space.kodio.core.io.files.mp3

import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.Source
import kotlinx.io.readByteArray
import kotlinx.io.readTo
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import space.kodio.core.AudioFormat
import space.kodio.core.Channels
import space.kodio.core.Endianness
import space.kodio.core.IntBitDepth
import space.kodio.core.SampleEncoding
import space.kodio.core.SampleLayout
import space.kodio.core.io.AudioSource
import space.kodio.core.io.files.AudioFileFormat
import space.kodio.core.io.files.AudioFileReadError
import space.kodio.core.io.files.ChunkedPcmWriter
import space.kodio.core.io.files.DecodedPcm
import space.kodio.core.io.files.StreamingPcmDecoder
import space.kodio.core.io.files.metadata.AudioEncodingInfo
import space.kodio.core.io.files.metadata.AudioFileMetadata
import space.kodio.core.io.files.mp3.id3.ID3V2_HEADER_SIZE
import space.kodio.core.io.files.mp3.id3.Id3Parser
import space.kodio.core.io.files.mp3.id3.readSyncsafeInt
import space.kodio.core.util.namedLogger

private val logger = namedLogger("AudioMp3")

private val Pcm16Le = SampleEncoding.PcmInt(
    bitDepth = IntBitDepth.Sixteen,
    endianness = Endianness.Little,
    layout = SampleLayout.Interleaved,
    signed = true,
)

/** Decodes the rest of [source] frame by frame, without holding the input whole. */
internal fun readMp3(source: Source): AudioSource {
    val stream = streamMp3(source, { WHOLE_CHUNK_BYTES }, expectedByteCount = null)
    val pcm = Buffer()
    while (true) pcm.write(stream.nextChunk() ?: break)
    return AudioSource.of(stream.format, pcm)
}

/** Cold path: kotlinx-io [Source] → bytes for ID3 / Xing / frame-header metadata. */
internal fun readMp3Metadata(source: Source): AudioFileMetadata {
    val bytes = source.readByteArray()
    return readMp3MetadataBytes(bytes)
}

/** Decodes a whole MP3 file in place; the PCM chunks come straight from [Mp3StreamDecoder]. */
internal fun decodeMp3ToPcm(bytes: ByteArray): DecodedPcm = mp3Errors {
    val decoder = Mp3StreamDecoder.of(bytes) { _, _ -> WHOLE_CHUNK_BYTES }
    val chunks = ArrayList<ByteArray>()
    while (true) chunks += decoder.nextChunk() ?: break
    val format = pcmFormat(decoder.sampleRate, decoder.channels)
    logger.info { "Decoded MP3: ${decoder.sizeInBytes} PCM bytes, ${format.sampleRate}Hz ${format.channels}" }
    DecodedPcm(format, chunks)
}

/**
 * Opens [source] for streaming if its first frame carries a Xing/LAME or VBRI header with a frame
 * count, else returns null and leaves [source] unread; see
 * [space.kodio.core.io.files.AudioFileCodec.openStream].
 *
 * Without that count the decoded length is unknown until the end, and a player keeps at most
 * `PlaybackBufferConfig.maxDuration` (60 s) of a stream of unknown length, so such files are
 * decoded whole, which gives the length. So are files whose header is stale (see
 * [announcedPcmBytes]); [inputBytes] is the size of the whole file, if known.
 */
internal fun openMp3Stream(source: Source, inputBytes: Long? = null, chunkBytes: (AudioFormat) -> Int): StreamingPcmDecoder? {
    val expected = announcedPcmBytes(source.peek(), inputBytes) ?: return null
    return streamMp3(source, chunkBytes, expected)
}

/**
 * Reads [source] up to the first decoded frame and returns a decoder for the rest.
 * [windowBytes] overrides the input window (tests).
 */
internal fun streamMp3(
    source: Source,
    chunkBytes: (AudioFormat) -> Int,
    expectedByteCount: Long?,
    windowBytes: Int = 0,
): StreamingPcmDecoder = mp3Errors {
    val decoder = Mp3StreamDecoder.open(source, { rate, channels -> chunkBytes(pcmFormat(rate, channels)) }, windowBytes)
    Mp3PcmStream(decoder, pcmFormat(decoder.sampleRate, decoder.channels), expectedByteCount)
}

/** Bytes of the first-frame probe for a Xing/VBRI header, after any ID3v2 tag. */
private const val XING_PROBE_BYTES = 16 shl 10

/**
 * PCM bytes that the Xing/LAME or VBRI header of the first frame announces, or null without one.
 * Reads from [peek] (a peek of the source). The header frame itself decodes too (as silence),
 * hence the extra frame. A hint: the header can be wrong, for example in a cut download.
 *
 * Also null when the header's byte count is below two thirds of the [inputBytes] after any ID3v2
 * tag: files joined with `cat` keep the first file's header, which then announces only the first
 * part. Trailing tags rarely come close; if they do, the file is only decoded whole.
 */
private fun announcedPcmBytes(peek: Source, inputBytes: Long?): Long? {
    var tagBytes = 0L
    if (peek.request(ID3V2_HEADER_SIZE.toLong())) {
        val head = ByteArray(ID3V2_HEADER_SIZE)
        peek.peek().readTo(head)
        if (head[0] == 'I'.code.toByte() && head[1] == 'D'.code.toByte() && head[2] == '3'.code.toByte()) {
            tagBytes = ID3V2_HEADER_SIZE + readSyncsafeInt(head, 6).toLong()
            if (!peek.request(tagBytes)) return null
            peek.skip(tagBytes)
        }
    }
    val prefix = ByteArray(XING_PROBE_BYTES)
    var size = 0
    while (size < prefix.size) {
        val n = peek.readAtMostTo(prefix, size, prefix.size)
        if (n < 0) break
        size += n
    }
    val probe = prefix.copyOf(size)
    val (offset, header) = Mp3FrameHeader.findFirst(probe) ?: return null
    if (header.layer != 3) return null
    val xing = Mp3XingHeader.tryParse(probe, offset, header) ?: return null
    val frames = xing.frames?.takeIf { it > 0 } ?: return null
    val announcedBytes = xing.bytes?.toLong()?.takeIf { it > 0 }
    if (announcedBytes != null && inputBytes != null &&
        inputBytes - tagBytes > announcedBytes + announcedBytes / 2
    ) {
        logger.debug { "MP3 Xing header announces $announcedBytes bytes of a ${inputBytes - tagBytes}-byte stream" }
        return null
    }
    return (frames + 1L) * header.samplesPerFrame * header.channels * 2
}

private class Mp3PcmStream(
    private val decoder: Mp3StreamDecoder,
    override val format: AudioFormat,
    override val expectedByteCount: Long?,
) : StreamingPcmDecoder {
    override fun nextChunk(): ByteArray? = mp3Errors { decoder.nextChunk() }
}

/** Target chunk size of whole-file decodes. */
private const val WHOLE_CHUNK_BYTES = ChunkedPcmWriter.WHOLE_FILE_CHUNK_BYTES

private fun pcmFormat(sampleRate: Int, channels: Int) = AudioFormat(
    sampleRate = sampleRate,
    channels = Channels.fromInt(channels),
    encoding = Pcm16Le,
)

/**
 * Maps decoder failures to [AudioFileReadError.InvalidFile]. Errors of the source (an
 * [IOException]) propagate as they are.
 */
private inline fun <T> mp3Errors(block: () -> T): T = try {
    block()
} catch (e: AudioFileReadError) {
    throw e
} catch (e: IOException) {
    throw e
} catch (e: Exception) {
    throw AudioFileReadError.InvalidFile("Failed to decode MP3: ${e.message}", e)
}

internal fun readMp3MetadataBytes(bytes: ByteArray): AudioFileMetadata {
    val tags = Id3Parser.parse(bytes)
    val found = Mp3FrameHeader.findFirst(bytes)
        ?: throw AudioFileReadError.InvalidFile("No MPEG audio frame found in MP3 data")
    val (frameOffset, header) = found
    if (header.layer != 3) {
        throw AudioFileReadError.UnsupportedFormat(
            "Only MPEG Layer III is supported for metadata (found Layer ${header.layer})"
        )
    }

    val xing = Mp3XingHeader.tryParse(bytes, frameOffset, header)
    val duration = durationFrom(header, xing, bytes.size - frameOffset)
    val vbr = xing?.vbr == true
    val bitrate = when {
        xing?.frames != null && xing.frames > 0 && xing.bytes != null && xing.bytes > 0 -> {
            val samples = xing.frames.toLong() * header.samplesPerFrame
            if (samples > 0) {
                ((xing.bytes.toLong() * 8L * header.sampleRate) / samples).toInt()
            } else {
                header.bitrate
            }
        }
        else -> header.bitrate
    }

    logger.debug {
        "MP3 metadata: ${header.sampleRate}Hz ch=${header.channels} " +
            "bitrate=$bitrate vbr=$vbr duration=$duration"
    }

    return AudioFileMetadata(
        container = AudioFileFormat.Mp3,
        sampleRate = header.sampleRate,
        channels = Channels.fromInt(header.channels),
        encoding = AudioEncodingInfo.Compressed.Mp3(
            bitrate = bitrate,
            vbr = vbr,
            mpegVersion = header.mpegVersion,
            layer = header.layer,
            encoderDelay = xing?.encoderDelay,
            encoderPadding = xing?.encoderPadding,
        ),
        duration = duration,
        tags = tags,
    )
}

private fun durationFrom(
    header: Mp3FrameHeader,
    xing: Mp3XingHeader?,
    streamBytes: Int,
): Duration? {
    val frames = xing?.frames
    if (frames != null && frames > 0) {
        val ms = frames.toLong() * header.samplesPerFrame * 1000L / header.sampleRate
        return ms.milliseconds
    }
    if (header.bitrate > 0 && streamBytes > 0) {
        val ms = streamBytes.toLong() * 8000L / header.bitrate
        return ms.milliseconds
    }
    return null
}
