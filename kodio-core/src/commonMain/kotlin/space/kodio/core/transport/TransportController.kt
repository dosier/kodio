@file:OptIn(ExperimentalAtomicApi::class)

package space.kodio.core.transport

import kotlinx.coroutines.channels.Channel
import space.kodio.core.PlaybackBufferConfig
import space.kodio.core.SeekResult
import space.kodio.core.pcmSeekByteOffset
import space.kodio.core.util.namedLogger
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.time.Duration

private val logger = namedLogger("TransportController")

/**
 * Owns the transport read cursor, [seekEpoch], pending-cursor wait, and
 * underrun/eviction rules. Feeds an [AudioSink] from a [PlaybackBuffer].
 *
 * Seek is reject-only in v1 ([SeekResult.Applied] / [SeekResult.Unsupported]);
 * a future clamped result type is intentionally not used here. Known-finite
 * content may seek ahead of ingest (pending cursor); live/unbounded content
 * may not.
 *
 * ## Ingest backpressure
 *
 * On-demand content ([space.kodio.core.AudioFlow.isOnDemand]: a recording or a file)
 * that does not fit the growable cap, or whose length is unknown, gets a
 * [PlaybackBufferMode.Ring]. Ingest must then use [appendAwaitingSpace], which
 * never writes past `readCursor + capacity - rewindReserve` and suspends until
 * [feed] (or a forward seek) frees space. The ring therefore never evicts audio
 * that has not played yet: playback starts at offset 0 and every byte reaches
 * the sink. The last `rewindReserve` bytes (half the ring) are kept behind the
 * cursor so short backward seeks still work during playback; the other half is
 * look-ahead.
 * Live content keeps evict-oldest: ingest never waits, and a reader that falls
 * behind is clamped forward.
 *
 * Seek on a backpressured ring:
 * - inside [PlaybackBuffer.bufferedRange] (about half a ring back, half ahead
 *   during steady playback): applied.
 * - ahead of [PlaybackBuffer.writePosition] (up to the expected end): applied as
 *   a pending cursor. Ingest may now run up to `target + capacity - rewindReserve`,
 *   so it keeps decoding; the audio it writes before the target ages out of the ring.
 *   Without a known length there is no expected end: [SeekResult.Unsupported].
 * - behind the ring start (already evicted): [SeekResult.Unsupported]. The cursor
 *   does not move. Re-reading the source is the session's job, not this class's.
 *
 * [seekEpoch] is independent of session-level `playEpoch` (BaseAudioPlaybackSession):
 * bumping seek abandons in-flight device writes without cancelling an in-flight
 * play() handshake. Platform AudioQueue seek must NOT reuse channel-closing
 * teardown from stop/dispose; that is a later platform-glue concern. This
 * controller only moves the soft cursor and stamps epochs.
 */
internal class TransportController(
    val buffer: PlaybackBuffer,
    private val sink: AudioSink,
    private val config: PlaybackBufferConfig = PlaybackBufferConfig(),
    /**
     * Converted-flow size hint. Non-null enables pending-cursor seeks past
     * [PlaybackBuffer.writePosition] up to the expected total.
     */
    private val knownByteCount: Long?,
    /** Whether ingest may be left waiting for the reader; see [space.kodio.core.AudioFlow.isOnDemand]. */
    isOnDemand: Boolean = knownByteCount != null,
) {
    private val readCursorAtomic = AtomicLong(0L)
    private val seekEpochAtomic = AtomicLong(0L)
    private val underrunCountAtomic = AtomicLong(0L)
    private val ingestCompleteAtomic = AtomicBoolean(false)
    private val finishedAtomic = AtomicBoolean(false)
    private val ingestFailureRef = AtomicReference<Throwable?>(null)

    /** Ring capacity when ingest must wait for the reader; `null` = never wait. */
    private val backpressureCapacity: Long? =
        (buffer.mode as? PlaybackBufferMode.Ring)?.capacityBytes?.takeIf { isOnDemand }

    /**
     * Bytes ingest leaves behind the read cursor on a backpressured ring (half the
     * capacity, frame-aligned), so a short rewind stays inside the buffer.
     */
    private val rewindReserve: Long =
        backpressureCapacity?.let { cap ->
            val bpf = buffer.format.bytesPerFrame.coerceAtLeast(1).toLong()
            (cap / 2 / bpf) * bpf
        } ?: 0L

    /**
     * Guards the "how far may ingest write" decision against a concurrent backward
     * seek. Without it a seek could pass its range check, then lose its target to a
     * write that was sized against the old (later) cursor.
     */
    private val spaceLock = SpinLock()

    /** End of the region ingest has been allowed to write (guarded by [spaceLock]). */
    private var reservedWriteEnd: Long = 0L

    /** Conflated wake-up for [appendAwaitingSpace]; sent whenever space may have grown. */
    private val spaceFreed = Channel<Unit>(Channel.CONFLATED)

    private val feedScratch: ByteArray =
        ByteArray(
            buffer.format.bytesForDuration(config.devicePrimeDuration)
                .coerceIn(256L, 64L * 1024L)
                .toInt()
                .coerceAtLeast(buffer.format.bytesPerFrame.coerceAtLeast(1)),
        )

    val readCursor: Long
        get() = readCursorAtomic.load()

    val seekEpoch: Long
        get() = seekEpochAtomic.load()

    val underrunCount: Long
        get() = underrunCountAtomic.load()

    val isFinished: Boolean
        get() = finishedAtomic.load()

    val isIngestComplete: Boolean
        get() = ingestCompleteAtomic.load()

    val isKnownFinite: Boolean
        get() = knownByteCount != null

    /**
     * Non-null when ingest ended with an error. The buffer then holds only the
     * PCM decoded before the failure; [feed] plays it out and reports EOS so the
     * session can surface the error instead of waiting for data that never comes.
     */
    val ingestFailure: Throwable?
        get() = ingestFailureRef.load()

    /** `true` when [appendAwaitingSpace] can suspend (on-demand content in a ring). */
    val hasBackpressure: Boolean
        get() = backpressureCapacity != null

    /**
     * Append converted PCM without waiting. On a ring this may evict audio the
     * reader has not played (the cursor is then clamped forward). Ingest of a
     * whole flow should use [appendAwaitingSpace]. Does not move the read cursor.
     */
    fun append(chunk: ByteArray) {
        buffer.append(chunk)
        clampCursorIfEvicted()
    }

    /**
     * Ingest path. Appends [chunk], suspending while a backpressured ring has no
     * room ahead of the read cursor (see the class KDoc). Without backpressure
     * this is [append]. Cancellable while suspended; a partially written chunk
     * stays written.
     */
    suspend fun appendAwaitingSpace(chunk: ByteArray) {
        val capacity = backpressureCapacity ?: run {
            append(chunk)
            return
        }
        var src = 0
        while (src < chunk.size) {
            val n = reserveWriteSpace(chunk.size - src, capacity)
            if (n == 0) {
                spaceFreed.receive()
                continue
            }
            buffer.append(chunk, src, n)
            src += n
        }
    }

    private fun reserveWriteSpace(wanted: Int, capacity: Long): Int =
        spaceLock.withLock {
            val writePos = buffer.writePosition
            val free = readCursorAtomic.load() + capacity - rewindReserve - writePos
            val n = free.coerceIn(0L, wanted.toLong()).toInt()
            if (n > 0) reservedWriteEnd = writePos + n
            n
        }

    private fun signalSpaceFreed() {
        if (backpressureCapacity != null) spaceFreed.trySend(Unit)
    }

    fun markIngestComplete() {
        ingestCompleteAtomic.store(true)
        val wp = buffer.writePosition
        val cursor = readCursorAtomic.load()
        if (cursor > wp) {
            // Pending seek past actual EOS: clamp to final byte offset.
            logger.debug { "pending cursor $cursor clamped to EOS writePosition=$wp" }
            readCursorAtomic.store(wp)
        }
        maybeFinish()
    }

    /**
     * Ingest stopped with [cause] (e.g. a decode error mid-stream). Treated as a
     * truncated end of stream: retained PCM still plays, then [feed] returns `-1`.
     */
    fun markIngestFailed(cause: Throwable) {
        ingestFailureRef.store(cause)
        markIngestComplete()
    }

    /**
     * Move the software read cursor. Non-suspending; device flush is requested
     * synchronously via [AudioSink.flush]. [SeekResult.Applied] means the cursor
     * was accepted, not that audible playback has restarted.
     */
    fun seekTo(position: Duration): SeekResult {
        val format = buffer.format
        val bpf = format.bytesPerFrame
        if (bpf <= 0 || format.sampleRate <= 0) return SeekResult.Unsupported

        val target = frameAlignedByteOffset(position, format, knownByteCount)
        if (target < 0L) return SeekResult.Unsupported

        // Decide and move the cursor atomically w.r.t. ingest's space reservation;
        // epoch bump + device flush happen outside the (spin) lock.
        val result = spaceLock.withLock { decideSeek(position, target, bpf) }
        if (result.isApplied) {
            val epoch = seekEpochAtomic.addAndFetch(1L)
            finishedAtomic.store(false)
            sink.flush(epoch)
            signalSpaceFreed()
            logger.debug { "seek applied cursor=$target epoch=$epoch" }
        }
        return result
    }

    /**
     * Called under [spaceLock]. Stores the cursor when the seek is accepted;
     * [seekTo] then bumps the epoch and flushes.
     */
    private fun decideSeek(position: Duration, target: Long, bpf: Int): SeekResult {
        val range = buffer.bufferedRange
        val writePos = buffer.writePosition
        // On a backpressured ring, ingest may be mid-copy up to reservedWriteEnd,
        // overwriting everything below `reservedWriteEnd - capacity`.
        val overwriteFloor = backpressureCapacity?.let { reservedWriteEnd - it } ?: Long.MIN_VALUE

        // Evicted history / before retained window.
        if ((writePos > 0L && target < range.first) || target < overwriteFloor) {
            logger.debug {
                "seekTo($position) -> Unsupported (evicted target=$target range=$range " +
                    "overwriteFloor=$overwriteFloor)"
            }
            return SeekResult.Unsupported
        }
        if (writePos == 0L && target > 0L && knownByteCount == null) {
            logger.debug { "seekTo($position) -> Unsupported (empty live buffer)" }
            return SeekResult.Unsupported
        }

        when {
            target < writePos || target == 0L -> {
                // Inside retained data, or the start (also before any ingest).
                readCursorAtomic.store(target)
                return SeekResult.Applied
            }
            knownByteCount != null -> {
                val expectedEnd = frameAlignDown(knownByteCount, bpf)
                if (target <= expectedEnd) {
                    // Pending cursor: wait for ingest (same path as underrun).
                    readCursorAtomic.store(target)
                    logger.debug {
                        "seekTo($position) -> Applied pending cursor=$target writePos=$writePos"
                    }
                    return SeekResult.Applied
                }
                logger.debug {
                    "seekTo($position) -> Unsupported (past expected end target=$target end=$expectedEnd)"
                }
                return SeekResult.Unsupported
            }
            else -> {
                // Live/unbounded: no wait-for-future-data past the trailing edge.
                logger.debug { "seekTo($position) -> Unsupported (live past writePos=$writePos)" }
                return SeekResult.Unsupported
            }
        }
    }

    /**
     * Pull up to [maxBytes] from the read cursor into the sink.
     * Returns bytes written to the sink, `0` on underrun/pending wait, or `-1` at EOS.
     */
    fun feed(maxBytes: Int = feedScratch.size): Int {
        if (finishedAtomic.load()) return -1
        clampCursorIfEvicted()

        val epoch = seekEpochAtomic.load()
        val cursor = readCursorAtomic.load()
        // Read before writePosition: ingest completes after its last append. The other way
        // round, a last chunk that arrives in between would be taken for the end and dropped.
        val ingestComplete = ingestCompleteAtomic.load()
        val writePos = buffer.writePosition

        if (cursor >= writePos) {
            if (ingestComplete) {
                finishedAtomic.store(true)
                return -1
            }
            underrunCountAtomic.fetchAndIncrement()
            return 0
        }

        val bpf = buffer.format.bytesPerFrame.coerceAtLeast(1)
        var want = maxBytes.coerceAtMost(feedScratch.size)
        want -= want % bpf
        if (want <= 0) want = minOf(feedScratch.size, (writePos - cursor).toInt().coerceAtLeast(1))

        val n = buffer.read(cursor, feedScratch, 0, want)
        if (n <= 0) {
            underrunCountAtomic.fetchAndIncrement()
            return 0
        }

        // Abandon if a seek landed while we were copying. Check the cursor too: a seek
        // stores it before bumping the epoch, and on a backpressured ring the moved
        // cursor already lets ingest overwrite the region we just copied.
        if (seekEpochAtomic.load() != epoch || readCursorAtomic.load() != cursor) return 0

        sink.write(
            data = feedScratch,
            offset = 0,
            length = n,
            seekEpoch = epoch,
            mediaByteOffset = cursor,
        )

        // Advance only if the cursor is still ours (seek replaces it explicitly).
        if (seekEpochAtomic.load() != epoch) return 0
        if (!readCursorAtomic.compareAndSet(cursor, cursor + n.toLong())) return 0
        signalSpaceFreed()

        maybeFinish()
        logger.trace { "feed wrote=$n cursor=${cursor + n} epoch=$epoch" }
        return n
    }

    /**
     * Feed until [PlaybackBufferConfig.devicePrimeDuration] of PCM has been written
     * (or underrun/EOS). Returns total bytes primed.
     */
    fun prime(): Int {
        val target = buffer.format.bytesForDuration(config.devicePrimeDuration)
            .coerceAtLeast(buffer.format.bytesPerFrame.toLong())
        var total = 0
        while (total < target) {
            val n = feed()
            if (n <= 0) break
            total += n
        }
        return total
    }

    private fun clampCursorIfEvicted() {
        val range = buffer.bufferedRange
        if (range.isEmpty()) return
        // Called from both the ingest and the feed thread: only ever move the
        // cursor forward (CAS), or a stale read here would rewind it past audio
        // the feed thread already sent and replay it.
        while (true) {
            val cursor = readCursorAtomic.load()
            if (cursor >= range.first) return
            if (readCursorAtomic.compareAndSet(cursor, range.first)) {
                underrunCountAtomic.fetchAndIncrement()
                logger.debug {
                    "cursor clamped from $cursor to ${range.first} (ring eviction underrun)"
                }
                return
            }
        }
    }

    private fun maybeFinish() {
        if (!ingestCompleteAtomic.load()) return
        if (readCursorAtomic.load() >= buffer.writePosition) {
            finishedAtomic.store(true)
        }
    }

    private companion object {
        fun frameAlignedByteOffset(
            position: Duration,
            format: space.kodio.core.AudioFormat,
            knownByteCount: Long?,
        ): Long {
            val bpf = format.bytesPerFrame
            if (bpf <= 0) return 0L
            // Prefer Long path; when we have a known total use it as clamp ceiling.
            val ceiling = knownByteCount ?: Long.MAX_VALUE
            return pcmSeekByteOffset(position, format, ceiling)
        }

        fun frameAlignDown(bytes: Long, bytesPerFrame: Int): Long {
            if (bytesPerFrame <= 0) return bytes
            val bpf = bytesPerFrame.toLong()
            return (bytes / bpf) * bpf
        }
    }
}
