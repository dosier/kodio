package space.kodio.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import space.kodio.core.io.encodeToByteArray
import space.kodio.core.security.AudioPermissionManager
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import javax.sound.sampled.DataLine
import javax.sound.sampled.TargetDataLine
import javax.sound.sampled.AudioSystem as JavaSoundAudioSystem

/**
 * JVM implementation for [AudioRecordingSystem].
 *
 * Follows the backend the JVM [SystemAudioSystem] picked: native CoreAudio on macOS,
 * JavaSound otherwise.
 */
actual val SystemAudioRecordingSystem: AudioRecordingSystem =
    if (SystemAudioSystem === NativeMacosAudioSystem) NativeMacosAudioRecordingSystem else JvmAudioRecordingSystem

/**
 * Pure JVM implementation for [AudioRecordingSystem] using javax.sound.sampled (JavaSound API).
 *
 * @see JvmAudioRecordingSession for recording session implementation.
 */
internal object JvmAudioRecordingSystem : SystemAudioRecordingSystemImpl() {

    override val permissionManager: AudioPermissionManager
        get() = JvmAudioPermissionManager

    /**
     * Lists available audio input devices (microphones).
     * It iterates through all system mixers and checks for TargetDataLine support.
     */
    override suspend fun listInputDevices(): List<AudioDevice.Input> = withContext(Dispatchers.IO) {
        JavaSoundAudioSystem.getMixerInfo()
            .map { JavaSoundAudioSystem.getMixer(it) }
            .filter { it.isLineSupported(DataLine.Info(TargetDataLine::class.java, null)) }
            .map { mixer ->
                // For simplicity, we treat each mixer as one device.
                // A more complex implementation could inspect individual lines.
                val mixerInfo = mixer.mixerInfo
                val supportedFormats = mixer.targetLineInfo.toCommonAudioFormats()
                AudioDevice.Input(
                    id = mixerInfo.name, // Using mixer name as a unique ID
                    name = mixerInfo.description,
                    formatSupport = toAudioFormatSupport(supportedFormats)
                )
            }
    }

    override suspend fun createRecordingSession(
        requestedDevice: AudioDevice.Input?,
        requestedFormat: AudioFormat?,
    ): AudioRecordingSession =
        JvmAudioRecordingSession(
            requestedDevice ?: listInputDevices().first(),
            requestedFormat ?: DefaultJvmRecordingAudioFormat,
        )
}

/**
 * Native macOS implementation for [AudioRecordingSystem] using Panama FFI to call
 * Kotlin/Native code that wraps CoreAudio.
 */
internal object NativeMacosAudioRecordingSystem : SystemAudioRecordingSystemImpl() {

    override val permissionManager: AudioPermissionManager
        get() = JvmAudioPermissionManager

    override suspend fun listInputDevices(): List<AudioDevice.Input> {
        check(NativeMacosAudioSystem.isAvailable) { "Native macOS audio library not available" }
        return NativeMacosAudioSystem.listAudioDevice<AudioDevice.Input>(NativeMacosLib.macos_list_input_devices)
    }

    override suspend fun createRecordingSession(
        requestedDevice: AudioDevice.Input?,
        requestedFormat: AudioFormat?,
    ): AudioRecordingSession {
        check(NativeMacosAudioSystem.isAvailable) { "Native macOS audio library not available" }
        return Arena.ofShared().use { arena ->
            val sessionSeq = when {
                requestedDevice != null && requestedFormat != null -> {
                    val deviceData = requestedDevice.encodeToByteArray()
                    val deviceDataSeq = arena.allocate(deviceData.size.toLong())
                    NativeMacosAudioSystem.sessionSeqWrite(deviceDataSeq, deviceData)
                    val formatData = requestedFormat.encodeToByteArray()
                    val formatDataSeq = arena.allocate(formatData.size.toLong())
                    NativeMacosAudioSystem.sessionSeqWrite(formatDataSeq, formatData)
                    NativeMacosLib.macos_create_recording_session_with_device_and_format
                        .invokeExact(deviceData.size, deviceDataSeq, formatData.size, formatDataSeq) as MemorySegment
                }
                requestedDevice != null -> {
                    val deviceData = requestedDevice.encodeToByteArray()
                    val deviceDataSeq = arena.allocate(deviceData.size.toLong())
                    NativeMacosAudioSystem.sessionSeqWrite(deviceDataSeq, deviceData)
                    NativeMacosLib.macos_create_recording_session_with_device
                        .invokeExact(deviceData.size, deviceDataSeq) as MemorySegment
                }
                requestedFormat != null -> {
                    val formatData = requestedFormat.encodeToByteArray()
                    val formatDataSeq = arena.allocate(formatData.size.toLong())
                    NativeMacosAudioSystem.sessionSeqWrite(formatDataSeq, formatData)
                    NativeMacosLib.macos_create_recording_session_with_format
                        .invokeExact(formatData.size, formatDataSeq) as MemorySegment
                }
                else -> {
                    NativeMacosLib.macos_create_recording_session_with_default_device
                        .invokeExact() as MemorySegment
                }
            }
            NativeMacosAudioRecordingSession(
                nativeMemSeq = sessionSeq,
                initialFormat = requestedFormat ?: DefaultJvmRecordingAudioFormat,
            )
        }
    }
}

private fun toAudioFormatSupport(supportedFormats: List<AudioFormat>): AudioFormatSupport = when {
    supportedFormats.isNotEmpty() -> {
        AudioFormatSupport.Known(
            supportedFormats = supportedFormats,
            defaultFormat = supportedFormats.first()
        )
    }
    else ->
        AudioFormatSupport.Unknown
}
