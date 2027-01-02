package com.example.vrmmate

import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * NOT a correctness test suite — this exists purely so CI can produce real
 * on-device screenshots automatically (see .github/workflows/screenshots.yml)
 * instead of someone doing it by hand. Runs on a headless emulator; output
 * PNGs get pulled off the device and uploaded as a workflow artifact.
 */
@RunWith(AndroidJUnit4::class)
class ScreenshotTest {

    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private val targetContext = InstrumentationRegistry.getInstrumentation().targetContext

    private fun outFile(name: String): File {
        val dir = targetContext.externalCacheDir ?: targetContext.cacheDir
        return File(dir, name)
    }

    @Test
    fun captureSetupScreen() {
        ActivityScenario.launch(MainActivity::class.java)
        device.waitForIdle()
        Thread.sleep(500)
        device.takeScreenshot(outFile("screenshot_setup.png"))
    }

    /**
     * Screenshots the floating overlay bubble itself. Requires the
     * SYSTEM_ALERT_WINDOW app-op to already be granted before this test
     * runs — there's no way to click through that permission dialog
     * headlessly, so the CI workflow grants it directly via
     * `adb shell appops set <pkg> SYSTEM_ALERT_WINDOW allow` before the
     * test suite runs. Uses a tiny inline placeholder cube (plain OBJ text)
     * since no sample model ships with the repo — so this screenshot shows
     * a plain gray cube "mate", not an actual character.
     */
    @Test
    fun captureFloatingMate() {
        val placeholderCubeObj = """
            v -1 -1 -1
            v  1 -1 -1
            v  1  1 -1
            v -1  1 -1
            v -1 -1  1
            v  1 -1  1
            v  1  1  1
            v -1  1  1
            f 1 2 3 4
            f 5 8 7 6
            f 1 5 6 2
            f 2 6 7 3
            f 3 7 8 4
            f 4 8 5 1
        """.trimIndent()
        val modelFile = File(targetContext.cacheDir, "placeholder.obj").apply {
            writeText(placeholderCubeObj)
        }

        val intent = Intent(targetContext, OverlayService::class.java).apply {
            putExtra("model_uri", Uri.fromFile(modelFile).toString())
        }
        targetContext.startForegroundService(intent)

        // Give Filament time to stand up the EGL surface and render a few frames.
        Thread.sleep(3000)
        device.takeScreenshot(outFile("screenshot_floating_mate.png"))

        targetContext.stopService(Intent(targetContext, OverlayService::class.java))
    }
}
