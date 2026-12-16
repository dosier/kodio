package space.kodio.core

import kotlinx.cinterop.ExperimentalForeignApi
import space.kodio.core.MacosAudioQueueProperty.CurrentDevice
import space.kodio.core.transport.AudioSink
import space.kodio.core.transport.TransportController
import space.kodio.core.util.namedLogger
import kotlin.time.Duration

private val logger = namedLogger("PlaybackSession")

/**
 * macOS AudioQueue playback fed by [PlaybackBuffer] transport.
 *
 * Seek uses seek-quiesce + [AudioQueueStop]`(true)` (not channel-closing
 * [MacosAudioQueue.markNotRunning], and not [AudioQueueFlush] which is EOS drain).
 */
@ExperimentalForeignApi
class MacosAudioPlaybackSession(
    private val requestedDevice: AudioDevice.Output? = null,
    private val bufferDurationSec: Double = 0.05,
    private val bufferCount: Int = 5
) : BaseAudioPlaybackSession() {

    /**
     * The open output queue, `null` once disposed. A disposed queue must never be
     * touched again: its callback state and format are freed (a second dispose
     * double-frees them and corrupts the heap).
     */
    @kotlin.concurrent.Volatile
    private var audioQueue: MacosAudioQueue.Writable? = null
    private var outputFormat: AudioFormat? = null
    private var queueStarted: Boolean = false

    override fun useTransportPlayback(): Boolean = true

    override suspend fun preparePlayback(format: AudioFormat): AudioFormat {
        logger.debug { "preparePlayback called with format: $format" }

        audioQueue?.let {
            audioQueue = null
            it.dispose(inImmediate = true)
            queueStarted = false
        }

        val playbackFormat = toDevicePlaybackFormat(format)
        outputFormat = playbackFormat
        logger.info {
            "preparePlayback deviceFormat=$playbackFormat " +
                "bpf=${playbackFormat.bytesPerFrame} from source=$format"
        }

        val queue = MacosAudioQueue.createOutput(
            format = playbackFormat,
            bufferCount = bufferCount,
            bufferDurationSec = bufferDurationSec
        )
        audioQueue = queue

        if (requestedDevice != null) {
            queue.setPropertyValue(CurrentDevice, requestedDevice.id)
        }

        // Return the queue format so Base convertAudio matches what AudioQueue expects.
        // Prefer keeping mono/24-bit/float as-is — forced mono→stereo used the slow
        // BigDecimal path and caused realtime underruns (audible distortion).
        return playbackFormat
    }

    private fun isDeviceFriendly(format: AudioFormat): Boolean {
        val enc = format.encoding
        if (enc is SampleEncoding.PcmFloat) {
            return enc.layout == SampleLayout.Interleaved &&
                (enc.precision == FloatPrecision.F32 || enc.precision == FloatPrecision.F64)
        }
        if (enc is SampleEncoding.PcmInt) {
            return enc.signed &&
                enc.packed &&
                enc.endianness == Endianness.Little &&
                enc.layout == SampleLayout.Interleaved &&
                (enc.bitDepth == IntBitDepth.Sixteen ||
                    enc.bitDepth == IntBitDepth.TwentyFour ||
                    enc.bitDepth == IntBitDepth.ThirtyTwo)
        }
        return false
    }

    private fun toDevicePlaybackFormat(format: AudioFormat): AudioFormat {
        if (isDeviceFriendly(format)) return format
        // Fallback: interleaved float32 at the same rate/channel count.
        return AudioFormat(
            sampleRate = format.sampleRate,
            channels = format.channels,
            encoding = SampleEncoding.PcmFloat(FloatPrecision.F32, SampleLayout.Interleaved)
        )
    }

    override fun createAudioSink(format: AudioFormat): AudioSink = AudioQueueSink()

    @Deprecated("Transport playback", level = DeprecationLevel.HIDDEN)
    override suspend fun playBlocking(audioFlow: AudioFlow) {
        error("MacosAudioPlaybackSession uses transport playback")
    }

    override fun deviceQueuedFrames(): Long {
        val queue = audioQueue ?: return 0L
        val bpf = (outputFormat?.bytesPerFrame ?: 1).coerceAtLeast(1)
        return queue.inFlightBytes / bpf
    }

    override fun readDeviceMediaPosition(
        mediaBase: Duration,
        transport: TransportController,
    ): Duration = transport.buffer.format.durationOfByteOffset(transport.readCursor)

    override fun onTransportPaused() {
        audioQueue?.let { runCatching { it.pause() } }
    }

    override fun onTransportResumed() {
        audioQueue?.let {
            runCatching { it.start() }
            queueStarted = true
        }
    }

    override fun onTransportStopped() {
        // Called by stop() and load() whether or not a queue is open (and again by
        // release() after stop()): dispose each queue once.
        val queue = audioQueue ?: return
        audioQueue = null
        runCatching { queue.stop(inImmediate = true) }
        runCatching { queue.dispose(inImmediate = true) }
        queueStarted = false
    }

    override suspend fun ensureDeviceReadyForTransport(format: AudioFormat): AudioFormat {
        if (audioQueue != null) return outputFormat ?: format
        return preparePlayback(format)
    }

    override fun onPause() = onTransportPaused()
    override fun onResume() = onTransportResumed()
    override fun onStop() = onTransportStopped()

    private inner class AudioQueueSink : AudioSink {
        override fun write(
            data: ByteArray,
            offset: Int,
            length: Int,
            seekEpoch: Long,
            mediaByteOffset: Long,
        ) {
            val queue = audioQueue ?: return
            if (length <= 0) return
            // Must block for AudioQueue buffer availability. Transport advances the
            // soft cursor by [length] after write returns; non-blocking primes that
            // only fill the free pool skip the rest of the PCM (first-note-only bug).
            var written = 0
            while (written < length) {
                val transport = currentTransport()
                if (transport != null && transport.seekEpoch != seekEpoch) return

                val n = queue.enqueueBlocking(data, offset + written, length - written)
                if (n <= 0) return
                written += n
                if (!queueStarted) {
                    runCatching {
                        queue.start()
                        queueStarted = true
                        logger.debug { "AudioQueueSink started after first enqueue ($written bytes)" }
                    }.onFailure {
                        logger.error(it) { "AudioQueueStart failed: ${it.message}" }
                        throw it
                    }
                }
            }
            logger.trace {
                "AudioQueueSink.write enqueued=$written mediaOffset=$mediaByteOffset epoch=$seekEpoch"
            }
        }

        override fun flush(seekEpoch: Long) {
            val queue = audioQueue ?: return
            // Seek discard: quiesce + Stop(true); keep pool channels open.
            runCatching { queue.seekDiscardImmediate() }
            queueStarted = false
            logger.debug { "AudioQueueSink.flush epoch=$seekEpoch via seekDiscardImmediate" }
            if (state.value is AudioPlaybackSession.State.Playing) {
                runCatching {
                    queue.start()
                    queueStarted = true
                }
            }
        }
    }
}
