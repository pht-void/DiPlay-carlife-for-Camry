package com.shilapi.xcertplay

import android.content.pm.ProviderInfo
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25])
class CarLifeProcessTest {
    @Test fun mainProcessOwnsWirelessChoiceAndUsbDoesNotOverwriteHistory() {
        val app = RuntimeEnvironment.getApplication()
        val info = ProviderInfo().apply { authority = app.packageName + ".projection-state" }
        val provider = ProjectionStateProvider().apply { attachInfo(app, info) }
        ShadowContentResolver.registerProviderInternal(info.authority, provider)
        fun read(key: String) = CarLifeProcess.state(app, key).getString("value")
        check(read("wireless") == "DIRECT")
        CarLifeProcess.state(app, "remember", "WIFI_DIRECT")
        CarLifeProcess.state(app, "remember", "USB")
        check(read("last_wireless") == "DIRECT")
        ProjectionMode.saveWireless(app, LifeWireless.HOTSPOT)
        check(read("wireless") == "HOTSPOT")
        CarLifeProcess.state(app, "saveWireless", "DIRECT")
        check(ProjectionMode.wireless(app) == LifeWireless.DIRECT)
        check(CarLifeProcess.state(app, "switchToken").getBinder("value") === CarLifeModeSwitch.token)
    }

    @Test fun bluetoothWakeAndManualOpenTargetPrivateReceiver() {
        val app = RuntimeEnvironment.getApplication()
        CarLifeProcess.bluetooth(app, "00:11:22:33:44:55")
        CarLifeProcess.start(app, automatic = true, onlyIfIdle = true)
        CarLifeProcess.start(app, automatic = false)
        val commands = shadowOf(app).broadcastIntents.filter {
            it.component?.className == CarLifeCommandReceiver::class.java.name
        }
        check(commands.map { it.action } == listOf("bluetooth", "start", "start"))
        check(commands[0].getStringExtra("address") == "00:11:22:33:44:55")
        check(commands[1].getBooleanExtra("onlyIfIdle", false))
        check(!commands[2].getBooleanExtra("automatic", true))
    }

    @Test fun missingRemoteStateDoesNotStartAProtocol() {
        val app = RuntimeEnvironment.getApplication()
        CarLifeProcess.remote = true
        try {
            check(ProjectionMode.read(app) == ProjectionMode.CHOOSE)
            check(!DiPlayPreferences.autoConnect(app))
            check(!Disclaimer.acceptedForCurrentVersion(app))
        } finally {
            CarLifeProcess.remote = false
        }
    }
}
