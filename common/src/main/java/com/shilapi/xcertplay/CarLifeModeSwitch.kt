package com.shilapi.xcertplay

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Binder
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import com.shilapi.xcertplay.host.R
import java.lang.ref.WeakReference
import kotlin.math.roundToInt

internal object CarLifeModeSwitch {
    private const val REQUEST = "carlife_switch_to_carplay"
    private val token = Binder()
    private var button: WeakReference<Button>? = null
    private var usbStatus: WeakReference<TextView>? = null

    fun consume(intent: Intent): Boolean {
        if (intent.extras?.getBinder(REQUEST) !== token) return false
        intent.removeExtra(REQUEST)
        return true
    }

    fun attach(activity: Activity) {
        detach()
        val content = activity.findViewById<ViewGroup>(android.R.id.content) as? FrameLayout ?: return
        fun dp(value: Int) = (value * activity.resources.displayMetrics.density).roundToInt()
        val control = Button(activity).apply {
            setText(R.string.switch_to_carplay)
            isAllCaps = false
            isSingleLine = true
            textSize = 16f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(0xDD1E4568.toInt())
                cornerRadius = dp(24).toFloat()
            }
            setPadding(dp(18), 0, dp(18), 0)
            setOnClickListener {
                if (CarLifeSession.connected() || !CarLifeSession.allowed()) return@setOnClickListener
                activity.startActivity(Intent(activity, DiPlayActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    .putExtra("page", "home")
                    .putExtras(Bundle().apply { putBinder(REQUEST, token) }))
                activity.finish()
            }
        }
        button = WeakReference(control)
        refresh()
        content.addView(control, FrameLayout.LayoutParams(-2, dp(48), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(16)
        })
        val status = TextView(activity).apply {
            gravity = Gravity.CENTER
            textSize = 16f
            setTextColor(Color.WHITE)
            setBackgroundColor(0xDD1E4568.toInt())
            setPadding(dp(18), dp(10), dp(18), dp(10))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            content.addView(this, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = dp(24)
                marginStart = dp(16)
                marginEnd = dp(16)
            })
        }
        usbStatus = WeakReference(status)
        refresh()
    }

    fun refresh() {
        button?.get()?.visibility = if (CarLifeSession.connected()) View.GONE else View.VISIBLE
        val message = when (CarLifeUsbHandoff.stage()) {
            CarLifeUsbState.Stage.DEBOUNCE, CarLifeUsbState.Stage.PROBE -> R.string.carlife_usb_checking
            CarLifeUsbState.Stage.PERMISSION -> R.string.carlife_usb_permission
            CarLifeUsbState.Stage.RELEASE -> R.string.carlife_usb_releasing
            CarLifeUsbState.Stage.ENUMERATE -> R.string.carlife_usb_enumerating
            CarLifeUsbState.Stage.HANDSHAKE -> R.string.carlife_usb_handshake
            CarLifeUsbState.Stage.RETRY -> R.string.carlife_usb_retrying
            CarLifeUsbState.Stage.RECOVER -> R.string.carlife_usb_restoring
            else -> null
        }
        usbStatus?.get()?.apply {
            visibility = if (message != null && !CarLifeSession.connected()) View.VISIBLE else View.GONE
            if (message != null) setText(message)
        }
    }

    fun detach() {
        button?.get()?.let { (it.parent as? ViewGroup)?.removeView(it) }
        button = null
        usbStatus?.get()?.let { (it.parent as? ViewGroup)?.removeView(it) }
        usbStatus = null
    }
}
