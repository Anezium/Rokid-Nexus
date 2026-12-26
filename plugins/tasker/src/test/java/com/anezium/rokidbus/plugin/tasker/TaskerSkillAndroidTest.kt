package com.anezium.rokidbus.plugin.tasker

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class TaskerSkillAndroidTest {
    private val app = RuntimeEnvironment.getApplication()
    private val repository = TaskerRepository(app)

    private class Provider : ContentProvider() {
        var enabled = 1
        var external = 1
        var tasks: () -> Cursor? = {
            MatrixCursor(arrayOf("name")).apply { addRow(arrayOf("Morning")) }
        }

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?): Cursor? =
            if (uri.lastPathSegment == "prefs") MatrixCursor(arrayOf("enabled", "ext_access")).apply {
                addRow(arrayOf(enabled, external))
            } else tasks()

        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    }

    @Test fun `repository distinguishes setup failures from provider outages and cancellation`() {
        fun read() = repository.skillSnapshot(CancellationSignal())
        assertEquals(TaskerSkillSnapshot.SetupRequired, read())
        val pkg = "net.dinglisch.android.taskerm"
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply { packageName = pkg; enabled = true }
        })
        val provider = Provider()
        ShadowContentResolver.registerProviderInternal("net.dinglisch.android.tasker", provider)
        assertEquals(TaskerSkillSnapshot.SetupRequired, read())
        shadowOf(app).grantPermissions(TaskerRepository.PERMISSION_RUN_TASKS)
        provider.enabled = 0
        assertEquals(TaskerSkillSnapshot.SetupRequired, read())
        provider.enabled = 1
        provider.external = 0
        assertEquals(TaskerSkillSnapshot.SetupRequired, read())
        provider.external = 1
        assertEquals(TaskerSkillSnapshot.Ready(TaskerInventory(pkg, listOf(TaskerTask("Morning")))), read())
        provider.tasks = { null }
        assertEquals(TaskerSkillSnapshot.Unavailable, read())
        provider.tasks = { throw IllegalStateException() }
        assertEquals(TaskerSkillSnapshot.Unavailable, read())
        provider.tasks = { throw SecurityException() }
        assertEquals(TaskerSkillSnapshot.SetupRequired, read())
        provider.tasks = { throw OperationCanceledException() }
        assertEquals(TaskerSkillSnapshot.Cancelled, read())
        assertEquals(TaskerSkillSnapshot.Cancelled, repository.skillSnapshot(CancellationSignal().apply { cancel() }))
    }

    @Test fun `service rejects work during shutdown and drains outstanding queries`() {
        val dispatcher = TaskerSkillDispatcher()
        val started = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            dispatcher.submit("pending", 60000, { fail() }) { signal ->
                signal.setOnCancelListener { cancelled.countDown() }
                started.countDown()
                try {
                    release.await()
                } catch (_: InterruptedException) {
                    release.await()
                }
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            dispatcher.shutdown()
            assertTrue(cancelled.await(5, TimeUnit.SECONDS))
            var rejected = false
            dispatcher.submit("late", 5000, { rejected = true }) { fail() }
            assertTrue(rejected)
            dispatcher.cancel("pending")
        } finally {
            release.countDown()
            dispatcher.shutdown()
        }
    }

    @Test fun `rejected cancellation still stops the live provider query`() {
        val workers = object : ScheduledThreadPoolExecutor(1) {
            override fun execute(command: Runnable) = command.run()
        }
        val deadlines = object : ScheduledThreadPoolExecutor(1) {
            override fun execute(command: Runnable) = throw RejectedExecutionException()
        }
        val dispatcher = TaskerSkillDispatcher(workers, deadlines)
        try {
            dispatcher.submit("pending", 60000, { fail() }) { signal ->
                dispatcher.cancel("pending")
                assertTrue(signal.isCanceled)
            }
        } finally {
            dispatcher.shutdown()
        }
    }

    @Test fun `worker and deadline rejection clean up without dispatching`() {
        for (rejectSchedule in listOf(false, true)) {
            val deadlines = object : ScheduledThreadPoolExecutor(1) {
                var cancellations = 0
                override fun execute(command: Runnable) {
                    cancellations++
                    throw RejectedExecutionException()
                }
                override fun schedule(command: Runnable, delay: Long, unit: TimeUnit) =
                    if (rejectSchedule) throw RejectedExecutionException() else super.schedule(command, delay, unit)
            }.apply { removeOnCancelPolicy = true }
            val workers = object : ScheduledThreadPoolExecutor(1) {
                override fun execute(command: Runnable) = throw RejectedExecutionException()
            }
            val dispatcher = TaskerSkillDispatcher(workers, deadlines)
            try {
                var rejected = 0
                dispatcher.submit("test", 60000, { rejected++ }) { fail() }
                assertEquals(1, rejected)
                assertTrue(deadlines.queue.isEmpty())
                dispatcher.cancel("test")
                assertEquals(0, deadlines.cancellations)
            } finally {
                dispatcher.shutdown()
            }
        }
    }
}
