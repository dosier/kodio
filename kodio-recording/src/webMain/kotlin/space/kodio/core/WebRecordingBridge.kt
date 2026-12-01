@file:OptIn(ExperimentalWasmJsInterop::class)

package space.kodio.core

import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import js.buffer.ArrayBufferLike
import js.typedarrays.Float32Array
import web.audio.AudioWorkletNode
import web.audio.BaseAudioContext
import web.mediastreams.MediaStreamConstraints
import web.mediastreams.MediaTrackConstraints
import web.permissions.PermissionDescriptor

expect val microphonePermissionDescriptor: PermissionDescriptor

expect fun createCodeBlobUrl(code: String): String
expect fun <B : ArrayBufferLike> Float32Array<B>.encodeAs16BitPcmByteArray(): ByteArray

expect fun createMediaStreamConstraints(audio: MediaTrackConstraints): MediaStreamConstraints

/**
 * Builds [MediaTrackConstraints] for [web.mediadevices.getUserMedia].
 *
 * When [deviceId] is non-null/non-blank it is applied as `{ exact: deviceId }` so
 * Chrome 130+ honours app-driven mic switching (plain/`ideal` deviceId is ignored
 * in favor of the browser's preferred device). [sampleRate] and [channelCount] are
 * soft `ideal` hints. `sampleSize` is intentionally omitted — MediaStreamTrack bit
 * depth is unrelated to our post-worklet PCM encoding.
 *
 * [raw] turns off the browser's voice processing (echo
 * cancellation, noise suppression, auto gain); otherwise the browser defaults apply.
 */
expect fun createMediaTrackConstraints(
    deviceId: String?,
    sampleRate: Int?,
    channelCount: Int?,
    raw: Boolean = false,
): MediaTrackConstraints
expect fun createAudioWorkletNode(context: BaseAudioContext, name: String): AudioWorkletNode
internal expect fun createWorkletFlushMessage(): JsAny
