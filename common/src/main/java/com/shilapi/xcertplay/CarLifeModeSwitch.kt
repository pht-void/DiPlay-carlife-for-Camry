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
import com.shilapi.xcertplay.host.R
import kotlin.math.roundToInt

internal object CarLifeModeSwitch {
    private const val REQUEST = "carlife_switch_to_carplay"
    val token = Binder()
    private var button: Button? = null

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
                    .putExtras(Bundle().apply { putBinder(REQUEST, CarLifeProcess.switchToken(activity)) }))
                activity.finish()
            }
        }
        button = control
        refresh()
        content.addView(control, FrameLayout.LayoutParams(-2, dp(48), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(16)
        })
    }

    fun refresh() {
        button?.visibility = if (CarLifeSession.connected()) View.GONE else View.VISIBLE
    }

    fun detach() {
        button?.let { (it.parent as? ViewGroup)?.removeView(it) }
        button = null
    }
}
