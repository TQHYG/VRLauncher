package com.tqhyg.vrlauncher.notification

import android.app.Notification
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class VrNotificationItem(
    val key: String,
    val packageName: String,
    val appName: String,
    val title: String,
    val text: String,
    val postTime: Long,
    val contentIntent: PendingIntent? = null,
    val autoCancel: Boolean = true
)

class VrNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        refreshNotifications()
    }

    override fun onListenerDisconnected() {
        instance = null
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        refreshNotifications()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        refreshNotifications()
    }

    private fun refreshNotifications() {
        val pm = packageManager
        val list = runCatching { activeNotifications }.getOrNull().orEmpty()
            .filter { !it.isOngoing }
            .map { sbn ->
                val extras = sbn.notification.extras
                val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
                val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
                val appLabel = runCatching {
                    pm.getApplicationLabel(pm.getApplicationInfo(sbn.packageName, 0)).toString()
                }.getOrDefault(sbn.packageName)
                VrNotificationItem(
                    key = sbn.key,
                    packageName = sbn.packageName,
                    appName = appLabel,
                    title = title.ifBlank { appLabel },
                    text = text,
                    postTime = sbn.postTime,
                    contentIntent = sbn.notification.contentIntent,
                    autoCancel = (sbn.notification.flags and Notification.FLAG_AUTO_CANCEL) != 0
                )
            }
            .sortedByDescending { it.postTime }
            .take(12)
        _notifications.value = list
    }

    companion object {
        @Volatile
        private var instance: VrNotificationListener? = null

        private val _notifications = MutableStateFlow<List<VrNotificationItem>>(emptyList())
        val notifications: StateFlow<List<VrNotificationItem>> = _notifications

        fun dismiss(key: String) {
            runCatching { instance?.cancelNotification(key) }
        }

        fun clearAll() {
            runCatching { instance?.cancelAllNotifications() }
        }

        fun isPermissionGranted(context: Context): Boolean {
            val flat = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ) ?: return false
            val target = ComponentName(context, VrNotificationListener::class.java).flattenToString()
            return flat.contains(target) || flat.contains(context.packageName)
        }
    }
}
