package space.kodio.core

import android.media.AudioFormat as AndroidAudioFormat

internal fun Channels.toAndroidChannelInMask(): Int = when (this) {
    Channels.Mono   -> AndroidAudioFormat.CHANNEL_IN_MONO
    Channels.Stereo -> AndroidAudioFormat.CHANNEL_IN_STEREO
}

internal fun AudioFormat.toAndroidInputAudioFormat(): AndroidAudioFormat {
    val enc = toAndroidEncoding()
    ensureAndroidInterleaved(this)

    return AndroidAudioFormat.Builder()
        .setEncoding(enc)
        .setSampleRate(sampleRate)
        .setChannelMask(channels.toAndroidChannelInMask())
        .build()
}

private fun ensureAndroidInterleaved(fmt: AudioFormat) {
    val interleaved = when (val e = fmt.encoding) {
        is SampleEncoding.PcmInt   -> e.layout == SampleLayout.Interleaved
        is SampleEncoding.PcmFloat -> e.layout == SampleLayout.Interleaved
    }
    require(interleaved) { "Android AudioTrack/AudioRecord require interleaved PCM frames." }
}
