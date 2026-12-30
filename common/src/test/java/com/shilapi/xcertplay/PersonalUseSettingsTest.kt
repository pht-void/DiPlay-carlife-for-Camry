package com.shilapi.xcertplay

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.shilapi.xcertplay.host.R
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "zh-rCN-w600dp-h700dp")
class PersonalUseSettingsTest {
    @Test fun oldUpdateEntryOpensAboutWithBackupAndLicensing() {
        val app = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildActivity(
            DiPlayActivity::class.java,
            Intent(app, DiPlayActivity::class.java).putExtra("page", "update"),
        ).setup()
        try {
            val activity = controller.get()
            val texts = descendants(activity.window.decorView)
                .filterIsInstance<TextView>().map { it.text.toString() }.toList()
            assertTrue(texts.contains(activity.getString(R.string.backup_open)))
            assertTrue(texts.contains(activity.getString(R.string.made_possible_by_open_source)))
            assertFalse(texts.any { it.contains("检查更新") || it.contains("更新渠道") })
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun localDiagnosticExportsRemainAvailable() {
        val app = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildActivity(
            DiPlayActivity::class.java,
            Intent(app, DiPlayActivity::class.java).putExtra("page", "settings"),
        ).setup()
        try {
            val activity = controller.get()
            ReflectionHelpers.callInstanceMethod<Unit>(activity, "openSettingsCategory",
                ReflectionHelpers.ClassParameter(SettingsCategory::class.java, SettingsCategory.DIAGNOSTICS))
            val texts = descendants(activity.window.decorView)
                .filterIsInstance<TextView>().map { it.text.toString() }.toList()
            for (id in listOf(R.string.settings_export_projection_log, R.string.save_diagnostic_report,
                    R.string.settings_report_on_phone)) {
                assertTrue(texts.contains(activity.getString(id)))
            }
            assertFalse(texts.any { it.contains("发送反馈") || it.contains("反馈记录") })
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun onlineWorkersAndAnalyticsSdkAreAbsent() {
        for (name in listOf(
                "com.shilapi.xcertplay.update.BackgroundUpdateWorker",
                "com.shilapi.xcertplay.feedback.FeedbackUploadWorker",
                "com.shilapi.xcertplay.update.UpdateClient",
                "com.shilapi.xcertplay.update.UpdateSecurityMockReceiver",
                "com.umeng.commonsdk.UMConfigure")) {
            assertTrue(name, runCatching { Class.forName(name) }.isFailure)
        }
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }
}
