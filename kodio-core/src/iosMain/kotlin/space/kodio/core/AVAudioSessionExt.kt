package space.kodio.core

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryOptionMixWithOthers
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.outputNumberOfChannels
import platform.AVFAudio.sampleRate
import platform.AVFAudio.setActive
import space.kodio.core.util.namedLogger

private val log = namedLogger("AVAudioSessionExt")

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal fun AVAudioSession.configureCategoryPlayback() {
    log.info { "configureCategoryPlayback(): options=mixWithOthers" }
    runErrorCatching { errorPtr ->
        setCategory(
            category = AVAudioSessionCategoryPlayback,
            withOptions = AVAudioSessionCategoryOptionMixWithOthers,
            error = errorPtr
        )
    }.onFailure {
        log.error(it) { "Failed to set playback category: ${it.message}" }
        throw AVAudioSessionException.FailedToSetCategory(it.message ?: "Unknown error")
    }
    log.info { "Playback category set, resulting category=${category}" }
}

@InternalKodioApi
@kotlin.native.HiddenFromObjC
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
fun AVAudioSession.activate() {
    log.info { "activate()" }
    runErrorCatching { errorPtr ->
        setActive(true, error = errorPtr)
    }.onFailure {
        log.error(it) { "Failed to activate session: ${it.message}" }
        throw AVAudioSessionException.FailedToActivate(it.message ?: "Unknown error")
    }
    log.info {
        "Session activated: sampleRate=$sampleRate, " +
            "outputChannels=$outputNumberOfChannels"
    }
}
