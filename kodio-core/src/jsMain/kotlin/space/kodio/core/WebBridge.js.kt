package space.kodio.core

import js.buffer.ArrayBuffer
import js.typedarrays.Float32Array
import web.audio.AudioContextLatencyCategory
import web.audio.AudioContextOptions

actual fun createAudioContextOptions(latencyHint: AudioContextLatencyCategory, sampleRate: Int): AudioContextOptions =
    AudioContextOptions(latencyHint = latencyHint, sampleRate = sampleRate.toFloat())

internal actual fun FloatArray.toJsFloat32Array(): Float32Array<ArrayBuffer> {
    val out = Float32Array<ArrayBuffer>(size)
    for (i in 0 until size) {
        out[i] = this[i]
    }
    return out
}
