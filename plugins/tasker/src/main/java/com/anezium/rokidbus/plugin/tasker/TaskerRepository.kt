package com.anezium.rokidbus.plugin.tasker

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class TaskerTask(
    val name: String,
    val projectName: String = "",
)

data class TaskerSnapshot(
    val installed: Boolean,
    val enabled: Boolean,
    val externalAccess: Boolean,
    val runPermissionGranted: Boolean,
    val tasks: List<TaskerTask>,
    val message: String,
)

data class TaskerRunResult(
    val taskName: String,
    val success: Boolean,
    val message: String,
)

class TaskerRepository(private val context: Context) {
    suspend fun refresh(): TaskerSnapshot = withContext(Dispatchers.IO) {
        val installed = isTaskerInstalled()
        if (!installed) {
            return@withContext TaskerSnapshot(
                installed = false,
                enabled = false,
                externalAccess = false,
                runPermissionGranted = false,
                tasks = emptyList(),
                message = "Tasker is not installed on this phone.",
            )
        }

        val prefs = runCatching { queryPrefs() }.getOrNull()
        val runPermissionGranted = hasRunTaskPermission()
        val tasks = runCatching { queryTasks() }.getOrNull().orEmpty().distinctBy { it.name.lowercase() }
        val message = when {
            prefs != null && !prefs.enabled -> "Tasker is disabled."
            prefs != null && !prefs.externalAccess -> "Enable Tasker external access in Tasker preferences."
            !runPermissionGranted -> "Grant the Tasker run permission in the plugin settings."
            tasks.isEmpty() -> "No named Tasker tasks found."
            else -> "${tasks.size} Tasker tasks ready."
        }
        TaskerSnapshot(
            installed = true,
            enabled = prefs?.enabled ?: true,
            externalAccess = prefs?.externalAccess ?: true,
            runPermissionGranted = runPermissionGranted,
            tasks = tasks,
            message = message,
        )
    }

    suspend fun runTask(taskName: String): TaskerRunResult = withContext(Dispatchers.IO) {
        if (taskName.isBlank()) {
            return@withContext TaskerRunResult(taskName, false, "Empty task name.")
        }
        val snapshot = refresh()
        if (!snapshot.installed) {
            return@withContext TaskerRunResult(taskName, false, "Tasker is not installed.")
        }
        if (!snapshot.enabled) {
            return@withContext TaskerRunResult(taskName, false, "Tasker is disabled.")
        }
        if (!snapshot.externalAccess) {
            return@withContext TaskerRunResult(taskName, false, "Tasker external access is blocked.")
        }
        if (!snapshot.runPermissionGranted) {
            return@withContext TaskerRunResult(taskName, false, "Tasker run permission is not granted.")
        }
        if (snapshot.tasks.none { it.name == taskName }) {
            return@withContext TaskerRunResult(taskName, false, "Task not found: $taskName")
        }
        val packageName = runCatching { taskerPackageName() }.getOrNull()
            ?: return@withContext TaskerRunResult(taskName, false, "Tasker package disappeared.")

        runCatching {
            broadcast(packageName, taskName)
        }.fold(
            onSuccess = { TaskerRunResult(taskName, true, "Sent to Tasker: $taskName") },
            onFailure = { TaskerRunResult(taskName, false, it.message ?: "Tasker broadcast failed.") },
        )
    }

    internal fun skillSnapshot(signal: CancellationSignal): TaskerSkillSnapshot {
        if (signal.isCanceled) return TaskerSkillSnapshot.Cancelled
        val snapshot = try {
            readInventory(signal)
        } catch (_: OperationCanceledException) {
            TaskerSkillSnapshot.Cancelled
        } catch (_: SecurityException) {
            TaskerSkillSnapshot.SetupRequired
        } catch (_: Exception) {
            TaskerSkillSnapshot.Unavailable
        }
        return if (signal.isCanceled) TaskerSkillSnapshot.Cancelled else snapshot
    }

    private fun readInventory(signal: CancellationSignal): TaskerSkillSnapshot {
        val packageName = taskerPackageName() ?: return TaskerSkillSnapshot.SetupRequired
        if (!hasRunTaskPermission()) return TaskerSkillSnapshot.SetupRequired
        val prefs = queryPrefs(signal) ?: return TaskerSkillSnapshot.Unavailable
        if (!prefs.enabled || !prefs.externalAccess) return TaskerSkillSnapshot.SetupRequired
        signal.throwIfCanceled()
        val tasks = queryTasks(signal) ?: return TaskerSkillSnapshot.Unavailable
        if (!hasRunTaskPermission() || taskerPackageName() != packageName) return TaskerSkillSnapshot.SetupRequired
        return TaskerSkillSnapshot.Ready(TaskerInventory(packageName, tasks))
    }

    internal fun broadcast(packageName: String, name: String) {
        val intent = Intent(ACTION_TASKER_TASK)
            .setComponent(ComponentName(packageName, "$packageName.ReceiverStaticRunTasks"))
            .putExtra(EXTRA_TASK_NAME, name)
            .putExtra(EXTRA_VERSION_NUMBER, "1.1")
            .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        intent.data = Uri.parse("taskerbridge://${SystemClock.elapsedRealtimeNanos()}")
        context.sendBroadcast(intent)
    }

    private fun isTaskerInstalled(): Boolean {
        return runCatching { taskerPackageName() }.getOrNull() != null
    }

    private fun taskerPackageName(): String? {
        return listOf(TASKER_PACKAGE, LEGACY_TASKER_PACKAGE).firstOrNull {
            try {
                context.packageManager.isPackageEnabled(it)
            } catch (_: PackageManager.NameNotFoundException) {
                false
            }
        }
    }

    private fun hasRunTaskPermission(): Boolean {
        return ContextCompat.checkSelfPermission(context, PERMISSION_RUN_TASKS) == PackageManager.PERMISSION_GRANTED
    }

    private fun queryPrefs(signal: CancellationSignal? = null): TaskerPrefs? {
        return context.contentResolver.query(TASKER_PREFS_URI, null, null, null, null, signal)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val enabled = cursor.getBooleanColumn("enabled", defaultValue = signal == null)
            val externalAccess = cursor.getBooleanColumn("ext_access", defaultValue = false)
            TaskerPrefs(enabled = enabled, externalAccess = externalAccess)
        }
    }

    private fun queryTasks(signal: CancellationSignal? = null): List<TaskerTask>? {
        return context.contentResolver.query(TASKER_TASKS_URI, null, null, null, null, signal)?.use { cursor ->
            val nameCol = cursor.getColumnIndex("name")
            if (nameCol < 0) return@use null
            val projectCol = cursor.getColumnIndex("project_name")
            buildList<TaskerTask> {
                while (cursor.moveToNext()) {
                    signal?.throwIfCanceled()
                    val name = cursor.getStringOrBlank(nameCol)
                    if (name.isNotBlank()) {
                        add(
                            TaskerTask(
                                name = name,
                                projectName = cursor.getStringOrBlank(projectCol),
                            ),
                        )
                    }
                }
            }
        }
    }

    private data class TaskerPrefs(
        val enabled: Boolean,
        val externalAccess: Boolean,
    )

    companion object {
        private const val TASKER_PACKAGE = "net.dinglisch.android.taskerm"
        private const val LEGACY_TASKER_PACKAGE = "net.dinglisch.android.tasker"
        private const val ACTION_TASKER_TASK = "net.dinglisch.android.tasker.ACTION_TASK"
        const val PERMISSION_RUN_TASKS = "net.dinglisch.android.tasker.PERMISSION_RUN_TASKS"
        private const val EXTRA_TASK_NAME = "task_name"
        private const val EXTRA_VERSION_NUMBER = "version_number"
        private val TASKER_TASKS_URI: Uri = Uri.parse("content://net.dinglisch.android.tasker/tasks")
        private val TASKER_PREFS_URI: Uri = Uri.parse("content://net.dinglisch.android.tasker/prefs")
    }
}

private fun PackageManager.isPackageEnabled(packageName: String): Boolean {
    val info = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
        getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
    } else {
        @Suppress("DEPRECATION")
        getPackageInfo(packageName, 0)
    }
    return info.applicationInfo?.enabled == true
}

private fun android.database.Cursor.getStringOrBlank(index: Int): String =
    if (index >= 0) getString(index).orEmpty() else ""

private fun android.database.Cursor.getBooleanColumn(name: String, defaultValue: Boolean): Boolean {
    val index = getColumnIndex(name)
    if (index < 0) return defaultValue
    return when (getString(index)?.lowercase()) {
        "1", "true", "yes" -> true
        "0", "false", "no" -> false
        else -> getInt(index) != 0
    }
}
