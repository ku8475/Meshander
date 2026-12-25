package com.meshand.app.data.flight

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.meshand.app.MainActivity
import com.meshand.app.R

/**
 * Android notification presenter for BH-03 flight warnings.
 *
 * Uses stable string tags ([PresentedAlert.incidentKey]) so retries after restart update the
 * exact same incident notification, and publishes a grouped summary naming all active tags
 * during a 90-tag burst. Posting success never claims actual on-screen visibility.
 */
class AndroidWarningPresenter(
    context: Context,
    private val clock: CalibratedClock,
    private val logger: FlightLogger = NOOP_FLIGHT_LOGGER,
) : WarningPresenter {
    private val appContext = context.applicationContext
    private val manager = NotificationManagerCompat.from(appContext)

    init {
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_HIGH)
                .setName("Bloodhound flight warnings")
                .setDescription("High-priority stale, no-fix, outside, and clock warnings for active flights")
                .setVibrationEnabled(true)
                .build(),
        )
    }

    override fun present(alert: PresentedAlert, activeBurst: List<PresentedAlert>): PresentResult {
        if (!manager.areNotificationsEnabled()) {
            logger.log('W', "Notifications disabled by user; warning not posted: ${alert.incidentKey}", null)
            return PresentResult(
                state = NotificationPostState.DISABLED_BY_USER,
                detail = "System notifications disabled for app",
            )
        }
        val groupKey = "bh_warnings_${alert.waveId}_${alert.stationId}"
        val contentIntent = PendingIntent.getActivity(
            appContext,
            alert.incidentKey.hashCode(),
            Intent(appContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_OPEN_FLIGHTS, true)
                .putExtra(EXTRA_FLIGHT_WAVE_ID, alert.waveId)
                .putExtra(EXTRA_FLIGHT_STATION_ID, alert.stationId)
                .putExtra(EXTRA_FLIGHT_INCIDENT_KEY, alert.incidentKey)
                .putExtra(EXTRA_FLIGHT_NODE_ID, alert.warning.member.node)
                .putExtra(EXTRA_FLIGHT_ID, alert.warning.member.flight)
                .putExtra(EXTRA_FLIGHT_GROUP_SUMMARY, false),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val summaryIntent = PendingIntent.getActivity(
            appContext,
            "summary|$groupKey".hashCode(),
            Intent(appContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_OPEN_FLIGHTS, true)
                .putExtra(EXTRA_FLIGHT_WAVE_ID, alert.waveId)
                .putExtra(EXTRA_FLIGHT_STATION_ID, alert.stationId)
                .putExtra(EXTRA_FLIGHT_GROUP_SUMMARY, true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_mesh)
            .setContentTitle(alert.title)
            .setContentText(alert.detail)
            .setStyle(NotificationCompat.BigTextStyle().bigText(alert.detail))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setGroup(groupKey)
            .setAutoCancel(false)
            .setOnlyAlertOnce(false)
            .setContentIntent(contentIntent)
            .build()

        val summaryLines = FlightWarningFormatter.formatBurstSummary(activeBurst)
        val inbox = NotificationCompat.InboxStyle()
            .setBigContentTitle("${activeBurst.size} Bloodhound flight warning(s)")
            .setSummaryText("${alert.stationId} · ${alert.waveId}")
        for (item in activeBurst) {
            inbox.addLine("${item.displayName}: ${item.title}")
        }
        val summary = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_mesh)
            .setContentTitle("${activeBurst.size} active flight warning(s)")
            .setContentText(summaryLines)
            .setStyle(inbox)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setGroup(groupKey)
            .setGroupSummary(true)
            .setContentIntent(summaryIntent)
            .build()

        return try {
            manager.notify(alert.incidentKey, INCIDENT_NOTIFICATION_ID, notification)
            manager.notify("summary|$groupKey", SUMMARY_NOTIFICATION_ID, summary)
            PresentResult(
                state = NotificationPostState.POSTED,
                postedAtUtc = clock.nowUtcMs(),
                detail = "Posted to NotificationManager (visibility unconfirmed)",
            )
        } catch (e: SecurityException) {
            logger.log('W', "Notification permission denied for ${alert.incidentKey}", e)
            PresentResult(
                state = NotificationPostState.PERMISSION_DENIED,
                detail = e.message ?: "POST_NOTIFICATIONS denied",
            )
        } catch (e: Exception) {
            logger.log('E', "Failed to post notification for ${alert.incidentKey}", e)
            PresentResult(
                state = NotificationPostState.POST_FAILED,
                detail = e.message ?: e::class.simpleName,
            )
        }
    }

    override fun clear(incidentKey: String) {
        manager.cancel(incidentKey, INCIDENT_NOTIFICATION_ID)
    }

    companion object {
        const val CHANNEL_ID = "bloodhound_flight_warnings"
        const val EXTRA_OPEN_FLIGHTS = "com.meshand.app.OPEN_FLIGHTS"
        const val EXTRA_FLIGHT_WAVE_ID = "com.meshand.app.FLIGHT_WAVE_ID"
        const val EXTRA_FLIGHT_STATION_ID = "com.meshand.app.FLIGHT_STATION_ID"
        const val EXTRA_FLIGHT_INCIDENT_KEY = "com.meshand.app.FLIGHT_INCIDENT_KEY"
        const val EXTRA_FLIGHT_NODE_ID = "com.meshand.app.FLIGHT_NODE_ID"
        const val EXTRA_FLIGHT_ID = "com.meshand.app.FLIGHT_ID"
        const val EXTRA_FLIGHT_GROUP_SUMMARY = "com.meshand.app.FLIGHT_GROUP_SUMMARY"
        private const val INCIDENT_NOTIFICATION_ID = 310_001
        private const val SUMMARY_NOTIFICATION_ID = 310_000
    }
}
