package space.kodio.core.transport

import space.kodio.core.AudioFormat
import space.kodio.core.PlaybackBufferConfig
import space.kodio.core.toSampleFrame
import kotlin.time.Duration

/**
 * Storage backend selected by the retention policy from the converted flow's
 * [space.kodio.core.AudioFlow.knownByteCount].
 */
internal sealed class PlaybackBufferMode {
    /**
     * Sliding window of [capacityBytes]. The buffer itself always accepts and may
     * evict the oldest prefix; [TransportController] decides whether ingest waits
     * for the reader first (on-demand content) or evicts (live content).
     */
    data class Ring(val capacityBytes: Long) : PlaybackBufferMode()

    /** Grows toward EOS; [reserveBytes] is a hint (may grow past an under-estimate). */
    data class Growable(val reserveBytes: Long) : PlaybackBufferMode()
}

/**
 * Normative retention decision (plan Phase 0):
 *
 * - `knownByteCount <= maxBytes` → growable
 * - over the cap, or of unknown length → ring. Whether ingest waits for the reader
 *   depends on the flow ([space.kodio.core.AudioFlow.isOnDemand]):
 *   - on demand (a recording or a file) → ingest suspends until playback frees
 *     space, so every byte plays from offset 0 (limited seek-back; no full-file
 *     materialize)
 *   - live → ingest never waits and evicts the oldest audio (a live source must
 *     not be slowed down)
 */
internal fun resolvePlaybackBufferMode(
    knownByteCount: Long?,
    format: AudioFormat,
    config: PlaybackBufferConfig,
): PlaybackBufferMode =
    if (knownByteCount != null && knownByteCount <= config.maxBytes) {
        PlaybackBufferMode.Growable(reserveBytes = knownByteCount.coerceAtLeast(0L))
    } else {
        PlaybackBufferMode.Ring(ringCapacityBytes(format, config))
    }

internal fun ringCapacityBytes(format: AudioFormat, config: PlaybackBufferConfig): Long {
    val bpf = format.bytesPerFrame.toLong().coerceAtLeast(1L)
    val fromDuration = format.bytesForDuration(config.maxDuration)
    val raw = minOf(config.maxBytes, fromDuration).coerceAtLeast(bpf)
    // Keep capacity frame-aligned so wrap boundaries stay on frame edges.
    return (raw / bpf) * bpf
}

internal fun AudioFormat.bytesForDuration(duration: Duration): Long {
    val bpf = bytesPerFrame.toLong()
    if (bpf <= 0L || sampleRate <= 0 || duration.isNegative() || duration == Duration.ZERO) {
        return 0L
    }
    if (duration.isInfinite()) return Long.MAX_VALUE
    val frames = duration.toSampleFrame(sampleRate)
    if (frames == Long.MAX_VALUE) return Long.MAX_VALUE
    val product = frames * bpf
    return if (product / bpf != frames) Long.MAX_VALUE else product
}
