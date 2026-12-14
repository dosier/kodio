package space.kodio.core

import android.app.Activity

/**
 * Initialize Kodio with an Activity.
 *
 * This sets both the application context and the permission-request activity,
 * so a single call is all that's needed from your Activity's `onCreate`:
 * ```kotlin
 * class MainActivity : ComponentActivity() {
 *     override fun onCreate(savedInstanceState: Bundle?) {
 *         super.onCreate(savedInstanceState)
 *         Kodio.initialize(this)
 *     }
 *
 *     override fun onRequestPermissionsResult(
 *         requestCode: Int, permissions: Array<out String?>,
 *         grantResults: IntArray, deviceId: Int
 *     ) {
 *         Kodio.onRequestPermissionsResult(requestCode, grantResults)
 *     }
 * }
 * ```
 *
 * The module that makes this call must depend on `kodio-recording`. With only
 * `kodio-core` on its compile classpath, `Kodio.initialize(activity)` resolves to
 * the `Context` overload and the permission request is never wired up.
 *
 * The `Context` and `Application` overloads in `kodio-core` set the application
 * context only; permission handling must then be wired separately via
 * [AndroidAudioPermissionManager.setMicrophonePermissionRequestActivity].
 */
fun Kodio.initialize(activity: Activity) {
    AndroidAudioSystem.setApplicationContext(activity.applicationContext)
    AndroidAudioPermissionManager.setMicrophonePermissionRequestActivity(activity)
}

/**
 * Forward the permission callback to Kodio.
 *
 * Call this from your Activity's `onRequestPermissionsResult` so Kodio can
 * track the microphone-permission state:
 * ```kotlin
 * override fun onRequestPermissionsResult(
 *     requestCode: Int, permissions: Array<out String?>,
 *     grantResults: IntArray, deviceId: Int
 * ) {
 *     Kodio.onRequestPermissionsResult(requestCode, grantResults)
 * }
 * ```
 */
fun Kodio.onRequestPermissionsResult(requestCode: Int, grantResults: IntArray) {
    AndroidAudioPermissionManager.onRequestPermissionsResult(requestCode, grantResults)
}
