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
import space.kodio.core.io.files.metadata.AudioEncodingInfo
import space.kodio.core.io.files.metadata.AudioFileMetadata
import space.kodio.core.io.files.metadata.AudioTags
import space.kodio.core.io.readExactly
import space.kodio.core.io.files.SpeakerMask
import space.kodio.core.util.namedLogger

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
    // Multichannel WAV must use WAVE_FORMAT_EXTENSIBLE (40-byte fmt chunk) so players know the speaker
    // layout; mono and stereo keep the plain 16-byte chunk.
    val extensible = numChannels > 2
    val fmtSize    = if (extensible) 40 else 16
    val riffSize   = 4 + (8 + fmtSize) + 8 + dataSize          // "WAVE" + fmt chunk + data chunk; RIFF wants fileSize-8

    // --- Write RIFF/WAVE header ---
    with(to) {
        // RIFF chunk
        writeString("RIFF")
        writeIntLe(riffSize.toInt())
        writeString("WAVE")

        writeString("fmt ")
        writeIntLe(fmtSize)                            // Subchunk1Size
        writeShortLe((if (extensible) WAVE_FORMAT_EXTENSIBLE else audioFormatCode).toShort())
        writeShortLe(numChannels.toShort())            // NumChannels
        writeIntLe(sampleRate)                         // SampleRate
        writeIntLe(byteRate)                           // ByteRate
        writeShortLe(blockAlign.toShort())             // BlockAlign
        writeShortLe(bitsPerSample.toShort())          // BitsPerSample
        if (extensible) {
            writeShortLe(22)                           // cbSize
            writeShortLe(bitsPerSample.toShort())      // wValidBitsPerSample
            writeIntLe(SpeakerMask.standard(numChannels))    // dwChannelMask
            writeShortLe(audioFormatCode.toShort())    // SubFormat GUID: {code}-0000-0010-8000-00AA00389B71
            write(KSDATAFORMAT_GUID_TAIL)
        }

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
 * Supports PCM-Int (format code 1) and IEEE-Float (format code 3).
 * Tolerates unknown chunks between `fmt ` and `data` (e.g. LIST, INFO, JUNK).
 */
internal fun readWav(from: Source): AudioSource {
    val metadata = scanWavHeader(from, loadData = true)
    return metadata.audioSource
        ?: throw AudioFileReadError.InvalidFile("No 'data' chunk found in WAV file.")
}

internal fun readWavMetadata(from: Source): AudioFileMetadata {
    val metadata = scanWavHeader(from, loadData = false)
    return metadata.toFileMetadata()
}

private data class WavScanResult(
    val audioFormatCode: Int,
    val numChannels: Int,
    val sampleRate: Int,
    val bitsPerSample: Int,
    val dataSize: Long,
    val tags: AudioTags,
    val audioSource: AudioSource?,
) {
    fun toFileMetadata(): AudioFileMetadata {
        val encoding = wavEncoding(audioFormatCode, bitsPerSample)
        val sampleEncoding = when (encoding) {
            is PcmInt -> AudioEncodingInfo.Pcm(encoding)
            is PcmFloat -> AudioEncodingInfo.Pcm(encoding)
        }
        val blockAlign = numChannels * (bitsPerSample / 8)
        val byteRate = sampleRate * blockAlign
        val duration = if (byteRate > 0 && dataSize > 0) {
            (dataSize * 1000L / byteRate).milliseconds
        } else {
            null
        }
        return AudioFileMetadata(
            container = AudioFileFormat.Wav,
            sampleRate = sampleRate,
            channels = Channels.of(numChannels),
            encoding = sampleEncoding,
            duration = duration,
            tags = tags,
        )
    }
}

private fun scanWavHeader(from: Source, loadData: Boolean): WavScanResult {
    // --- RIFF header ---
    val riffId = try {
        from.readString(4)
    } catch (e: Exception) {
        throw AudioFileReadError.InvalidFile("Cannot read RIFF header: file is too short or unreadable.", cause = e)
    }
    if (riffId != "RIFF")
        throw AudioFileReadError.InvalidFile("Not a RIFF file (got '$riffId').")

    try {
        from.readIntLe() // file size minus 8 — not needed for parsing

        val waveId = from.readString(4)
        if (waveId != "WAVE")
            throw AudioFileReadError.InvalidFile("Not a WAVE file (got '$waveId').")
    } catch (e: Exception) {
        throw AudioFileReadError.InvalidFile("Cannot read RIFF header: file is too short or unreadable.", cause = e)
    }

    // --- Chunk-scanning loop ---
    var audioFormatCode = -1
    var numChannels = -1
    var sampleRate = -1
    var bitsPerSample = -1
    var fmtFound = false
    var tags = AudioTags.Empty

    while (true) {
        val chunkId = try {
            from.readString(4)
        } catch (_: Exception) {
            throw AudioFileReadError.InvalidFile("Unexpected end of file before 'data' chunk.")
        }
        val chunkSize = from.readIntLe().toLong()

        when (chunkId) {
            "fmt " -> {
                audioFormatCode = from.readShortLe().toInt() and 0xFFFF
                numChannels = from.readShortLe().toInt() and 0xFFFF
                sampleRate = from.readIntLe()
                from.readIntLe()  // byteRate — derived, not stored
                from.readShortLe() // blockAlign — derived, not stored
                bitsPerSample = from.readShortLe().toInt() and 0xFFFF

                var extraBytes = chunkSize - 16
                // WAVE_FORMAT_EXTENSIBLE (used for >2 channels and >16-bit): the real format code
                // is the first two bytes of the SubFormat GUID. Kodio has no channel-layout model yet,
                // so channels are taken in the standard order for their count; warn when the file's
                // speaker mask says otherwise (downmix and re-saving would use the standard layout).
                if (audioFormatCode == WAVE_FORMAT_EXTENSIBLE && extraBytes >= 24) {
                    from.readShortLe() // cbSize
                    from.readShortLe() // wValidBitsPerSample
                    val channelMask = from.readIntLe()
                    if (!SpeakerMask.matchesStandard(channelMask, numChannels)) {
                        wavLogger.warn {
                            "WAV channel mask 0x${channelMask.toString(16)} is not the standard layout for " +
                                "$numChannels channels (0x${SpeakerMask.standard(numChannels).toString(16)}); " +
                                "channels are treated as standard order"
                        }
                    }
                    audioFormatCode = from.readShortLe().toInt() and 0xFFFF
                    from.skip(14)      // rest of the SubFormat GUID
                    extraBytes -= 24
                }
                if (extraBytes > 0) from.skip(extraBytes)

                fmtFound = true
            }

            "data" -> {
                if (!fmtFound)
                    throw AudioFileReadError.InvalidFile("'data' chunk found before 'fmt ' chunk.")

                val encoding = wavEncoding(audioFormatCode, bitsPerSample)

                if (numChannels !in 1..Channels.MAX_COUNT)
                    throw AudioFileReadError.UnsupportedFormat("WAV channel count $numChannels is not supported.")
                val format = AudioFormat(
                    sampleRate = sampleRate,
                    channels = Channels.of(numChannels),
                    encoding = encoding
                )

                val audioSource = if (loadData) {
                    val buffer = Buffer()
                    from.readTo(buffer, chunkSize)
                    AudioSource.of(format, buffer)
                } else {
                    from.skip(chunkSize)
                    null
                }

                return WavScanResult(
                    audioFormatCode = audioFormatCode,
                    numChannels = numChannels,
                    sampleRate = sampleRate,
                    bitsPerSample = bitsPerSample,
                    dataSize = chunkSize,
                    tags = tags,
                    audioSource = audioSource,
                )
            }

            "LIST" -> {
                if (chunkSize <= Int.MAX_VALUE) {
                    val listData = from.readExactly(chunkSize.toInt())
                    tags = mergeWavTags(tags, parseWavListInfo(listData))
                } else {
                    from.skip(chunkSize)
                }
            }

            else -> {
                from.skip(chunkSize)
            }
        }
    }
}

private const val WAVE_FORMAT_EXTENSIBLE = 0xFFFE

private val wavLogger = namedLogger("AudioWav")

private val KSDATAFORMAT_GUID_TAIL = byteArrayOf(
    0x00, 0x00, 0x00, 0x00, 0x10, 0x00, 0x80.toByte(), 0x00,
    0x00, 0xAA.toByte(), 0x00, 0x38, 0x9B.toByte(), 0x71,
)

private fun wavEncoding(audioFormatCode: Int, bitsPerSample: Int): SampleEncoding = when (audioFormatCode) {
    1 -> PcmInt(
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

    3 -> PcmFloat(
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
