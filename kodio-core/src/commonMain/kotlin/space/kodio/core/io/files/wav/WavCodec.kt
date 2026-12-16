package space.kodio.core.io.files.wav

import kotlinx.io.Source
import kotlinx.io.Sink
import space.kodio.core.AudioFormat
import space.kodio.core.io.AudioSource
import space.kodio.core.io.files.AudioFileCodec
import space.kodio.core.io.files.AudioFileFormat
import space.kodio.core.io.files.ChunkedPcmWriter
import space.kodio.core.io.files.DecodedPcm
import space.kodio.core.io.files.StreamingPcmDecoder
import space.kodio.core.io.files.asUncopiedSource
import space.kodio.core.io.files.readAllToDecodedPcm
import space.kodio.core.io.files.metadata.AudioFileMetadata

internal object WavCodec : AudioFileCodec {
    override val format: AudioFileFormat = AudioFileFormat.Wav
    override val extensions: Set<String> = setOf("wav", "wave")
    override val canEncode: Boolean = true

    override fun matchesMagic(prefix: ByteArray): Boolean =
        prefix.size >= 12 &&
            prefix[0] == 'R'.code.toByte() &&
            prefix[1] == 'I'.code.toByte() &&
            prefix[2] == 'F'.code.toByte() &&
            prefix[3] == 'F'.code.toByte() &&
            prefix[8] == 'W'.code.toByte() &&
            prefix[9] == 'A'.code.toByte() &&
            prefix[10] == 'V'.code.toByte() &&
            prefix[11] == 'E'.code.toByte()

    override fun readMetadata(source: Source): AudioFileMetadata = readWavMetadata(source)

    override fun decode(source: Source): AudioSource = readWav(source)

    override fun decodeBytes(bytes: ByteArray): DecodedPcm =
        openWavStream(bytes.asUncopiedSource(), { ChunkedPcmWriter.WHOLE_FILE_CHUNK_BYTES }, bytes.size.toLong())
            .readAllToDecodedPcm()

    /** Streams the samples straight from the file; see [openWavStream]. */
    override fun openStream(source: Source, chunkBytes: (AudioFormat) -> Int, inputBytes: Long?): StreamingPcmDecoder =
        openWavStream(source, chunkBytes, inputBytes)

    override fun encode(from: AudioSource, to: Sink) = writeWav(from, to)
}
