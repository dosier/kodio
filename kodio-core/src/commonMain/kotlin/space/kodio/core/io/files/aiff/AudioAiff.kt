package space.kodio.core.io.files.aiff

import kotlinx.io.*
import kotlin.math.roundToInt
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
import space.kodio.core.io.readExtended80BitFloat
import space.kodio.core.io.readExactly
import space.kodio.core.io.readIntBe
import space.kodio.core.io.readUInt16Be
import space.kodio.core.io.skipChunkPadded
import space.kodio.core.io.swapEndianness
import space.kodio.core.io.writeExtended80BitFloat
import space.kodio.core.io.writeIntBe
import space.kodio.core.io.writeUInt16Be

private const val COMM_SIZE_AIFF = 18L
private const val COMM_SIZE_AIFC = 22L

internal fun writeAiff(from: AudioSource, to: Sink) {
    when (val enc = from.format.encoding) {
        is PcmFloat -> writeAifc(from, to, enc)
        is PcmInt -> writeClassicAiff(from, to, enc)
    }
}

private fun writeClassicAiff(from: AudioSource, to: Sink, enc: PcmInt) {
    val format = from.format
    if (enc.layout == SampleLayout.Planar)
        throw AudioFileWriteError.UnsupportedFormat("AIFF writer requires interleaved PCM-Int.")
    if (enc.endianness != Endianness.Little)
        throw AudioFileWriteError.UnsupportedFormat("AIFF writer expects little-endian PCM-Int input.")
    if (!enc.packed)
        throw AudioFileWriteError.UnsupportedFormat("AIFF writer requires packed PCM-Int.")
    if (enc.bitDepth == IntBitDepth.Eight && !enc.signed)
        throw AudioFileWriteError.UnsupportedFormat("AIFF 8-bit PCM is signed; unsigned input is not supported.")

    val bitsPerSample = enc.bitDepth.bits
    val bytesPerSample = bitsPerSample / 8
    val numSampleFrames = frameCount(from)
    val payload = loadAndSwapPayload(from, bytesPerSample)
    val ssndChunkDataSize = 8 + payload.size
    val ssndPad = ssndChunkDataSize and 1
    val formBodySize = 4 + (8 + COMM_SIZE_AIFF.toInt()) + (8 + ssndChunkDataSize + ssndPad)

    with(to) {
        writeString("FORM")
        writeIntBe(formBodySize)
        writeString("AIFF")
        writeString("COMM")
        writeIntBe(COMM_SIZE_AIFF.toInt())
        writeUInt16Be(format.channels.count)
        writeIntBe(numSampleFrames)
        writeUInt16Be(bitsPerSample)
        write(writeExtended80BitFloat(format.sampleRate.toDouble()))
        writeString("SSND")
        writeIntBe(ssndChunkDataSize)
        writeIntBe(0)
        writeIntBe(0)
    }
    to.write(payload)
    if (ssndPad == 1) to.write(byteArrayOf(0))
}

private fun writeAifc(from: AudioSource, to: Sink, enc: PcmFloat) {
    val format = from.format
    if (enc.layout == SampleLayout.Planar)
        throw AudioFileWriteError.UnsupportedFormat("AIFF-C writer requires interleaved PCM-Float.")

    val compressionType = when (enc.precision) {
        FloatPrecision.F32 -> "fl32"
        FloatPrecision.F64 -> "fl64"
    }
    val bitsPerSample = when (enc.precision) {
        FloatPrecision.F32 -> 32
        FloatPrecision.F64 -> 64
    }
    val bytesPerSample = bitsPerSample / 8
    val numSampleFrames = frameCount(from)
    val payload = loadAndSwapPayload(from, bytesPerSample)
    val ssndChunkDataSize = 8 + payload.size
    val ssndPad = ssndChunkDataSize and 1
    val formBodySize = 4 + (8 + COMM_SIZE_AIFC.toInt()) + (8 + ssndChunkDataSize + ssndPad)

    with(to) {
        writeString("FORM")
        writeIntBe(formBodySize)
        writeString("AIFC")
        writeString("COMM")
        writeIntBe(COMM_SIZE_AIFC.toInt())
        writeUInt16Be(format.channels.count)
        writeIntBe(numSampleFrames)
        writeUInt16Be(bitsPerSample)
        write(writeExtended80BitFloat(format.sampleRate.toDouble()))
        writeString(compressionType)
        writeString("SSND")
        writeIntBe(ssndChunkDataSize)
        writeIntBe(0)
        writeIntBe(0)
    }
    to.write(payload)
    if (ssndPad == 1) to.write(byteArrayOf(0))
}

private fun frameCount(from: AudioSource): Int {
    val format = from.format
    if (from.byteCount % format.bytesPerFrame != 0L)
        throw AudioFileWriteError.UnsupportedFormat("Audio byte count is not aligned to frame size.")
    val framesLong = from.byteCount / format.bytesPerFrame
    if (framesLong > 0xFFFFFFFFL)
        throw AudioFileWriteError.UnsupportedFormat("AIFF frame count does not fit in 32 bits.")
    return (framesLong and 0xFFFFFFFFL).toInt()
}

private fun loadAndSwapPayload(from: AudioSource, bytesPerSample: Int): ByteArray {
    val pcmBytes = try {
        Buffer().apply { write(from.source, from.byteCount) }.readByteArray()
    } catch (e: Exception) {
        throw AudioFileWriteError.IO(e)
    }
    return pcmBytes.swapEndianness(bytesPerSample)
}

internal fun readAiff(from: Source): AudioSource =
    openAiffStream(from, { ChunkedPcmWriter.WHOLE_FILE_CHUNK_BYTES }).readAllToAudioSource()

/**
 * Reads the AIFF/AIFF-C header from [from] and returns a decoder that passes the `SSND` samples
 * through in chunks of about [chunkBytes], converted to little-endian; see
 * [space.kodio.core.io.files.AudioFileCodec.openStream].
 */
internal fun openAiffStream(
    from: Source,
    chunkBytes: (AudioFormat) -> Int,
    inputBytes: Long? = null,
): StreamingPcmDecoder {
    val header = scanAiff(from)
    val bytesPerFrame = (header.bitsPerSample / 8).toLong() * header.numChannels
    if (header.pcmBytes % bytesPerFrame != 0L)
        throw AudioFileReadError.InvalidFile("SSND PCM size is not aligned to frames.")
    if (header.pcmBytes / bytesPerFrame != header.numSampleFrames)
        throw AudioFileReadError.InvalidFile(
            "SSND frame count mismatch: COMM says ${header.numSampleFrames}, data implies ${header.pcmBytes / bytesPerFrame}."
        )
    val format = AudioFormat(
        sampleRate = header.sampleRate,
        channels = Channels.fromInt(header.numChannels),
        encoding = header.encoding,
    )
    return PcmPassThroughStream(
        source = from,
        format = format,
        dataBytes = header.pcmBytes,
        chunkBytes = chunkBytes(format),
        bigEndianSampleBytes = if (header.littleEndian) 0 else header.bitsPerSample / 8,
        label = "AIFF",
        dataOffset = header.dataOffset,
        inputBytes = inputBytes,
    )
}

internal fun readAiffMetadata(from: Source): AudioFileMetadata {
    val result = scanAiff(from)
    return result.toFileMetadata()
}

private class AiffHeader(
    val numChannels: Int,
    val numSampleFrames: Long,
    val bitsPerSample: Int,
    val sampleRate: Int,
    val encoding: SampleEncoding,
    /** AIFF-C `sowt`: the samples are little-endian already. */
    val littleEndian: Boolean,
    /** Bytes of sample data the `SSND` chunk holds. */
    val pcmBytes: Long,
    /** Bytes of the file before the first sample. */
    val dataOffset: Long,
    val tags: AudioTags,
) {
    fun toFileMetadata(): AudioFileMetadata {
        val sampleEncoding = when (encoding) {
            is PcmInt -> AudioEncodingInfo.Pcm(encoding)
            is PcmFloat -> AudioEncodingInfo.Pcm(encoding)
        }
        val bytesPerFrame = numChannels * (bitsPerSample / 8)
        val duration = if (bytesPerFrame > 0 && numSampleFrames > 0) {
            (numSampleFrames * 1000L / sampleRate).milliseconds
        } else {
            null
        }
        return AudioFileMetadata(
            container = AudioFileFormat.Aiff,
            sampleRate = sampleRate,
            channels = Channels.fromInt(numChannels),
            encoding = sampleEncoding,
            duration = duration,
            tags = tags,
        )
    }
}

/** Reads the FORM header and the chunks up to the `SSND` samples, leaving [from] at the first sample. */
private fun scanAiff(from: Source): AiffHeader {
    val formId: String
    val formSize: Long
    val formType: String
    try {
        formId = from.readString(4)
        formSize = from.readIntBe().toLong() and 0xFFFFFFFFL
        formType = from.readString(4)
    } catch (e: Exception) {
        throw AudioFileReadError.InvalidFile("Cannot read AIFF FORM header: file is too short or unreadable.", cause = e)
    }
    if (formId != "FORM")
        throw AudioFileReadError.InvalidFile("Not a FORM file (got '$formId').")
    if (formType != "AIFF" && formType != "AIFC")
        throw AudioFileReadError.InvalidFile("Not an AIFF/AIFC file (got '$formType').")

    val isAifc = formType == "AIFC"
    var commFound = false
    var numChannels = -1
    var numSampleFrames = -1L
    var bitsPerSample = -1
    lateinit var rateBytes: ByteArray
    var compressionType: String? = null
    val textChunks = mutableMapOf<String, String>()
    var innerRemaining = formSize - 4L
    var offset = 12L

    while (innerRemaining >= 8L) {
        val chunkId: String
        val chunkSize: Long
        try {
            chunkId = from.readString(4)
            chunkSize = from.readIntBe().toLong() and 0xFFFFFFFFL
        } catch (e: Exception) {
            throw AudioFileReadError.InvalidFile("Unexpected end of file inside AIFF container.", cause = e)
        }
        innerRemaining -= 8L
        offset += 8L
        if (chunkSize > innerRemaining)
            throw AudioFileReadError.InvalidFile("AIFF chunk '$chunkId' extends past FORM data.")
        val padded = chunkSize + (chunkSize and 1L)

        when (chunkId) {
            "COMM" -> {
                val minSize = if (isAifc) COMM_SIZE_AIFC else COMM_SIZE_AIFF
                if (chunkSize < minSize)
                    throw AudioFileReadError.InvalidFile("COMM chunk must be at least $minSize bytes, got $chunkSize.")
                try {
                    numChannels = from.readUInt16Be()
                    numSampleFrames = from.readIntBe().toLong() and 0xFFFFFFFFL
                    bitsPerSample = from.readUInt16Be()
                    rateBytes = from.readExactly(10)
                    if (isAifc) {
                        compressionType = from.readString(4)
                    }
                    // AIFF-C follows the type with its name (a Pascal string), and the chunk is padded.
                    from.skip(padded - minSize)
                } catch (e: Exception) {
                    throw AudioFileReadError.InvalidFile("Failed to read COMM chunk.", cause = e)
                }
                if (numChannels <= 0 || numChannels > 2)
                    throw AudioFileReadError.UnsupportedFormat("AIFF channel count $numChannels is not supported (only 1 or 2).")
                commFound = true
            }
            "SSND" -> {
                if (!commFound)
                    throw AudioFileReadError.InvalidFile("'SSND' chunk found before 'COMM' chunk.")
                if (chunkSize < 8L)
                    throw AudioFileReadError.InvalidFile("SSND chunk too small.")

                val dataOffset: Long
                val blockSize: Long
                try {
                    dataOffset = from.readIntBe().toLong() and 0xFFFFFFFFL
                    blockSize = from.readIntBe().toLong() and 0xFFFFFFFFL
                } catch (e: Exception) {
                    throw AudioFileReadError.InvalidFile("Failed to read SSND chunk header.", cause = e)
                }
                if (blockSize != 0L)
                    throw AudioFileReadError.UnsupportedFormat("Non-zero SSND blockSize is not supported.")
                val waveBytes = chunkSize - 8L
                if (dataOffset > waveBytes)
                    throw AudioFileReadError.InvalidFile("SSND offset exceeds chunk sound data.")
                val pcmLength = waveBytes - dataOffset

                val sampleRateDouble = try {
                    readExtended80BitFloat(rateBytes)
                } catch (e: AudioFileReadError) {
                    throw e
                } catch (e: Exception) {
                    throw AudioFileReadError.InvalidFile("Invalid COMM sample rate: ${e.message}", cause = e)
                }
                if (!sampleRateDouble.isFinite() || sampleRateDouble <= 0.0)
                    throw AudioFileReadError.InvalidFile("Invalid COMM sample rate.")

                val sampleRate = sampleRateDouble.roundToInt()
                val encoding = aiffEncoding(isAifc, compressionType, bitsPerSample)
                try {
                    if (dataOffset > 0L) from.skip(dataOffset)
                } catch (e: Exception) {
                    throw AudioFileReadError.IO(e)
                }

                return AiffHeader(
                    numChannels = numChannels,
                    numSampleFrames = numSampleFrames,
                    bitsPerSample = bitsPerSample,
                    sampleRate = sampleRate,
                    encoding = encoding,
                    littleEndian = isAifc && compressionType == "sowt",
                    pcmBytes = pcmLength,
                    dataOffset = offset + 8L + dataOffset,
                    tags = aiffTextToTags(textChunks),
                )
            }
            "NAME", "AUTH", "ANNO" -> {
                if (chunkSize <= Int.MAX_VALUE) {
                    val data = from.readExactly(chunkSize.toInt())
                    val text = parseAiffTextChunk(data).trim()
                    if (text.isNotEmpty()) {
                        textChunks[chunkId] = text
                    }
                    if (chunkSize and 1L == 1L) from.skip(1)
                } else {
                    from.skipChunkPadded(chunkSize)
                }
            }
            else -> {
                try {
                    from.skipChunkPadded(chunkSize)
                } catch (e: Exception) {
                    throw AudioFileReadError.IO(e)
                }
            }
        }
        innerRemaining -= padded
        offset += padded
    }
    throw AudioFileReadError.InvalidFile("No SSND chunk found in AIFF file.")
}

private fun aiffEncoding(isAifc: Boolean, compressionType: String?, bitsPerSample: Int): SampleEncoding {
    if (isAifc) {
        return when (compressionType) {
            // "sowt" is little-endian, the others big-endian; openAiffStream swaps those.
            "NONE", "twos", "sowt" -> aiffPcmIntEncoding(bitsPerSample)
            "fl32" -> {
                if (bitsPerSample != 32)
                    throw AudioFileReadError.InvalidFile("AIFC fl32 expects 32 bits per sample, got $bitsPerSample.")
                PcmFloat(precision = FloatPrecision.F32, layout = SampleLayout.Interleaved)
            }
            "fl64" -> {
                if (bitsPerSample != 64)
                    throw AudioFileReadError.InvalidFile("AIFC fl64 expects 64 bits per sample, got $bitsPerSample.")
                PcmFloat(precision = FloatPrecision.F64, layout = SampleLayout.Interleaved)
            }
            else -> throw AudioFileReadError.UnsupportedFormat(
                "Unsupported AIFC compression type: ${compressionType ?: "null"}"
            )
        }
    }
    return aiffPcmIntEncoding(bitsPerSample)
}

private fun aiffPcmIntEncoding(bitsPerSample: Int): PcmInt {
    val bitDepth = when (bitsPerSample) {
        8 -> IntBitDepth.Eight
        16 -> IntBitDepth.Sixteen
        24 -> IntBitDepth.TwentyFour
        32 -> IntBitDepth.ThirtyTwo
        else -> throw AudioFileReadError.UnsupportedFormat("Unsupported AIFF bit depth: $bitsPerSample")
    }
    return PcmInt(
        bitDepth = bitDepth,
        endianness = Endianness.Little,
        layout = SampleLayout.Interleaved,
        signed = true,
        packed = true,
    )
}
