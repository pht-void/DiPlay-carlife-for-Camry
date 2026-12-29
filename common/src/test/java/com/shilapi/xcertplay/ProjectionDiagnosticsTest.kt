package com.shilapi.xcertplay

import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ProjectionDiagnosticsTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun snapshotsStayContiguousDuringConcurrentRotation() {
        val dir = app.noBackupFilesDir
        val log = ProjectionEventLog(dir, "carplay")
        val padding = "x".repeat(620)
        fun append(index: Int) = log.append("$index process=carplay $padding")
        repeat(400, ::append)
        val worker = Executors.newSingleThreadExecutor()
        try {
            val writing = worker.submit {
                for (index in 400..1000) append(index)
            }
            repeat(5) {
                val indexes = ProjectionEventLog.read(dir).map { it.substringBefore(' ').toInt() }
                assertTrue(indexes.size >= 200)
                assertEquals((indexes.first()..indexes.last()).toList(), indexes)
            }
            writing.get(10, TimeUnit.SECONDS)
            assertTrue(ProjectionEventLog.read(dir).last().startsWith("1000 "))
        } finally {
            worker.shutdownNow()
        }
    }

    @Test fun dualProcessEventsRemainBoundedAndMergeChronologicallyAcrossRestarts() {
        val dir = app.noBackupFilesDir
        val host = ProjectionEventLog(dir, "carplay")
        val padding = "x".repeat(500)
        repeat(1000) { host.append("$it process=carplay stage=network $padding") }
        ProjectionEventLog(dir, "main").append("1000 process=main stage=usb")
        ProjectionEventLog(dir, "carplay").append("1001 process=carplay stage=video")
        val events = ProjectionEventLog.read(dir)
        assertFalse(events.first().startsWith("0 "))
        assertTrue(events.any { it.startsWith("999 ") })
        assertEquals("1000 process=main stage=usb", events[events.lastIndex - 1])
        assertEquals("1001 process=carplay stage=video", events.last())
        val logs = dir.listFiles()!!.filter { it.name.startsWith("projection-") && it.extension == "log" }
        assertEquals(3, logs.size)
        assertTrue(logs.all { it.length() <= ProjectionEventLog.MAX_BYTES })
    }

    @Test fun storageAndExportExcludeSensitiveDataAndKeepTheCauseAndStage() {
        val original = Thread.getDefaultUncaughtExceptionHandler()
        try {
            ProjectionDiagnostics.install(app)
            ProjectionDiagnostics.record("CarLife", "stage=p2p_group elapsedMs=20")
            ProjectionDiagnostics.record("usb", "peer=01:23:45:67:89:AB ip=192.168.1.12")
            for (key in listOf("token", "ssid", "serial", "psk", "deviceName", "payload", "password")) {
                ProjectionDiagnostics.record("test", "$key=private-marker")
            }
            ProjectionDiagnostics.record("test", "event=failed\nprivate-marker")
            val failure = RuntimeException("private-marker", IllegalStateException("private-marker"))
            val crash = CrashRecord.projectionCrash("worker", failure, 101)
            File(app.noBackupFilesDir, "projection-carplay.crash").writeText(crash)
            ProjectionDiagnostics.beforeProcessExit()
            val report = ProjectionDiagnostics.report(app, "test")
            assertTrue(report.contains("stage=p2p_group elapsedMs=20"))
            assertTrue(report.contains("stage=exit_requested"))
            assertTrue(report.contains("process=carplay"))
            assertTrue(report.contains("caused by java.lang.IllegalStateException"))
            assertTrue(report.contains("peer=[address] ip=[ip]"))
            val stored = app.noBackupFilesDir.listFiles()!!.filter { it.name.startsWith("projection-") }
                .joinToString { it.readText() }
            for (text in listOf(report, stored)) {
                assertFalse(text.contains("private-marker"))
                assertFalse(text.contains("01:23:45:67:89:AB"))
                assertFalse(text.contains("192.168.1.12"))
            }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(original)
        }
    }
}
