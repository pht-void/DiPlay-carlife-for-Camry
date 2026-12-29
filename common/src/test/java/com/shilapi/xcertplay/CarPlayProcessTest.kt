package com.shilapi.xcertplay

import android.app.Application
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.SystemClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25])
class CarPlayProcessTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Test fun carLifeOnlyInitializesInPackageProcess() {
        for (suffix in listOf("", ":carplay", ":carlife", ":other")) {
            CarPlayProcess.attach(app, app.packageName + suffix)
            assertEquals(suffix.isEmpty(), CarPlayProcess.mainProcess)
            assertEquals(suffix == ":carplay", CarPlayProcess.remote)
        }
    }

    @Test fun stopCannotBeReplayedAgainstReplacementController() {
        CarPlayProcess.attach(app, app.packageName + ":carplay")
        val controller = Any()
        CarPlayProcess.controllerChanged(controller)
        val token = CarPlayProcess::class.java.getDeclaredField("localSession")
            .apply { isAccessible = true }.get(CarPlayProcess) as Binder
        val command = Intent("release").apply {
            putExtra("request", "test")
            putExtra("deadline", SystemClock.elapsedRealtime() + 8500L)
            putExtras(Bundle().apply { putBinder("target", token) })
        }
        assertTrue(CarPlayProcess.accepts(command))
        CarPlayProcess.controllerChanged(controller)
        assertTrue(CarPlayProcess.accepts(command))
        assertFalse(CarPlayProcess.accepts(Intent(command).putExtra("deadline", SystemClock.elapsedRealtime())))
        CarPlayProcess.controllerChanged(Any())
        assertFalse(CarPlayProcess.accepts(command))
    }

    @Test fun defaultProcessObservesHostSessionAndDisconnect() {
        CarPlayProcess.attach(app, app.packageName)
        val snapshot = Bundle().apply {
            putBinder("process", Binder())
            putBinder("session", Binder())
            putBoolean("active", true)
            putBinder("host", Binder())
        }
        CarPlayProcess.acceptState(snapshot)
        assertTrue(CarPlayBackgroundSession.hasSession())
        assertTrue(CarPlayBackgroundSession.hasHost())
        assertTrue(CarPlayBackgroundSession.active)
        snapshot.remove("session")
        snapshot.putBoolean("active", false)
        snapshot.remove("host")
        CarPlayProcess.acceptState(snapshot)
        assertFalse(CarPlayBackgroundSession.hasProjection())
        assertFalse(CarPlayBackgroundSession.active)
    }

    @Test fun updatesOnlyWriteDirtyKeysAndPreserveOtherSettings() {
        val prefs = app.getSharedPreferences("diplay", 0)
        prefs.edit().putString("selection", "direct").putInt("existing", 2).apply()
        val edits = Bundle().apply {
            putBundle("keys", Bundle().apply {
                putString("selection", null)
                putBoolean("enabled", true)
                putStringArrayList("devices", arrayListOf("first", "second"))
            })
        }
        assertTrue(ProjectionPreferences.serve(app, "diplay", edits).getBoolean("saved"))
        assertEquals(2, prefs.getInt("existing", 0))
        assertFalse(prefs.contains("selection"))
        val state = ProjectionPreferences.serve(app, "diplay", null)
        assertTrue(state.getBoolean("enabled"))
        assertEquals(setOf("first", "second"), state.getStringArrayList("devices")?.toSet())
    }
}
