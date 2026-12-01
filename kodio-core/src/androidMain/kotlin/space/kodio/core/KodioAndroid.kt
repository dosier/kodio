package space.kodio.core

import android.app.Application
import android.content.Context

/**
 * Android-specific Kodio initialization: sets the application context that
 * playback (and recording, with `kodio-recording`) needs.
 *
 * ```kotlin
 * class App : Application() {
 *     override fun onCreate() {
 *         super.onCreate()
 *         Kodio.initialize(this)
 *     }
 * }
 * ```
 *
 * Apps that record call the `Activity` overload from `kodio-recording` instead,
 * which also wires up the microphone permission request.
 */
fun Kodio.initialize(context: Context) {
    AndroidAudioSystem.setApplicationContext(context.applicationContext)
}

/**
 * Initialize Kodio with an Application instance.
 *
 * Sets the application context only. For full initialization including
 * permission handling, use the `Activity` overload from `kodio-recording`.
 */
fun Kodio.initialize(application: Application) {
    AndroidAudioSystem.setApplicationContext(application.applicationContext)
}
