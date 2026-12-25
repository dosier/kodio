package space.kodio.core

import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Before
import kotlin.test.Test
import kotlin.test.assertNotNull

/**
 * Input device listing through the JVM recording system.
 *
 * Gated on macOS like `NativeMacosAudioSystemTest` in kodio-core, where this test
 * came from (see GitHub issue #15).
 */
class NativeMacosAudioRecordingSystemTest {

    @Before
    fun skipUnlessMacOs() {
        assumeTrue(
            "NativeMacosAudioRecordingSystemTest requires macOS host (see GitHub issue #15)",
            System.getProperty("os.name").lowercase().contains("mac"),
        )
    }

    @Test
    fun `should be able to list input devices`() {
        runBlocking {
            val devices = SystemAudioRecordingSystem.listInputDevices()
            println("Found ${devices.size} input devices:")
            devices.forEach { device ->
                println("  - ${device.name} (${device.id})")
            }
            assertNotNull(devices)
        }
    }
}
