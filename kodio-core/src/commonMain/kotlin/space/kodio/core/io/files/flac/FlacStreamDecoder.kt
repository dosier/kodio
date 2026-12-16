package space.kodio.core.io.files.flac

import kotlinx.io.Source
import space.kodio.core.io.files.ChunkedPcmWriter
import space.kodio.core.io.files.flac.FlacDecoder.FlacDamage
import space.kodio.core.io.files.flac.FlacDecoder.MAX_CONCEALED_FRAMES
import space.kodio.core.io.files.flac.FlacDecoder.MAX_CONCEALED_LEAD
import space.kodio.core.io.files.flac.FlacDecoder.MAX_FRAME_HEADER_BYTES
import space.kodio.core.io.files.flac.FlacDecoder.MAX_INT_SAMPLE_BITS
import space.kodio.core.io.files.flac.FlacDecoder.SampleBuffers
import space.kodio.core.util.namedLogger

private val logger = namedLogger("FlacDecoder")

/**
 * Decodes a FLAC stream frame by frame into chunks of interleaved PCM; see [nextChunk].
 *
 * This is the only FLAC decode path: [FlacDecoder.decode] runs it over a whole array ([of]),
 * and streaming reads run it over a [Source] ([open]). The input is seen through a window:
 * over an array the window is the array itself; over a [Source] it is a buffer that starts at
 * twice STREAMINFO's maximum frame size (at least [MIN_WINDOW_BYTES]), keeps only the bytes
 * from the current frame on, and doubles when a frame does not fit, up to [MAX_FRAME_BYTES].
 *
 * Frames are self-delimiting, so a frame is decoded once it is in the window; a frame that runs
 * past the window end fails with [FlacEndOfDataException], and the window is refilled (and grown)
 * and the frame decoded again. Only the bytes before the window end differ from a whole-array
 * decode, so both inputs produce the same PCM, damage handling included. One limit applies to
 * both: a frame may span at most [MAX_FRAME_BYTES] (the largest valid stereo frame is about
 * 540 KB). A longer one is treated as a damaged frame, so a crafted stream cannot make the
 * window grow to the size of the file.
 *
 * Damage policy (like libFLAC's decode-through-errors): a frame whose header passes CRC-8 but
 * whose subframes or CRC-16 fail is replaced by silence of the same length, so timing is kept.
 * Bytes that are not a valid frame header are skipped. STREAMINFO's total sample count is not
 * trusted: every frame is decoded and a mismatch is only logged. Frames that fail to decode share
 * a read budget proportional to the input passed so far, so crafted false syncs or runs of
 * crafted in-sequence headers cannot make the work grow with their count times the file size.
 *
 * [nextChunk] throws [FlacFormatException] if no frame decodes, or more than half of the output
 * is concealed (checked at the end, after earlier chunks were returned). Decoding also stops as
 * soon as concealed silence exceeds the decoded audio by more than [MAX_CONCEALED_LEAD] samples,
 * so damage cannot inflate the output without bound. It throws [FlacFormatChangeException] if a
 * frame's sample rate, channel count or bit depth differs from STREAMINFO. Errors of the
 * [Source] propagate as they are.
 *
 * Not thread-safe. Never closes the [Source].
 */
internal class FlacStreamDecoder private constructor(
    val header: FlacStreamHeader,
    private var buf: ByteArray,
    /** Window-relative offset of the next byte to decode. */
    private var pos: Int,
    /** Window-relative end of the valid bytes. */
    private var limit: Int,
    /** Absolute stream offset of `buf[0]`. */
    private var base: Long,
    private val source: Source?,
    chunkBytes: Int,
) {

    private val info = header.streamInfo

    val sampleRate: Int = info.sampleRate
    val channels: Int = info.channels

    /** Output bits per sample: 16, 24 or 32; see [FlacDecoder.outputBitsFor]. */
    val bitsPerSample: Int = FlacDecoder.outputBitsFor(info.bitsPerSample)
    private val outBytes = bitsPerSample / 8
    private val shift = bitsPerSample - info.bitsPerSample

    /** Bytes per interleaved sample frame of the output. */
    val frameBytes: Int = channels * outBytes

    private val out = ChunkedPcmWriter(frameBytes, chunkBytes, expectedBytes = info.totalSamples * frameBytes)

    /** PCM bytes produced so far (all of them once [nextChunk] returned null). */
    val sizeInBytes: Long get() = out.sizeInBytes

    /** Current window size in bytes; internal, for tests. */
    internal val windowSize: Int get() = buf.size

    private var eof = source == null
    private var finished = false
    private var failure: Throwable? = null // thrown once the PCM decoded before it is handed out

    // STREAMINFO block sizes are untrusted (IETF faulty/01 under-reports them); start there
    // and grow per frame. The frame header can describe at most 65535 samples.
    private val buffers = SampleBuffers(info.channels, info.maxBlockSize.coerceAtLeast(16))
    private var decodedSamples = 0L // output samples per channel, concealed ones included
    private var framesDecoded = 0
    private var lostSyncBytes = 0L
    private val concealed = ArrayList<LongRange>()
    private var concealedSamples = 0L

    // Frame-number bookkeeping, used to tell real frames from false syncs and to find frames
    // lost to damaged headers. In a fixed-blocksize stream the coded number counts frames,
    // in a variable-blocksize stream it counts samples.
    private var lastNumber = -1L // coded number of the last accepted or concealed frame; -1 = none yet
    private var lastBlockSize = 0 // 0 until a frame is accepted or concealed through its trusted header
    private var nominalBlockSize = 0 // block size of a fixed-blocksize stream
    private var largestBlockSize = 0 // largest block size of an accepted or concealed frame
    private var fixedSizesConsistent = true // false for frame-numbered streams that vary the block size anyway

    // Old Flake files (IETF subset/27) set the fixed-blocksize bit but code sample numbers.
    // Two CRC-16-verified frames in a row decide it. Until then, guess from STREAMINFO: a
    // truly fixed-blocksize stream has equal minimum and maximum block sizes (Flake's do not).
    private var fixedBitCountsSamples = info.minBlockSize != info.maxBlockSize
    private var lastWasDecoded = false // the last accepted frame passed CRC-16 (not concealed)
    private var blockSteps = 0 // verified frame pairs whose numbers are exactly one block apart

    // Absolute offset where the bytes not yet explained by a frame start: the end of the last
    // decoded frame, or the body of the last concealed one. Used to recognise a final frame lost
    // to damage.
    private var unexplainedFrom = header.firstFrameOffset.toLong()

    // Bytes read by failed frame decodes; see [failedReadAllowance].
    private var failedBytesRead = 0L

    /**
     * Returns the next chunk of PCM (whole sample frames, a fresh array the caller owns), or null
     * once the stream is fully decoded. Blocks while reading the [Source].
     *
     * On a decode or read error, the PCM decoded before it is returned first (the last chunk may
     * be short); the error is thrown by the call after that, and by every later call.
     */
    fun nextChunk(): ByteArray? {
        out.poll()?.let { return it }
        failure?.let { throw it }
        try {
            while (true) {
                out.poll()?.let { return it }
                if (finished) return null
                if (!decodeNext()) {
                    finished = true
                    finish()
                }
            }
        } catch (e: Throwable) {
            failure = e
            out.finish()
            return out.poll() ?: throw e
        }
    }

    /** What the decoder concealed or skipped so far; complete once [nextChunk] returned null. */
    fun damage(): FlacDamage =
        FlacDamage(concealed.toList(), lostSyncBytes, info.totalSamples.takeIf { it > 0 && it != decodedSamples })

    // --- Decoding ---------------------------------------------------------------

    /** Handles the bytes at [pos]: one frame, or a skip to the next sync. False at the end of the data. */
    private fun decodeNext(): Boolean {
        if (!ensure(2)) return false
        var frameHeader = if (FlacDecoder.isFrameSync(buf, pos)) {
            ensure(MAX_FRAME_HEADER_BYTES)
            FlacDecoder.parseFrameHeader(buf, pos, limit, info)
        } else {
            null
        }
        // Not a frame start (or a false sync that fails CRC-8): cheap path, no exception.
        if (frameHeader == null) return skipToNextSync()

        val blockSize = frameHeader.blockSize
        val number = frameHeader.number
        val variable = frameHeader.variableBlockSize
        var countsSamples = variable || fixedBitCountsSamples
        var expectedNumber = when {
            lastNumber < 0 -> number
            countsSamples -> lastNumber + lastBlockSize
            else -> lastNumber + 1
        }

        val sameFormat = frameHeader.sampleRate == info.sampleRate &&
            frameHeader.channelCount == info.channels &&
            frameHeader.bitsPerSample == info.bitsPerSample

        // A header that passes CRC-8 but is out of sequence or in another format may be a false
        // sync. It is still decoded (it may be the next real frame after lost ones, or a format
        // change), but within the read budget of failed decodes: otherwise packed crafted headers
        // could each make the decoder read a 65535-sample body, for minutes of CPU on a small
        // file. An in-sequence header may also read a whole VERBATIM frame, so a real frame is
        // read in full even when the budget is spent, but a crafted run of them cannot each
        // read the rest of the file.
        val trusted = number == expectedNumber && sameFormat
        val allowance = failedReadAllowance()
        val maxRead = if (trusted) maxOf(allowance, frameHeader.verbatimBytes) else allowance

        var frameEnd = -1
        var failure: FlacFormatException? = null
        while (true) {
            val end = if (limit - pos > maxRead) pos + maxRead else limit
            try {
                frameEnd = FlacDecoder.decodeFrame(buf, end, frameHeader!!, buffers)
                break
            } catch (e: FlacFormatException) {
                if (e is FlacEndOfDataException) {
                    if (end == limit && fetchMore()) {
                        // Same bytes, moved by the refill: parses the same.
                        frameHeader = FlacDecoder.parseFrameHeader(buf, pos, limit, info)
                        continue
                    }
                    if (end - pos >= maxRead && hasDataAfter(end)) {
                        failure = FlacFormatException("FLAC frame longer than its read limit of $maxRead bytes")
                        break
                    }
                }
                failure = e
                break
            }
        }
        frameHeader!!
        val error = failure

        if (error != null) {
            failedBytesRead += buffers.readEnd - pos
            if (!trusted) {
                // The header passed CRC-8 by chance (a false sync inside frame data), or the
                // frame is out of place. Either way it says nothing reliable: skip it.
                lostSyncBytes++
            } else {
                logger.debug { "Concealing damaged FLAC frame at offset ${base + pos}: ${error.message}" }
                conceal(blockSize.toLong())
                lastNumber = number
                lastBlockSize = blockSize
                largestBlockSize = maxOf(largestBlockSize, blockSize)
                lastWasDecoded = false
                // A body cut off by the end of the data explains every byte up to it (a partial
                // download); a body that broke earlier may hide a lost final frame after it.
                unexplainedFrom = if (error is FlacEndOfDataException) base + limit else base + frameHeader.bodyOffset
                // The header passed CRC-8 and is in sequence, so its block size is as good as a
                // decoded frame's; without it a gap right after concealed frames would be lost.
                if (!variable && nominalBlockSize == 0) nominalBlockSize = blockSize
            }
            pos++
            return true
        }

        if (!sameFormat) {
            // A complete frame (CRC-16 matched) in another format. One AudioRecording has one
            // AudioFormat, so this cannot be represented; fail instead of playing it wrong.
            throw FlacFormatChangeException(
                FlacDecoder.describeFormatChange(frameHeader, info, decodedSamples, framesDecoded == 0)
            )
        }
        if (!variable && lastBlockSize > 1) {
            // Two verified frames in a row say how a fixed-blocksize stream numbers its frames
            // (a set lastBlockSize means a frame before this one was decoded or concealed).
            // A concealed frame before this one also counts, but only to show frame numbering:
            // its header passed CRC-8 and was in sequence, so its number and block size hold,
            // and without it damage from the first frame on would hide a wrong guess until
            // the frames lost in between are gone without concealment.
            val step = number - lastNumber
            val countsSamplesNow = when {
                step == 1L -> false
                // Sample numbers advance by at least the last block: frames were lost from a
                // stream that counts frames.
                step in 2 until lastBlockSize -> false
                !lastWasDecoded -> fixedBitCountsSamples
                // Also what a frame-numbered stream shows after losing exactly lastBlockSize - 1
                // frames. With a small block that gap would be concealed, so one such step is
                // not proof; two are (losing that exact count twice is not plausible).
                step == lastBlockSize.toLong() ->
                    if (lastBlockSize > MAX_CONCEALED_FRAMES + 1 || ++blockSteps >= 2) true else fixedBitCountsSamples
                else -> fixedBitCountsSamples
            }
            if (countsSamplesNow != fixedBitCountsSamples) {
                fixedBitCountsSamples = countsSamplesNow
                countsSamples = countsSamplesNow
                expectedNumber = if (countsSamples) lastNumber + lastBlockSize else lastNumber + 1
            }
        }
        if (number != expectedNumber) {
            val missing = number - expectedNumber
            val gap = when {
                missing <= 0 -> 0L
                countsSamples -> missing
                fixedSizesConsistent && missing <= MAX_CONCEALED_FRAMES -> missing * nominalBlockSize
                else -> 0L
            }
            // Bounded by real block sizes: a variable-blocksize stream counts samples, so a
            // corrupt or crafted number could otherwise claim millions of lost samples.
            val maxGap = MAX_CONCEALED_FRAMES * maxOf(largestBlockSize, blockSize)
            if (gap in 1..maxGap) {
                // Frames whose headers were destroyed: keep timing with silence.
                conceal(gap)
            } else {
                logger.debug { "FLAC frame number jumps from $expectedNumber to $number" }
            }
        }
        if (!variable) {
            if (nominalBlockSize == 0) {
                nominalBlockSize = blockSize
            } else if (blockSize != nominalBlockSize && !countsSamples && lastNumber >= 0 && number == lastNumber + 1) {
                fixedSizesConsistent = false
            }
        }
        lastNumber = number
        lastBlockSize = blockSize
        largestBlockSize = maxOf(largestBlockSize, blockSize)

        if (frameHeader.bitsPerSample > MAX_INT_SAMPLE_BITS) {
            out.writeInterleaved(buffers.longs, blockSize, info.channels, outBytes, shift)
        } else {
            out.writeInterleaved(buffers.ints, blockSize, info.channels, outBytes, shift)
        }
        decodedSamples += blockSize
        framesDecoded++
        lastWasDecoded = true
        pos = frameEnd
        unexplainedFrom = base + pos
        return true
    }

    /**
     * Bytes the next frame decode may read: [FAILED_READ_ALLOWANCE], plus [FAILED_READ_PER_BYTE]
     * per byte of the stream passed so far, minus what failed decodes already read, at most
     * [MAX_FRAME_BYTES]. This bounds the work of failed decodes to a small multiple of the input
     * size. Real false syncs are rare (one in millions of bytes) and a damaged real frame reads
     * about its own size, so a valid or damaged file never runs out. The same in a whole-array
     * and a streaming decode: it depends on stream offsets only.
     */
    private fun failedReadAllowance(): Int {
        val passed = base + pos - header.firstFrameOffset
        val allowance = FAILED_READ_ALLOWANCE + FAILED_READ_PER_BYTE * passed - failedBytesRead
        return allowance.coerceIn(0L, MAX_FRAME_BYTES.toLong()).toInt()
    }

    private fun conceal(samples: Long) {
        val realSamples = decodedSamples - concealedSamples
        if (concealedSamples + samples > realSamples + MAX_CONCEALED_LEAD) {
            throw FlacFormatException(
                "FLAC stream is too damaged: ${concealedSamples + samples} samples concealed " +
                    "but only $realSamples decoded"
            )
        }
        concealedSamples += samples
        concealed += decodedSamples until decodedSamples + samples
        out.writeSilence(samples)
        decodedSamples += samples
    }

    /** End of the data: pads a lost final frame, applies the damage limits, completes the last chunk. */
    private fun finish() {
        if (framesDecoded == 0) {
            throw FlacFormatException("No decodable FLAC frames found")
        }
        val missing = FlacDecoder.lostFinalFrame(
            info.totalSamples, decodedSamples, largestBlockSize, base + limit - unexplainedFrom,
        )
        // Only if the result stays within the damage limits: padding must never make a
        // decodable file fail.
        if (missing > 0 && (concealedSamples + missing) * 2 <= decodedSamples + missing) {
            logger.debug { "FLAC final frame lost to damage: padding $missing samples" }
            conceal(missing)
        }
        if (concealedSamples * 2 > decodedSamples) {
            throw FlacFormatException(
                "FLAC stream is too damaged: $concealedSamples of $decodedSamples samples could not be decoded"
            )
        }
        if (concealed.isNotEmpty()) {
            logger.warn {
                "FLAC decode replaced ${concealed.size} damaged frame(s) or gap(s) with silence " +
                    "($concealedSamples samples), first at ${concealed.take(3).joinToString()}"
            }
        }
        val streamInfoMismatch = info.totalSamples.takeIf { it > 0 && it != decodedSamples }
        if (streamInfoMismatch != null) {
            logger.warn { "FLAC STREAMINFO says $streamInfoMismatch samples, decoded $decodedSamples" }
        }
        if (lostSyncBytes > 0) {
            logger.debug { "FLAC decode skipped $lostSyncBytes byte(s) outside frames" }
        }
        logger.debug {
            "Decoded FLAC: $framesDecoded frames, $decodedSamples samples, " +
                "${info.sampleRate}Hz ch=${info.channels} bps=${info.bitsPerSample}->$bitsPerSample"
        }
        out.finish()
    }

    // --- Window -----------------------------------------------------------------

    /** Moves [pos] to the next frame sync, counting skipped bytes. False if there is none. */
    private fun skipToNextSync(): Boolean {
        var i = pos + 1
        while (true) {
            while (i + 1 < limit) {
                if (FlacDecoder.isFrameSync(buf, i)) {
                    lostSyncBytes += i - pos
                    pos = i
                    return true
                }
                i++
            }
            // Byte i may still start a sync: keep it, drop what lies before.
            lostSyncBytes += i - pos
            pos = i
            if (!fetchMore()) {
                lostSyncBytes += limit - pos
                pos = limit
                return false
            }
            i = pos
        }
    }

    /** Makes at least [n] bytes from [pos] available; false if the data ends first. */
    private fun ensure(n: Int): Boolean {
        while (limit - pos < n) {
            if (!fetchMore()) return false
        }
        return true
    }

    /**
     * Reads more input into the window: drops the bytes before [pos], grows the window if it is
     * full, then fills it. False if nothing could be added (end of data, or a full window of
     * [MAX_FRAME_BYTES]).
     */
    private fun fetchMore(): Boolean {
        val src = source ?: return false
        if (eof) return false
        if (pos > 0) {
            buf.copyInto(buf, 0, pos, limit)
            base += pos
            limit -= pos
            pos = 0
        }
        if (limit == buf.size) {
            if (buf.size >= MAX_FRAME_BYTES) return false
            buf = buf.copyOf(minOf(buf.size * 2, MAX_FRAME_BYTES))
        }
        val before = limit
        while (limit < buf.size) {
            val n = src.readAtMostTo(buf, limit, buf.size)
            if (n < 0) {
                eof = true
                break
            }
            limit += n
        }
        return limit > before
    }

    /** Whether any input follows window offset [end]. */
    private fun hasDataAfter(end: Int): Boolean {
        if (end < limit) return true
        if (eof) return false
        if (source!!.exhausted()) eof = true
        return !eof
    }

    companion object {
        /** Longest frame decoded (see the class description); the most a [Source] window grows to. */
        const val MAX_FRAME_BYTES = 4 shl 20

        /** Read budget of failed frame decodes before any input is passed; see [failedReadAllowance]. */
        const val FAILED_READ_ALLOWANCE = 4L shl 20

        /** Read budget of failed frame decodes per input byte passed; see [failedReadAllowance]. */
        const val FAILED_READ_PER_BYTE = 4L

        /** Smallest initial window over a [Source]. */
        const val MIN_WINDOW_BYTES = 128 shl 10

        /** Decodes the frames of a whole in-memory file, in place (no copy of [bytes]). */
        fun of(
            bytes: ByteArray,
            header: FlacStreamHeader = parseFlacStreamHeader(bytes),
            chunkBytes: Int = FlacDecoder.DEFAULT_CHUNK_BYTES,
        ): FlacStreamDecoder =
            FlacStreamDecoder(header, bytes, header.firstFrameOffset, bytes.size, 0L, null, chunkBytes)

        /**
         * Returns a decoder for the frames that follow [header], which [readFlacStreamHeader] read
         * from [source]. [windowBytes] overrides the initial window size (tests).
         */
        fun open(source: Source, header: FlacStreamHeader, chunkBytes: Int, windowBytes: Int = 0): FlacStreamDecoder {
            val size = if (windowBytes > 0) {
                windowBytes.coerceIn(MAX_FRAME_HEADER_BYTES, MAX_FRAME_BYTES)
            } else {
                (header.streamInfo.maxFrameSize.toLong() * 2)
                    .coerceIn(MIN_WINDOW_BYTES.toLong(), MAX_FRAME_BYTES.toLong()).toInt()
            }
            return FlacStreamDecoder(header, ByteArray(size), 0, 0, header.firstFrameOffset.toLong(), source, chunkBytes)
        }
    }
}
