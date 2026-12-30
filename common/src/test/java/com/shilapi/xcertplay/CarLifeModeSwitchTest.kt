package com.shilapi.xcertplay

import android.app.Activity
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], qualifiers = "zh-rCN-w800dp-h432dp-land-mdpi")
class CarLifeModeSwitchTest {
    @Test fun usbDoesNotReplaceWirelessHistoryOrOverrideManualChoice() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        check(ProjectionMode.wireless(context) == LifeWireless.DIRECT)
        ProjectionMode.remember(context, CarLifeTransport.WIFI_HOTSPOT)
        ProjectionMode.remember(context, CarLifeTransport.USB)
        check(ProjectionMode.lastWireless(context) == LifeWireless.HOTSPOT)
        ProjectionMode.saveWireless(context, LifeWireless.HOTSPOT)
        ProjectionMode.remember(context, CarLifeTransport.WIFI_DIRECT)
        check(ProjectionMode.lastWireless(context) == LifeWireless.DIRECT)
        check(ProjectionMode.wireless(context) == LifeWireless.HOTSPOT)
    }

    @Test fun legacySmartChoiceMigratesOnlyOnce() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("projection_mode", 0)
        prefs.edit().putString("wireless", "SMART").putString("last_wireless", "HOTSPOT").apply()
        check(ProjectionMode.wireless(context) == LifeWireless.HOTSPOT)
        ProjectionMode.remember(context, CarLifeTransport.WIFI_DIRECT)
        check(ProjectionMode.wireless(context) == LifeWireless.HOTSPOT)
        check(prefs.getString("wireless", null) == "HOTSPOT")
    }

    @Test fun missingOrInvalidHistoryDefaultsToDirect() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("projection_mode", 0)
        prefs.edit().putString("wireless", "SMART").putString("last_wireless", "USB").apply()
        check(ProjectionMode.wireless(context) == LifeWireless.DIRECT)
        check(prefs.getString("wireless", null) == "DIRECT")
    }

    @Test fun waitingButtonIsUniqueAndRequestIsOneShot() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        val originalCount = content.childCount
        try {
            CarLifeModeSwitch.attach(activity)
            CarLifeModeSwitch.attach(activity)
            check(content.childCount == originalCount + 2)
            val status = content.getChildAt(originalCount + 1) as TextView
            check(status.visibility == View.GONE)
            val button = content.getChildAt(originalCount) as Button
            check(button.visibility == View.VISIBLE && button.performClick())
            val request = shadowOf(activity).nextStartedActivity
            check(request.component?.className == DiPlayActivity::class.java.name)
            check(request.getStringExtra("page") == "home")
            check(!CarLifeModeSwitch.consume(Intent().putExtra("page", "home")))
            check(CarLifeModeSwitch.consume(request))
            check(!CarLifeModeSwitch.consume(request))
        } finally {
            CarLifeModeSwitch.detach()
        }
        check(content.childCount == originalCount)
    }
}
