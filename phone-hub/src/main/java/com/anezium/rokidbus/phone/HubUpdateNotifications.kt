package com.anezium.rokidbus.phone

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log

private const val UPDATES_CHANNEL_ID = "updates"
private const val APP_UPDATE_NOTIFICATION_ID = 3
private const val PLUGIN_UPDATE_NOTIFICATION_ID = 4
private const val UPDATE_NOTIFICATION_PREFERENCES = "update-notification-state"
private const val PREF_LAST_NOTIFIED_APP_VERSION = "last-notified-app-version"
private const val PREF_LAST_NOTIFIED_PLUGIN_UPDATES = "last-notified-plugin-updates"
private const val BACKGROUND_UPDATE_CHECK_INTERVAL_MILLIS = 60L * 60L * 1000L

internal class HubUpdateNotifications(private val context: Context) {
    private val updateCheckHandler = Handler(Looper.getMainLooper())
    @Volatile private var updateCheckLoopStopped = true
    private val updateCheckTick = object : Runnable {
        override fun run() {
            if (updateCheckLoopStopped) return
            runBackgroundUpdateChecks()
            if (!updateCheckLoopStopped) {
                updateCheckHandler.postDelayed(this, BACKGROUND_UPDATE_CHECK_INTERVAL_MILLIS)
            }
        }
    }

    fun start() {
        if (!updateCheckLoopStopped) return
        updateCheckLoopStopped = false
        createUpdateNotificationChannel()
        updateCheckHandler.post(updateCheckTick)
    }

    fun stop() {
        updateCheckLoopStopped = true
        updateCheckHandler.removeCallbacks(updateCheckTick)
    }

    private fun runBackgroundUpdateChecks() {
        runCatching {
            NexusUpdateManager.checkForUpdates(context) { result ->
                if (!updateCheckLoopStopped && result is NexusUpdateCheckResult.Available) {
                    maybeNotifyAppUpdate(result.release)
                }
            }
        }.onFailure { failure ->
            Log.w("HubUpdateNotifications", "Could not start app update check", failure)
        }
        runCatching {
            PluginUpdateChecker.refreshIfStale(context) { updates ->
                if (!updateCheckLoopStopped) maybeNotifyPluginUpdates(updates)
            }
        }.onFailure { failure ->
            Log.w("HubUpdateNotifications", "Could not start plugin update check", failure)
        }
    }

    private fun maybeNotifyAppUpdate(release: NexusAppRelease) {
        val preferences = updateNotificationPreferences()
        val version = release.versionName
        val lastNotifiedVersion = preferences.getString(PREF_LAST_NOTIFIED_APP_VERSION, null)
        if (!UpdateNotificationPolicy.shouldNotifyAppUpdate(version, lastNotifiedVersion)) return

        if (postUpdateNotification(
                notificationId = APP_UPDATE_NOTIFICATION_ID,
                title = "Rokid Nexus update available",
                text = "Version $version is available.",
            )
        ) {
            preferences.edit().putString(PREF_LAST_NOTIFIED_APP_VERSION, version).apply()
        }
    }

    private fun maybeNotifyPluginUpdates(updates: List<PluginUpdateInfo>) {
        val updateSet = UpdateNotificationPolicy.pluginUpdateSet(updates)
        val preferences = updateNotificationPreferences()
        val lastNotifiedSet = preferences.getStringSet(PREF_LAST_NOTIFIED_PLUGIN_UPDATES, null)?.toSet()
        if (!UpdateNotificationPolicy.shouldNotifyPluginUpdates(updateSet, lastNotifiedSet)) return

        val count = updateSet.size
        val title = if (count == 1) {
            "1 plugin update available"
        } else {
            "$count plugin updates available"
        }
        if (postUpdateNotification(
                notificationId = PLUGIN_UPDATE_NOTIFICATION_ID,
                title = title,
                text = "Open Rokid Nexus to review and install.",
            )
        ) {
            preferences.edit().putStringSet(PREF_LAST_NOTIFIED_PLUGIN_UPDATES, updateSet).apply()
        }
    }

    private fun createUpdateNotificationChannel() {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                UPDATES_CHANNEL_ID,
                "Updates available",
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
    }

    private fun postUpdateNotification(
        notificationId: Int,
        title: String,
        text: String,
    ): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.d("HubUpdateNotifications", "Update notification skipped: POST_NOTIFICATIONS permission not granted")
            return false
        }
        val openApp = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(context, UPDATES_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_nexus_status)
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .setOngoing(false)
            .build()
        return runCatching {
            context.getSystemService(NotificationManager::class.java).notify(notificationId, notification)
            true
        }.onFailure { failure ->
            Log.w("HubUpdateNotifications", "Could not post update notification", failure)
        }.getOrDefault(false)
    }

    private fun updateNotificationPreferences() =
        context.getSharedPreferences(UPDATE_NOTIFICATION_PREFERENCES, Context.MODE_PRIVATE)
}
