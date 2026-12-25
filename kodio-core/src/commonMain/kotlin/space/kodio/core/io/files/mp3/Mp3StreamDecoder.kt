package space.kodio.core.io.files.mp3

import kotlinx.io.Source
import space.kodio.core.io.files.ChunkedPcmWriter
import space.kodio.core.io.files.mp3.id3.ID3V1_TAG_SIZE
import space.kodio.core.io.files.mp3.id3.ID3V2_HEADER_SIZE
import space.kodio.core.io.files.mp3.id3.excludeTrailingId3v1
import space.kodio.core.io.files.mp3.id3.readSyncsafeInt
import space.kodio.core.io.files.mp3.id3.skipId3v2Tag
import space.kodio.core.io.files.mp3.minimp3.MINIMP3_MAX_SAMPLES_PER_FRAME
import space.kodio.core.io.files.mp3.minimp3.MiniMp3
import space.kodio.core.io.files.mp3.minimp3.Mp3dec
import space.kodio.core.io.files.mp3.minimp3.Mp3decFrameInfo

/**
 * Decodes MP3 frame by frame into chunks of interleaved signed 16-bit little-endian PCM; see
 * [nextChunk]. Skips a leading ID3v2 tag and a trailing ID3v1 tag.
 *
 * The output format is that of the first frame that decodes; later frames are appended as they
 * decode, whatever their format.
 *
 * Over a whole array ([of]) the frames are decoded in place. Over a [Source] ([open]) the decoder
 * keeps a fixed window of the input and produces the same PCM, byte for byte:
 * [MiniMp3.decodeFrame]'s result depends on how much data follows the frame (it checks the next
 * frame headers and may scan ahead to resynchronize), but never on more than [MAX_FRAME_REACH]
 * bytes past the position where it finds a frame. The window keeps at least that much (plus a
 * possible ID3v1 tag) after the frame, and a resync scan that has to look further first skips
 * the bytes it has proven hold no frame. Not thread-safe.
 *
 * @throws IllegalArgumentException from [open] / [of] if the data holds no audio, and
 *   [IllegalStateException] if no frame decodes.
 */
internal class Mp3StreamDecoder private constructor(
    private val source: Source?,
    private val buf: ByteArray,
    private var limit: Int,
    private var eof: Boolean,
) {
    /** File offset of `buf[0]`. */
    private var bufStart = 0L

    /** Offset in [buf] of the next frame. */
    private var pos = 0

    /** File offset of the first audio byte (after an ID3v2 tag). */
    private var audioStart = 0L

    /** Whether [audioStart] is known; [findEnd] needs it. */
    private var positioned = false

    /** End of the audio in [buf] (before an ID3v1 tag); known once [eof] is set. */
    private var end = -1

    private val dec = Mp3dec().also { MiniMp3.init(it) }
    private val info = Mp3decFrameInfo()
    private val pcm = ShortArray(MINIMP3_MAX_SAMPLES_PER_FRAME)
    private var finished = false
    private var failure: Throwable? = null // thrown once the PCM decoded before it is handed out
    private lateinit var out: ChunkedPcmWriter

    /** Sample rate of the first decoded frame. */
    var sampleRate = 0
        private set

    /** Channel count (1 or 2) of the first decoded frame. */
    var channels = 0
        private set

    /** PCM bytes produced so far (all of them once [nextChunk] returned null). */
    val sizeInBytes: Long get() = out.sizeInBytes

    /**
     * Returns the next chunk of PCM (whole sample frames), or null at the end. Blocks while
     * reading the source; errors of the source propagate as they are, after the PCM decoded
     * before them (the call that hits the error returns that PCM, the next one throws).
     */
    fun nextChunk(): ByteArray? {
        out.poll()?.let { return it }
        failure?.let { throw it }
        try {
            while (true) {
                out.poll()?.let { return it }
                if (finished) return null
                val samples = nextFrame()
                if (samples < 0) {
                    finished = true
                    out.finish()
                } else if (samples > 0) {
                    out.writeS16Le(pcm, samples * info.channels)
                }
            }
        } catch (e: Throwable) {
            failure = e
            out.finish()
            return out.poll() ?: throw e
        }
    }

    /** Positions the decoder at the first audio byte and decodes until the first frame with PCM. */
    private fun start(chunkBytes: (sampleRate: Int, channels: Int) -> Int) {
        if (source == null) {
            require(limit > 0) { "Empty MP3 buffer" }
            pos = skipId3v2Tag(buf)
            audioStart = pos.toLong()
            end = excludeTrailingId3v1(buf, pos)
        } else {
            fill()
            require(limit > 0) { "Empty MP3 buffer" }
            // Like skipId3v2Tag: the window holds at least the 10-byte header unless the file is shorter.
            if (limit >= ID3V2_HEADER_SIZE && buf[0] == 'I'.code.toByte() && buf[1] == 'D'.code.toByte() &&
                buf[2] == '3'.code.toByte()
            ) {
                skipTo(ID3V2_HEADER_SIZE + readSyncsafeInt(buf, 6).toLong())
            }
            audioStart = bufStart + pos
            positioned = true
            if (eof) findEnd()
        }
        require(!eof || pos < end) { "No MPEG audio frames found" }

        while (true) {
            val samples = nextFrame()
            check(samples >= 0) { "MP3 decode produced no PCM samples" }
            if (samples == 0) continue
            sampleRate = info.hz
            channels = info.channels
            check(sampleRate > 0 && channels in 1..2) { "invalid MP3 format hz=$sampleRate ch=$channels" }
            out = ChunkedPcmWriter(frameBytes = channels * 2, chunkBytes = chunkBytes(sampleRate, channels))
            out.writeS16Le(pcm, samples * info.channels)
            return
        }
    }

    /**
     * Decodes the frame at [pos] into [pcm] and moves past it. Returns the samples per channel
     * (0 for a frame without PCM), or -1 at the end of the audio.
     */
    private fun nextFrame(): Int {
        while (true) {
            if (!eof && limit - pos < FILL_THRESHOLD) fill()
            val remaining = if (eof) end - pos else limit - pos - ID3V1_TAG_SIZE
            if (remaining <= 0) return -1
            if (!eof) {
                // remaining >= 2 * MAX_FRAME_REACH here. A frame found within remaining - MAX_FRAME_REACH
                // decodes exactly as it would with the whole file after it.
                val at = MiniMp3.locateFrame(dec, buf, pos, remaining)
                if (at > remaining - MAX_FRAME_REACH) {
                    // A resync scan (the decoder has failed to continue at pos): every candidate before
                    // remaining - MAX_FRAME_REACH failed for good. Skip those bytes, clearing the decoder
                    // as decodeFrame does before it scans, and scan on with more data.
                    dec.clear()
                    pos += remaining - MAX_FRAME_REACH
                    continue
                }
            }
            val samples = MiniMp3.decodeFrame(dec, buf, pos, remaining, pcm, 0, info)
            if (info.frameBytes == 0) return -1
            pos += info.frameBytes
            return samples
        }
    }

    /**
     * Reads until [buf] holds [FILL_THRESHOLD] unread bytes or the source ends. No more than that:
     * a slow source, such as internet radio, must not delay the audio that already arrived.
     */
    private fun fill() {
        val src = source ?: return
        if (buf.size - pos < FILL_THRESHOLD) {
            buf.copyInto(buf, 0, pos, limit)
            bufStart += pos
            limit -= pos
            pos = 0
        }
        while (limit - pos < FILL_THRESHOLD) {
            val n = src.readAtMostTo(buf, limit, buf.size)
            if (n < 0) {
                eof = true
                if (positioned) findEnd()
                return
            }
            limit += n
        }
    }

    /** Skips to file offset [target] (the end of an ID3v2 tag), or to the end of the file if it is shorter. */
    private fun skipTo(target: Long) {
        if (target <= bufStart + limit) {
            pos = (target - bufStart).toInt()
            return
        }
        var remaining = target - (bufStart + limit)
        bufStart += limit
        pos = 0
        limit = 0
        val src = source!!
        while (remaining > 0 && !eof) {
            val n = src.readAtMostTo(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (n < 0) eof = true else {
                bufStart += n
                remaining -= n
            }
        }
        if (!eof) fill()
    }

    /** Sets [end] once the whole file has been read, as [excludeTrailingId3v1] does over the whole array. */
    private fun findEnd() {
        val fileSize = bufStart + limit
        val tagStart = fileSize - ID3V1_TAG_SIZE
        end = if (fileSize - audioStart >= ID3V1_TAG_SIZE && tagStart >= audioStart) {
            val i = (tagStart - bufStart).toInt()
            if (buf[i] == 'T'.code.toByte() && buf[i + 1] == 'A'.code.toByte() && buf[i + 2] == 'G'.code.toByte()) i else limit
        } else {
            limit
        }
    }

    companion object {
        /**
         * Bytes past a found frame's position that [MiniMp3.decodeFrame] may examine or compare its
         * input length against: a free-format size search (2 x 2304 bytes) or the ten
         * following frames of at most about 2.3 KB each, with headers.
         */
        internal const val MAX_FRAME_REACH = 32 shl 10

        /** Unread bytes the decoder needs unless the source has ended. */
        private const val FILL_THRESHOLD = 2 * MAX_FRAME_REACH + ID3V1_TAG_SIZE

        /** Default input window; at least twice [FILL_THRESHOLD], so the unread bytes rarely move. */
        const val DEFAULT_WINDOW_BYTES = 256 shl 10

        /** Decodes [bytes] in place, without copying them. */
        fun of(bytes: ByteArray, chunkBytes: (sampleRate: Int, channels: Int) -> Int): Mp3StreamDecoder =
            Mp3StreamDecoder(null, bytes, bytes.size, eof = true).also { it.start(chunkBytes) }

        /**
         * Reads [source] (positioned at the start of the file, never closed) through a window of
         * [windowBytes] (0 for the default; raised to the minimum the decoder needs).
         */
        fun open(
            source: Source,
            chunkBytes: (sampleRate: Int, channels: Int) -> Int,
            windowBytes: Int = 0,
        ): Mp3StreamDecoder {
            val size = if (windowBytes <= 0) DEFAULT_WINDOW_BYTES else maxOf(windowBytes, 2 * FILL_THRESHOLD)
            return Mp3StreamDecoder(source, ByteArray(size), 0, eof = false).also { it.start(chunkBytes) }
        }
    }
}
