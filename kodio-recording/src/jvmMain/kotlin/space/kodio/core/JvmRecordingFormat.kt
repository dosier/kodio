package space.kodio.core

/** Platform default recording format on the JVM: 44.1 kHz, mono, signed 16-bit little-endian PCM. */
internal val DefaultJvmRecordingAudioFormat = AudioFormat(
    sampleRate = 44100,
    channels = Channels.Mono,
    encoding = SampleEncoding.PcmInt(
        bitDepth = IntBitDepth.Sixteen,
        endianness = Endianness.Little,
        layout = SampleLayout.Interleaved,
        signed = true,
        packed = true
    )
)
