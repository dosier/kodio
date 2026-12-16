@file:OptIn(ExperimentalAtomicApi::class)

package space.kodio.core.io.files

import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.io.Buffer
import kotlinx.io.RawSource
import kotlinx.io.Source
import kotlinx.io.buffered
import kotlinx.io.files.FileSystem
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import space.kodio.core.AudioFlow
import space.kodio.core.AudioFormat
import space.kodio.core.AudioRecording
import space.kodio.core.io.files.metadata.AudioFileMetadata
import space.kodio.core.util.namedLogger

private val logger = namedLogger("AudioFileReader")

/**
 * Reads an audio file from disk, either whole as an [AudioRecording] ([read]) or chunk by chunk
 * as an [AudioFlow] for playback ([stream]).
 *
 * Format is resolved via magic-byte sniffing with extension fallback
 * (see [resolveCodec]).
 *
 * @param path The file path to read from.
 * @param fileSystem The file system to use (default: [SystemFileSystem]).
 */
class AudioFileReader(
    private val path: Path,
    private val fileSystem: FileSystem = SystemFileSystem
) {

    /**
     * Reads the audio file and returns an [AudioRecording].
     *
     * Every format but MP3 without a Xing/LAME or VBRI header is decoded straight from the file,
     * so only the decoded PCM is held in memory, not the file as well.
     *
     * @throws AudioFileReadError.InvalidFile if the file is not a valid audio file.
     * @throws AudioFileReadError.UnsupportedFormat if the audio encoding is not supported.
     * @throws AudioFileReadError.IO if a filesystem-level error occurs.
     */
    fun read(): AudioRecording {
        validatePathExtension(path)
        return readBytes(path, fileSystem)
    }

    /**
     * Opens the audio file for streaming playback: the returned [AudioFlow] decodes the file
     * chunk by chunk while it is collected, so neither the file nor its decoded PCM is held in
     * memory as a whole, and playback can start after the first chunk instead of after the whole
     * file. Pass it to `Kodio.play(audioFlow)` or `Player.loadAudioFlow(audioFlow)`.
     *
     * ```kotlin
     * val audio = AudioFileReader(Path("album.flac")).stream()
     * Kodio.play(audio)
     * ```
     *
     * This call blocks while it reads the file's header (like [read], call it off the main
     * thread), so [AudioFlow.format] is known at once and a file that is not valid audio fails
     * here. The flow is cold: each collection opens the file again, decodes it from the start on
     * a background dispatcher, and closes the file when the collection completes, fails or is
     * cancelled. Chunks are about 100 ms of audio each, but at least 16 KiB, so low-rate or mono
     * files get longer ones; the collector owns them.
     *
     * [AudioFlow.knownByteCount] is the PCM length the header announces, or null if it does
     * not say. For WAV, AIFF and AU it is exactly the whole sample frames the file holds, also
     * when the header gives no length or one past the end of the file. The flow never emits more: a file that decodes to more fails (after the announced
     * part), unless the excess is at most one second (a stray frame), which is dropped. A damaged or cut file
     * can decode to less.
     *
     * Damage found while decoding is concealed or reported as for [read], but the error is
     * thrown from the flow, after the chunks before it were emitted; a player then ends in
     * `AudioPlaybackSession.State.Error`.
     *
     * Every supported format streams this way: WAV, AIFF and AU pass their samples through chunk
     * by chunk, FLAC decodes frame by frame, and so does MP3 with a Xing/LAME or VBRI header (most
     * encoders write one; its frame count gives the length). Only MP3 without such a header is
     * decoded whole by this call, and the flow then emits the decoded recording
     * ([AudioRecording.asAudioFlow]).
     *
     * **Long files:** the player's transport buffer holds at most `PlaybackBufferConfig.maxBytes`
     * (64 MB) or `maxDuration` (60 s) of PCM by default, and does not yet make the decoder wait
     * while it is full. Until that is fixed in the playback transport, a streamed file whose PCM
     * exceeds 64 MB (or, when no length is known, 60 s) plays only its last part.
     *
     * @throws AudioFileReadError.InvalidFile if the file is not a valid audio file.
     * @throws AudioFileReadError.UnsupportedFormat if the audio encoding is not supported.
     * @throws AudioFileReadError.IO if a filesystem-level error occurs.
     */
    fun stream(): AudioFlow {
        validatePathExtension(path)
        return streamFile(path, fileSystem)
    }

    fun readMetadata(): AudioFileMetadata {
        validatePathExtension(path)
        return readMetadataBytes(path, fileSystem)
    }

    private fun validatePathExtension(path: Path) {
        val ext = extensionFromFileName(path.toString()) ?: return
        if (AudioFileCodecs.fromExtension(ext) == null) {
            throw AudioFileReadError.UnsupportedFormat("Unsupported file extension: '$ext'")
        }
    }

    companion object {
        /**
         * Reads an audio file from an in-memory byte array.
         *
         * Format is auto-detected from magic bytes; [fileName] provides an
         * extension fallback when magic is inconclusive.
         *
         * @throws AudioFileReadError.InvalidFile if the bytes are not a valid audio file.
         * @throws AudioFileReadError.UnsupportedFormat if the audio encoding is not supported.
         */
        fun read(bytes: ByteArray, fileName: String? = null): AudioRecording =
            decodeBytes(bytes, fileName, explicit = null)

        /**
         * Streams an audio file held in memory (for example from `Res.readBytes(...)`): like
         * [AudioFileReader.stream], but decodes from [bytes], so the decoded PCM is never held
         * as a whole. The flow is cold and can be collected any number of times. [bytes] is
         * used in place, not copied: do not modify it while the flow may be collected.
         *
         * Format is auto-detected from magic bytes; [fileName] provides an extension fallback.
         *
         * @throws AudioFileReadError.InvalidFile if the bytes are not a valid audio file.
         * @throws AudioFileReadError.UnsupportedFormat if the audio encoding is not supported.
         */
        fun stream(bytes: ByteArray, fileName: String? = null): AudioFlow =
            streamBytes(bytes, fileName)

        /**
         * Streams an audio file from [source] (for example an Android `ContentResolver` stream):
         * like [AudioFileReader.stream], but the flow can be collected only once, because a
         * [Source] cannot be rewound; a second collection throws [IllegalStateException]. (An MP3
         * without a Xing/LAME or VBRI header is decoded whole by this call, so its flow can be
         * collected again.) For a player that may restart (stop, then play again), prefer
         * [AudioFileReader.stream] or [stream] with bytes.
         *
         * A [Source] has no known size, so the checks that need one do not run:
         * [AudioFlow.knownByteCount] is the length the header announces (null if it gives none),
         * not the exact length a path or bytes give for WAV, AIFF and AU, and a cut file emits
         * less than it announces. An MP3 whose Xing header is stale (files joined with `cat`)
         * and a FLAC whose STREAMINFO total is too small stream their announced part, then fail
         * with [AudioFileReadError.InvalidFile] (an excess of at most one second is dropped).
         *
         * This call reads the header from [source] and takes ownership of it: [source] is closed
         * when the collection completes, fails or is cancelled, or at once if this call fails or
         * the format does not stream. If the flow is never collected, close [source] yourself.
         *
         * Format is auto-detected from magic bytes; [fileName] provides an extension fallback.
         *
         * @throws AudioFileReadError.InvalidFile if the data is not a valid audio file.
         * @throws AudioFileReadError.UnsupportedFormat if the audio encoding is not supported.
         * @throws AudioFileReadError.IO if reading [source] fails.
         */
        fun stream(source: Source, fileName: String? = null): AudioFlow =
            streamSource(source, fileName)

        /**
         * Reads metadata from an in-memory byte array without decoding PCM.
         */
        fun readMetadata(bytes: ByteArray, fileName: String? = null): AudioFileMetadata =
            metadataFromBytes(bytes, fileName, explicit = null)

        /** Chunk size of [read] results, as for whole-array decodes. */
        private val recordingChunkBytes: (AudioFormat) -> Int = { ChunkedPcmWriter.WHOLE_FILE_CHUNK_BYTES }

        /** Chunk size of streamed flows: about 100 ms, at least 16 KiB (the decoder keeps chunks frame-aligned). */
        internal val streamChunkBytes: (AudioFormat) -> Int = { format ->
            (format.bytesPerFrame.toLong() * format.sampleRate / 10)
                .coerceIn(MIN_STREAM_CHUNK_BYTES.toLong(), ChunkedPcmWriter.WHOLE_FILE_CHUNK_BYTES.toLong()).toInt()
        }

        internal fun readBytes(path: Path, fileSystem: FileSystem): AudioRecording = readErrors {
            fileSystem.source(path).buffered().use { source ->
                decodeSource(source, path.toString(), explicit = null)
            }
        }

        internal fun readMetadataBytes(path: Path, fileSystem: FileSystem): AudioFileMetadata = readErrors {
            fileSystem.source(path).buffered().use { source ->
                metadataFromBytes(source.readByteArray(), path.toString(), explicit = null)
            }
        }

        internal fun decodeBytes(
            bytes: ByteArray,
            fileName: String?,
            explicit: AudioFileFormat?,
        ): AudioRecording {
            val codec = resolveCodec(probePrefix(bytes), fileName, explicit)
            return decodeWhole(codec, bytes)
        }

        private fun decodeWhole(codec: AudioFileCodec, bytes: ByteArray): AudioRecording {
            val pcm = readErrors { codec.decodeBytes(bytes) }
            return AudioRecording.fromOwnedChunks(format = pcm.format, chunks = pcm.chunks)
        }

        internal fun metadataFromBytes(
            bytes: ByteArray,
            fileName: String?,
            explicit: AudioFileFormat?,
        ): AudioFileMetadata {
            val codec = resolveCodec(probePrefix(bytes), fileName, explicit)
            return readErrors { codec.readMetadataBytes(bytes) }
        }

        /** Decodes the rest of [source] without closing it; a streaming codec never holds the input whole. */
        internal fun decodeSource(
            source: Source,
            fileName: String?,
            explicit: AudioFileFormat?,
        ): AudioRecording = readErrors {
            when (val opened = openPcm(source, fileName, explicit, recordingChunkBytes)) {
                is OpenedPcm.Whole -> opened.recording
                is OpenedPcm.Streaming -> opened.decoder.readAllToDecodedPcm()
                    .let { AudioRecording.fromOwnedChunks(format = it.format, chunks = it.chunks) }
            }
        }

        internal fun metadataFromSource(
            source: Source,
            fileName: String?,
            explicit: AudioFileFormat?,
        ): AudioFileMetadata = metadataFromBytes(source.readByteArray(), fileName, explicit)

        // --- Streaming ---------------------------------------------------------------

        internal fun streamFile(path: Path, fileSystem: FileSystem): AudioFlow = streamReopenable(
            fileName = path.toString(),
            inputBytes = readErrors { fileSystem.metadataOrNull(path)?.size?.takeIf { it >= 0 } },
        ) { fileSystem.source(path).buffered() }

        internal fun streamBytes(bytes: ByteArray, fileName: String?): AudioFlow =
            streamReopenable(fileName, bytes.size.toLong()) { bytes.asUncopiedSource() }

        /**
         * Streams input that [openSource] opens afresh, from the start, for each collection (a
         * file or bytes). Reads the header once now for the format, then again per collection.
         */
        private fun streamReopenable(fileName: String?, inputBytes: Long?, openSource: () -> Source): AudioFlow {
            val first = readErrors { openSource().use { openPcm(it, fileName, null, streamChunkBytes, inputBytes) } }
            val decoder = when (first) {
                is OpenedPcm.Whole -> return first.recording.asAudioFlow()
                is OpenedPcm.Streaming -> first.decoder
            }
            val format = decoder.format
            return streamingFlow(format, decoder.expectedByteCount) {
                val source = readErrors { openSource() }
                val reopened = try {
                    readErrors { openPcm(source, fileName, null, streamChunkBytes, inputBytes) }
                } catch (e: Throwable) {
                    source.close()
                    throw e
                }
                if (reopened !is OpenedPcm.Streaming || reopened.decoder.format != format) {
                    source.close()
                    throw AudioFileReadError.InvalidFile("${fileName ?: "Input"} changed since it was opened for streaming")
                }
                reopened.decoder to source
            }
        }

        internal fun streamSource(source: Source, fileName: String?): AudioFlow {
            val opened = try {
                readErrors { openPcm(source, fileName, null, streamChunkBytes) }
            } catch (e: Throwable) {
                source.close()
                throw e
            }
            val decoder = when (opened) {
                is OpenedPcm.Whole -> {
                    source.close()
                    return opened.recording.asAudioFlow()
                }
                is OpenedPcm.Streaming -> opened.decoder
            }
            val collected = AtomicBoolean(false)
            return streamingFlow(decoder.format, decoder.expectedByteCount) {
                check(collected.compareAndSet(expectedValue = false, newValue = true)) {
                    "This AudioFlow reads a Source and can be collected only once; " +
                        "use AudioFileReader(path).stream() or AudioFileReader.stream(bytes) to replay"
                }
                decoder to source
            }
        }

        /**
         * A cold flow that calls [open] on each collection and emits the decoder's chunks, closing
         * the returned resource however the collection ends. Decoding runs on [fileReadDispatcher]
         * and stays at most [STREAM_READ_AHEAD_CHUNKS] chunks ahead of the collector. A decode
         * error travels through the buffer behind the chunks decoded before it, so the collector
         * receives all of them first.
         */
        private fun streamingFlow(
            format: AudioFormat,
            knownByteCount: Long?,
            open: () -> Pair<StreamingPcmDecoder, AutoCloseable>,
        ): AudioFlow {
            val data = flow<Any> {
                val (decoder, resource) = try {
                    open()
                } catch (e: Throwable) {
                    emit(StreamFailure(e))
                    return@flow
                }
                try {
                    var emitted = 0L
                    while (true) {
                        val chunk = try {
                            readErrors { decoder.nextChunk() } ?: break
                        } catch (e: Throwable) {
                            emit(StreamFailure(e))
                            break
                        }
                        if (knownByteCount != null && emitted + chunk.size > knownByteCount) {
                            // The flow promised knownByteCount bytes, and players size their buffer
                            // by it: never emit more. See [overrunError].
                            val room = (knownByteCount - emitted).toInt()
                            if (room > 0) emit(chunk.copyOf(room))
                            val error = try {
                                readErrors { overrunError(decoder, knownByteCount, emitted + chunk.size) }
                            } catch (e: Throwable) {
                                e
                            }
                            if (error != null) emit(StreamFailure(error))
                            break
                        }
                        emitted += chunk.size
                        emit(chunk)
                    }
                } finally {
                    resource.close()
                }
            }.buffer(STREAM_READ_AHEAD_CHUNKS).flowOn(fileReadDispatcher).map { item ->
                if (item is StreamFailure) throw item.error
                item as ByteArray
            }
            return AudioFlow(format, data, knownByteCount)
        }

        private class StreamFailure(val error: Throwable)

        /**
         * Called once [decoder] has produced [decoded] bytes, more than the [announced] length the
         * flow published as [AudioFlow.knownByteCount]; nothing past [announced] is emitted. An
         * overrun of up to one second (a stray frame after the counted ones) ends the flow
         * normally: the rest is decoded and dropped. A larger one means the header is wrong (MP3
         * files joined with `cat` keep the first file's header), and the flow fails rather than
         * drop the rest silently. The limit does not grow with [announced]: a long file must not
         * lose more than a stray frame that [read] would return.
         */
        private fun overrunError(decoder: StreamingPcmDecoder, announced: Long, decoded: Long): Throwable? {
            val format = decoder.format
            val tolerance = format.bytesPerFrame.toLong() * format.sampleRate
            var total = decoded
            while (total - announced <= tolerance) {
                val chunk = decoder.nextChunk()
                if (chunk == null) {
                    logger.warn { "Audio decodes to $total PCM bytes, its header says $announced; dropped the rest" }
                    return null
                }
                total += chunk.size
            }
            return AudioFileReadError.InvalidFile(
                "Audio decodes to more than the $announced PCM bytes its header announces; " +
                    "use read() to decode it whole"
            )
        }

        /**
         * Resolves the codec from the start of [source] and opens it as a stream, or decodes the
         * rest of [source] whole if the codec cannot stream. Does not close [source].
         */
        private fun openPcm(
            source: Source,
            fileName: String?,
            explicit: AudioFileFormat?,
            chunkBytes: (AudioFormat) -> Int,
            inputBytes: Long? = null,
        ): OpenedPcm {
            val codec = resolveCodec(probePrefix(source), fileName, explicit)
            val decoder = codec.openStream(source, chunkBytes, inputBytes)
                ?: return OpenedPcm.Whole(decodeWhole(codec, source.readByteArray()))
            return OpenedPcm.Streaming(decoder)
        }

        private sealed class OpenedPcm {
            class Streaming(val decoder: StreamingPcmDecoder) : OpenedPcm()
            class Whole(val recording: AudioRecording) : OpenedPcm()
        }

        /** Rethrows [AudioFileReadError]s and wraps any other [Exception] in [AudioFileReadError.IO]. */
        private inline fun <T> readErrors(block: () -> T): T = try {
            block()
        } catch (e: AudioFileReadError) {
            throw e
        } catch (e: Exception) {
            throw AudioFileReadError.IO(e)
        }

        private const val MIN_STREAM_CHUNK_BYTES = 16 shl 10
        private const val STREAM_READ_AHEAD_CHUNKS = 4
    }
}

/** Up to [maxLength] bytes from the start of [source], without consuming them. */
internal fun probePrefix(source: Source, maxLength: Int = 64): ByteArray {
    val prefix = ByteArray(maxLength)
    val peek = source.peek()
    var n = 0
    while (n < maxLength) {
        val read = peek.readAtMostTo(prefix, n, maxLength)
        if (read < 0) break
        n += read
    }
    return if (n == maxLength) prefix else prefix.copyOf(n)
}

/** A [Source] over this array that copies only what is read ([Buffer.write] would copy it all first). */
internal fun ByteArray.asUncopiedSource(): Source = ByteArrayRawSource(this).buffered()

private class ByteArrayRawSource(private val bytes: ByteArray) : RawSource {
    private var pos = 0

    override fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
        if (pos == bytes.size) return -1
        val n = minOf(byteCount, (bytes.size - pos).toLong()).toInt()
        sink.write(bytes, pos, pos + n)
        pos += n
        return n.toLong()
    }

    override fun close() = Unit
}
