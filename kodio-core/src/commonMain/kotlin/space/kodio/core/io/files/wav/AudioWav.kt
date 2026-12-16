package space.kodio.core.io.files.wav

import kotlinx.io.*
import kotlin.time.Duration.Companion.milliseconds
import space.kodio.core.*
import space.kodio.core.SampleEncoding.PcmFloat
import space.kodio.core.SampleEncoding.PcmInt
import space.kodio.core.io.AudioSource
import space.kodio.core.io.files.AudioFileFormat
import space.kodio.core.io.files.AudioFileReadError
import space.kodio.core.io.files.AudioFileWriteError
import space.kodio.core.io.files.ChunkedPcmWriter
import space.kodio.core.io.files.PcmPassThroughStream
import space.kodio.core.io.files.StreamingPcmDecoder
import space.kodio.core.io.files.readAllToAudioSource
import space.kodio.core.io.files.metadata.AudioEncodingInfo
import space.kodio.core.io.files.metadata.AudioFileMetadata
import space.kodio.core.io.files.metadata.AudioTags
import space.kodio.core.io.readExactly

/**
 * Writes a RIFF/WAVE file (PCM-Int or IEEE-Float).
 * Assumptions:
 *  - Data is INTERLEAVED (not planar)
 *  - Little-endian samples (WAV requires LE)
 *  - from.byteCount is known
 */
internal fun writeWav(from: AudioSource, to: Sink) {
    val format = from.format

    // --- Validate WAV constraints ---
    when (val enc = format.encoding) {
        is PcmInt -> {
            if (enc.layout == SampleLayout.Planar)
                throw AudioFileWriteError.UnsupportedFormat("WAV writer requires interleaved PCM-Int.")
            if (enc.endianness != Endianness.Little)
                throw AudioFileWriteError.UnsupportedFormat("WAV requires little-endian PCM-Int.")
        }
        is PcmFloat -> {
            if (enc.layout == SampleLayout.Planar)
                throw AudioFileWriteError.UnsupportedFormat("WAV writer requires interleaved PCM-Float.")
            // WAV float is also little-endian by convention
        }
    }

    // --- Derive header fields ---
    val numChannels = format.channels.count
    val sampleRate  = format.sampleRate

    val (audioFormatCode, bitsPerSample) = when (val enc = format.encoding) {
        is PcmInt -> 1 to enc.bitDepth.bits
        is PcmFloat -> 3 to when (enc.precision) {
            FloatPrecision.F32 -> 32
            FloatPrecision.F64 -> 64
        }
    }

    val bytesPerSample = bitsPerSample / 8
    val blockAlign = numChannels * bytesPerSample              // bytes per frame (all channels)
    val byteRate   = sampleRate * blockAlign                   // bytes per second

    val dataSize   = from.byteCount
    val riffSize   = 36 + dataSize                             // 4+ (fmt) 24 + (data) 8 + dataSize, RIFF wants fileSize-8

    // --- Write RIFF/WAVE header ---
    with(to) {
        // RIFF chunk
        writeString("RIFF")
        writeIntLe(riffSize.toInt())
        writeString("WAVE")

        // fmt  subchunk (PCM/IEEE-float uses 16-byte fmt chunk)
        writeString("fmt ")
        writeIntLe(16)                                 // Subchunk1Size
        writeShortLe(audioFormatCode.toShort())        // AudioFormat: 1=PCM, 3=IEEE float
        writeShortLe(numChannels.toShort())            // NumChannels
        writeIntLe(sampleRate)                         // SampleRate
        writeIntLe(byteRate)                           // ByteRate
        writeShortLe(blockAlign.toShort())             // BlockAlign
        writeShortLe(bitsPerSample.toShort())          // BitsPerSample

        // data subchunk header
        writeString("data")
        writeIntLe(dataSize.toInt())
    }

    // --- Write payload ---
    to.write(from.source, from.byteCount)
}

/**
 * Reads a RIFF/WAVE file from [from] and returns an [AudioSource] containing
 * the decoded PCM data and its [AudioFormat].
 *
 * Supports PCM-Int (format code 1) and IEEE-Float (format code 3), plain or as the sub-format of
 * WAVE_FORMAT_EXTENSIBLE. Tolerates unknown chunks between `fmt ` and `data` (e.g. LIST, INFO, JUNK).
 */
internal fun readWav(from: Source): AudioSource =
    openWavStream(from, { ChunkedPcmWriter.WHOLE_FILE_CHUNK_BYTES }).readAllToAudioSource()

/**
 * Reads the WAV header from [from] and returns a decoder that passes the `data` chunk through
 * in chunks of about [chunkBytes]; see [space.kodio.core.io.files.AudioFileCodec.openStream].
 *
 * A data size of 0xFFFFFFFF, or of 0 in a file whose RIFF size is 0 or 0xFFFFFFFF too (a header
 * its writer never completed, as when recording to a pipe), means "until the end of the input".
 */
internal fun openWavStream(
    from: Source,
    chunkBytes: (AudioFormat) -> Int,
    inputBytes: Long? = null,
): StreamingPcmDecoder {
    val header = scanWavHeader(from, readTags = false)
    val format = header.audioFormat()
    return PcmPassThroughStream(
        source = from,
        format = format,
        dataBytes = header.dataSize,
        chunkBytes = chunkBytes(format),
        bigEndianSampleBytes = 0,
        label = "WAV",
        dataOffset = header.dataOffset,
        inputBytes = inputBytes,
    )
}

internal fun readWavMetadata(from: Source): AudioFileMetadata {
    val metadata = scanWavHeader(from, readTags = true)
    return metadata.toFileMetadata()
}

private const val RIFF_SIZE_UNKNOWN = 0xFFFFFFFFL
private const val WAVE_FORMAT_PCM = 1
private const val WAVE_FORMAT_IEEE_FLOAT = 3
private const val WAVE_FORMAT_EXTENSIBLE = 0xFFFE

/** Bytes 2..15 of the KSDATAFORMAT_SUBTYPE_* GUIDs whose first two bytes are a WAVE format code. */
private val KSDATAFORMAT_GUID_TAIL = byteArrayOf(
    0x00, 0x00, 0x00, 0x00, 0x10, 0x00, 0x80.toByte(), 0x00, 0x00, 0xAA.toByte(), 0x00, 0x38, 0x9B.toByte(), 0x71,
)

private class WavHeader(
    val audioFormatCode: Int,
    val numChannels: Int,
    val sampleRate: Int,
    val bitsPerSample: Int,
    /** Bytes of the `data` chunk, or null if the header does not say (read to the end). */
    val dataSize: Long?,
    /** Bytes of the file before the first sample. */
    val dataOffset: Long,
    val tags: AudioTags,
) {
    fun audioFormat(): AudioFormat = AudioFormat(
        sampleRate = sampleRate,
        channels = wavChannels(numChannels),
        encoding = wavEncoding(audioFormatCode, bitsPerSample),
    )

    fun toFileMetadata(): AudioFileMetadata {
        val encoding = wavEncoding(audioFormatCode, bitsPerSample)
        val sampleEncoding = when (encoding) {
            is PcmInt -> AudioEncodingInfo.Pcm(encoding)
            is PcmFloat -> AudioEncodingInfo.Pcm(encoding)
        }
        val blockAlign = numChannels * (bitsPerSample / 8)
        val byteRate = sampleRate.toLong() * blockAlign
        val duration = if (byteRate > 0 && dataSize != null && dataSize > 0) {
            (dataSize * 1000L / byteRate).milliseconds
        } else {
            null
        }
        return AudioFileMetadata(
            container = AudioFileFormat.Wav,
            sampleRate = sampleRate,
            channels = wavChannels(numChannels),
            encoding = sampleEncoding,
            duration = duration,
            tags = tags,
        )
    }
}

/**
 * Reads the RIFF header and the chunks before `data`, leaving [from] at the first sample.
 * LIST chunks are parsed for tags only when [readTags] is set.
 */
private fun scanWavHeader(from: Source, readTags: Boolean): WavHeader {
    // --- RIFF header ---
    val riffId = try {
        from.readString(4)
    } catch (e: Exception) {
        throw AudioFileReadError.InvalidFile("Cannot read RIFF header: file is too short or unreadable.", cause = e)
    }
    if (riffId != "RIFF")
        throw AudioFileReadError.InvalidFile("Not a RIFF file (got '$riffId').")

    val riffSize: Long
    try {
        riffSize = from.readIntLe().toLong() and 0xFFFFFFFFL

        val waveId = from.readString(4)
        if (waveId != "WAVE")
            throw AudioFileReadError.InvalidFile("Not a WAVE file (got '$waveId').")
    } catch (e: AudioFileReadError) {
        throw e
    } catch (e: Exception) {
        throw AudioFileReadError.InvalidFile("Cannot read RIFF header: file is too short or unreadable.", cause = e)
    }

    // --- Chunk-scanning loop ---
    var offset = 12L
    var audioFormatCode = -1
    var numChannels = -1
    var sampleRate = -1
    var bitsPerSample = -1
    var fmtFound = false
    var tags = AudioTags.Empty

    while (true) {
        val chunkId: String
        val chunkSize: Long
        try {
            chunkId = from.readString(4)
            chunkSize = from.readIntLe().toLong() and 0xFFFFFFFFL
        } catch (_: Exception) {
            throw AudioFileReadError.InvalidFile("Unexpected end of file before 'data' chunk.")
        }
        offset += 8
        // RIFF chunks are padded to an even size.
        val padded = chunkSize + (chunkSize and 1L)

        when (chunkId) {
            "fmt " -> {
                if (chunkSize < 16)
                    throw AudioFileReadError.InvalidFile("'fmt ' chunk too small ($chunkSize bytes).")
                try {
                    audioFormatCode = from.readShortLe().toInt() and 0xFFFF
                    numChannels = from.readShortLe().toInt() and 0xFFFF
                    sampleRate = from.readIntLe()
                    from.readIntLe()  // byteRate — derived, not stored
                    from.readShortLe() // blockAlign — derived, not stored
                    bitsPerSample = from.readShortLe().toInt() and 0xFFFF
                    var extraBytes = padded - 16
                    if (audioFormatCode == WAVE_FORMAT_EXTENSIBLE && chunkSize >= 40) {
                        from.readShortLe() // cbSize
                        from.readShortLe() // wValidBitsPerSample: samples are MSB-aligned in their container
                        from.readIntLe()   // dwChannelMask
                        val subFormat = from.readShortLe().toInt() and 0xFFFF
                        val guidTail = from.readExactly(14)
                        extraBytes -= 24
                        if (guidTail.contentEquals(KSDATAFORMAT_GUID_TAIL)) audioFormatCode = subFormat
                    }
                    // Skip any extra fmt bytes (e.g. cbSize in extended format)
                    if (extraBytes > 0) from.skip(extraBytes)
                } catch (e: Exception) {
                    throw AudioFileReadError.InvalidFile("Failed to read 'fmt ' chunk.", cause = e)
                }
                fmtFound = true
            }

            "data" -> {
                if (!fmtFound)
                    throw AudioFileReadError.InvalidFile("'data' chunk found before 'fmt ' chunk.")
                // Validate the format before any sample is read.
                wavEncoding(audioFormatCode, bitsPerSample)
                wavChannels(numChannels)
                val unknownSize = chunkSize == RIFF_SIZE_UNKNOWN ||
                    (chunkSize == 0L && (riffSize == 0L || riffSize == RIFF_SIZE_UNKNOWN))
                return WavHeader(
                    audioFormatCode = audioFormatCode,
                    numChannels = numChannels,
                    sampleRate = sampleRate,
                    bitsPerSample = bitsPerSample,
                    dataSize = if (unknownSize) null else chunkSize,
                    dataOffset = offset,
                    tags = tags,
                )
            }

            "LIST" -> {
                if (readTags && chunkSize <= Int.MAX_VALUE) {
                    val listData = from.readExactly(chunkSize.toInt())
                    tags = mergeWavTags(tags, parseWavListInfo(listData))
                    if (padded != chunkSize) from.skip(1)
                } else {
                    from.skip(padded)
                }
            }

            else -> {
                from.skip(padded)
            }
        }
        offset += padded
    }
}

private fun wavChannels(numChannels: Int): Channels = when (numChannels) {
    1 -> Channels.Mono
    2 -> Channels.Stereo
    else -> throw AudioFileReadError.UnsupportedFormat(
        "WAV channel count $numChannels is not supported (only 1 or 2)."
    )
}

private fun wavEncoding(audioFormatCode: Int, bitsPerSample: Int): SampleEncoding = when (audioFormatCode) {
    WAVE_FORMAT_PCM -> PcmInt(
        bitDepth = when (bitsPerSample) {
            8 -> IntBitDepth.Eight
            16 -> IntBitDepth.Sixteen
            24 -> IntBitDepth.TwentyFour
            32 -> IntBitDepth.ThirtyTwo
            else -> throw AudioFileReadError.UnsupportedFormat(
                "Unsupported PCM bit depth: $bitsPerSample"
            )
        },
        endianness = Endianness.Little,
        layout = SampleLayout.Interleaved,
        signed = bitsPerSample != 8 // WAV convention: 8-bit is unsigned
    )

    WAVE_FORMAT_IEEE_FLOAT -> PcmFloat(
        precision = when (bitsPerSample) {
            32 -> FloatPrecision.F32
            64 -> FloatPrecision.F64
            else -> throw AudioFileReadError.UnsupportedFormat(
                "Unsupported float precision: $bitsPerSample-bit"
            )
        },
        layout = SampleLayout.Interleaved
    )

    else -> throw AudioFileReadError.UnsupportedFormat(
        "Unsupported WAV audio format code: $audioFormatCode"
    )
}

private fun mergeWavTags(existing: AudioTags, parsed: AudioTags): AudioTags {
    if (parsed == AudioTags.Empty) return existing
    if (existing == AudioTags.Empty) return parsed
    return AudioTags(
        title = existing.title ?: parsed.title,
        artist = existing.artist ?: parsed.artist,
        album = existing.album ?: parsed.album,
        trackNumber = existing.trackNumber ?: parsed.trackNumber,
        year = existing.year ?: parsed.year,
        genre = existing.genre ?: parsed.genre,
        comment = existing.comment ?: parsed.comment,
        raw = existing.raw + parsed.raw,
    )
}
