package com.kerneldroid.karchiver.data.archive

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.kerneldroid.karchiver.MainActivity
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.formatBytes

internal object ArchiveNotifications {

    fun formatSpeed(context: Context, speed: Double): String =
        context.getString(R.string.archive_speed_format, formatBytes(speed.toLong()))

    fun formatEta(context: Context, total: Long, done: Long, speed: Double?): String? {
        if (speed == null || speed <= 0.0) return null
        val remaining = total - done
        if (total <= 0L || remaining <= 0L) return null
        val seconds = remaining / speed
        return when {
            seconds < 60.0 -> context.getString(R.string.archive_eta_less_minute)
            seconds < 3600.0 -> {
                val mins = ((seconds + 59.0).toLong() / 60L).toInt()
                context.resources.getQuantityString(R.plurals.archive_eta_minutes, mins, mins)
            }
            else -> {
                val hrs = ((seconds + 3599.0).toLong() / 3600L).toInt()
                context.resources.getQuantityString(R.plurals.archive_eta_hours, hrs, hrs)
            }
        }
    }

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(ArchiveService.CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    ArchiveService.CHANNEL_ID,
                    context.getString(R.string.archive_notif_channel_ops),
                    NotificationManager.IMPORTANCE_LOW
                )
                manager.createNotificationChannel(channel)
            }
            if (manager.getNotificationChannel(ArchiveService.DONE_CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    ArchiveService.DONE_CHANNEL_ID,
                    context.getString(R.string.archive_notif_channel_done),
                    NotificationManager.IMPORTANCE_DEFAULT
                )
                manager.createNotificationChannel(channel)
            }
        }
    }

    fun buildAggregateNotification(context: Context): Notification {
        val active = TaskManager.tasks.value.filter { it.isActive }
        val count = active.size
        val title = when (count) {
            0 -> context.getString(R.string.archive_notif_channel_ops)
            1 -> active.first().title
            else -> context.resources.getQuantityString(R.plurals.archive_tasks_running_count, count, count)
        }
        val done = active.sumOf { it.done }
        val total = active.sumOf { it.total }
        val indeterminate = total <= 0L
        val text = if (indeterminate) {
            if (done > 0L) {
                context.getString(R.string.archive_processed_size, formatBytes(done))
            } else {
                context.getString(R.string.archive_working)
            }
        } else {
            context.getString(R.string.archive_progress_of, formatBytes(done), formatBytes(total))
        }
        val builder = NotificationCompat.Builder(context, ArchiveService.CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification_archive)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (indeterminate) {
            builder.setProgress(0, 0, true)
        } else {
            if (total > Int.MAX_VALUE.toLong() || done > Int.MAX_VALUE.toLong()) {
                val percent = if (total > 0L) ((done * 100L) / total).toInt().coerceIn(0, 100) else 0
                builder.setProgress(100, percent, false)
            } else {
                builder.setProgress(total.toInt(), done.coerceAtMost(total).toInt(), false)
            }
        }
        val cancelIntent = Intent(ArchiveService.ACTION_CANCEL).setPackage(context.packageName)
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val cancelPending = PendingIntent.getBroadcast(context, 2, cancelIntent, pendingFlags)
        builder.addAction(
            android.R.drawable.ic_menu_close_clear_cancel,
            context.getString(R.string.archive_notif_cancel_all),
            cancelPending
        )
        return builder.build()
    }

    fun updateAggregateNotification(context: Context, foregroundStarted: Boolean) {
        if (!foregroundStarted) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        try {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(ArchiveService.NOTIFICATION_ID, buildAggregateNotification(context))
        } catch (e: Exception) {
            com.kerneldroid.karchiver.data.log.KLog.w("ArchiveNotifications", "Failed to update aggregate notification", e)
        }
    }

    fun postCompletionNotification(context: Context, spec: OpSpec, outcome: OpOutcome) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        ensureChannels(context)
        val title = TaskManager.tasks.value.firstOrNull { it.id == spec.taskId }?.title
            ?: spec.label
        val text = when (outcome) {
            is OpOutcome.Success -> context.getString(R.string.archive_completed)
            is OpOutcome.Cancelled -> context.getString(R.string.archive_status_cancelled)
            is OpOutcome.Failed -> context.getString(R.string.archive_failed_format, outcome.message)
        }
        val openIntent = Intent(context, MainActivity::class.java)
        openIntent.flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val contentPending = PendingIntent.getActivity(context, 0, openIntent, pendingFlags)
        val notification = NotificationCompat.Builder(context, ArchiveService.DONE_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification_archive)
            .setContentIntent(contentPending)
            .setAutoCancel(true)
            .setOngoing(false)
            .setOnlyAlertOnce(true)
            .build()
        try {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val notificationId = 1000 + (spec.taskId % 100000L).toInt()
            manager.notify(notificationId, notification)
        } catch (e: Exception) {
            com.kerneldroid.karchiver.data.log.KLog.w("ArchiveNotifications", "Failed to post completion notification for task ${spec.taskId}", e)
        }
    }
}
