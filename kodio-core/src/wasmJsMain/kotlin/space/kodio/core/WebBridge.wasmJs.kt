@file:OptIn(ExperimentalWasmJsInterop::class)

package space.kodio.core

import kotlin.js.ExperimentalWasmJsInterop
import js.buffer.ArrayBuffer
import js.typedarrays.Float32Array
import web.audio.AudioContextLatencyCategory
import web.audio.AudioContextOptions

actual fun createAudioContextOptions(latencyHint: AudioContextLatencyCategory, sampleRate: Int): AudioContextOptions {
    js("return { latencyHint, sampleRate };")
}

internal actual fun FloatArray.toJsFloat32Array(): Float32Array<ArrayBuffer> {
    val out = newJsFloat32Array(size)
    for (i in 0 until size) {
        out[i] = this[i].toDouble().toJsNumber()
    }
    return out
}

@Suppress("unused")
private fun newJsFloat32Array(length: Int): Float32Array<ArrayBuffer> =
    js("new Float32Array(length)")
