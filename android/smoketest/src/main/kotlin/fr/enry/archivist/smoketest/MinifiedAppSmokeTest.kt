package fr.enry.archivist.smoketest

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.io.ByteArrayOutputStream
import java.util.regex.Pattern
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Drives the R8-processed app (the `minified` build type) through the paths that
 * reach the libraries most likely to break under shrinking, without a server:
 *
 * * Hilt graph, Compose, DataStore: app start and the connect screen.
 * * Retrofit's suspend proxy, kotlinx.serialization's converter, OkHttp: a connect
 *   to a host that can't resolve. Retrofit builds the call (where a missing keep rule
 *   fails) before any I/O, and the expected outcome is the "couldn't reach" message,
 *   not a crash or a different error.
 * * MediaStore, Hilt ViewModels, Coil's disk cache: preview mode, its Settings and
 *   the Storage screen, which computes the cache size.
 *
 * The test is self-instrumenting: it runs in its own process and talks to the app
 * only through the UI. The app's process ID must not change from launch to the end;
 * a crash anywhere, even one the UI recovered from by restarting, fails the test.
 */
@RunWith(AndroidJUnit4::class)
class MinifiedAppSmokeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val pkg = InstrumentationRegistry.getArguments().getString("targetPackage")
        ?: error("targetPackage instrumentation argument missing")

    @Before
    fun freshInstall() {
        // No stored instance or preview flag from an earlier run on the same device.
        device.executeShellCommand("pm clear $pkg")
    }

    @Test
    fun connectAndPreviewSurviveR8() {
        device.executeShellCommand("am start -W -n $pkg/fr.enry.archivist.MainActivity")
        waitFor(By.text("Preview without an account"), "connect screen")
        val pid = pid()
        assertTrue("app process not running after launch", pid.isNotEmpty())

        waitFor(By.text("Preview without an account"), "preview button").click()
        // The app's own permission explainers come first; decline each, so preview
        // runs without media access (its "No photos on this device" state).
        repeat(MAX_EXPLAINERS) {
            if (!device.hasObject(By.text("Preview mode"))) {
                device.wait(Until.findObject(DECLINE), UI_TIMEOUT_MS / 5)?.click()
            }
        }
        waitFor(By.text("Preview mode"), "preview banner")
        waitFor(By.text("Settings"), "Settings in the banner").click()
        waitFor(By.text("Storage"), "Storage in the settings menu").click()
        // "…" until StorageViewModel has measured the cache; a number means the
        // ViewModel, its coroutine and Coil's disk cache all ran.
        waitFor(By.text(Pattern.compile("Cache size: \\d.*")), "measured cache size")

        waitFor(By.text("← Back"), "Storage back").click()
        waitFor(By.text("← Back"), "Settings back").click()
        waitFor(By.text("Exit preview"), "Exit preview").click()
        waitFor(By.text("Preview without an account"), "connect screen after exit")

        // Last, so the soft keyboard typing opens can't sit over anything still to be
        // tapped. .invalid never resolves (RFC 6761), online or not.
        waitFor(By.clazz("android.widget.EditText"), "server address field").text =
            "archivist-smoketest.invalid"
        waitFor(By.text("Connect"), "Connect button").click()
        waitFor(By.textStartsWith("Couldn't reach that address"), "host-not-found message", CONNECT_TIMEOUT_MS)

        assertEquals("app process restarted: it crashed somewhere above", pid, pid())
    }

    private fun waitFor(
        selector: BySelector,
        what: String,
        timeoutMs: Long = UI_TIMEOUT_MS,
    ): UiObject2 {
        val found = device.wait(Until.findObject(selector), timeoutMs)
        if (found == null) {
            // What was on screen instead, for the logcat the test report keeps.
            val dump = ByteArrayOutputStream().also { device.dumpWindowHierarchy(it) }
            Log.e(TAG, "$what not found; window hierarchy:\n$dump")
        }
        assertNotNull("$what not shown within ${timeoutMs}ms (app process: '${pid()}')", found)
        return found!!
    }

    private fun pid(): String = device.executeShellCommand("pidof $pkg").trim()

    private companion object {
        const val TAG = "MinifiedAppSmokeTest"
        const val MAX_EXPLAINERS = 6
        val DECLINE: BySelector = By.text(Pattern.compile("Not now|Don't allow|Deny"))
        const val UI_TIMEOUT_MS = 10_000L
        const val CONNECT_TIMEOUT_MS = 30_000L
    }
}
