package com.shilapi.xcertplay

import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import androidx.work.Configuration
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import java.util.concurrent.Future
import java.util.concurrent.Executors

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class LegacyOnlineWorkCleanupTest {
    private val executor = Executors.newFixedThreadPool(2)

    @After fun stopExecutor() {
        executor.shutdownNow()
    }

    class PendingWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
        override fun doWork(): Result = Result.success()
    }

    @Test fun upgradeCancelsPreviouslyQueuedOnlineJobsAndPreservesOtherWork() {
        val app = RuntimeEnvironment.getApplication()
        WorkManager.initialize(app, Configuration.Builder()
            .setExecutor(executor)
            .setTaskExecutor(executor)
            .build())
        val manager = WorkManager.getInstance(app)
        val onlineNames = listOf("diplay-periodic-update-check", "diplay-open-update-check", "diplay-feedback-upload")
        val otherName = "local-maintenance-test"
        for (name in onlineNames + otherName) {
            val request = OneTimeWorkRequestBuilder<PendingWorker>().setInitialDelay(1, TimeUnit.DAYS).build()
            await(manager.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, request).result)
        }

        LegacyOnlineWorkCleanup.cancel(app)

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        for (name in onlineNames) {
            var state: WorkInfo.State
            do {
                shadowOf(Looper.getMainLooper()).idle()
                state = await(manager.getWorkInfosForUniqueWork(name)).single().state
                if (state == WorkInfo.State.CANCELLED) break
                Thread.sleep(20)
            } while (System.nanoTime() < deadline)
            assertEquals(name, WorkInfo.State.CANCELLED, state)
        }
        assertEquals(WorkInfo.State.ENQUEUED,
            await(manager.getWorkInfosForUniqueWork(otherName)).single().state)
        await(manager.cancelUniqueWork(otherName).result)
    }

    private fun <T> await(result: Future<T>): T {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!result.isDone && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        return result.get(1, TimeUnit.SECONDS)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class LegacyOnlineWorkStartupTest {
    @Test fun startupWithoutAutomaticInitializerCreatesAndReusesWorkManager() {
        val app = RuntimeEnvironment.getApplication()
        assertThrows(IllegalStateException::class.java) { WorkManager.getInstance(app) }
        val manager = LegacyOnlineWorkCleanup.workManager(app)
        assertSame(manager, WorkManager.getInstance(app))
        assertSame(manager, LegacyOnlineWorkCleanup.workManager(app))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], manifest = Config.NONE)
class LegacyOnlineWorkInitializationRaceTest {
    @Test fun concurrentInitializationReusesTheWinningInstance() {
        val app = RuntimeEnvironment.getApplication()
        var initialized = false
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context {
                if (!initialized) {
                    initialized = true
                    WorkManager.initialize(app, Configuration.Builder().build())
                }
                return app
            }
        }

        val manager = LegacyOnlineWorkCleanup.workManager(context)

        assertSame(WorkManager.getInstance(app), manager)
        assertSame(manager, LegacyOnlineWorkCleanup.workManager(context))
    }
}
