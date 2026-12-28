package app.aaps.wear.engine.alerts

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import app.aaps.core.interfaces.alerts.Alert
import app.aaps.core.interfaces.alerts.AlertPlatform
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.notifications.AlarmSound
import app.aaps.core.interfaces.resources.TextResolver
import app.aaps.implementation.alerts.AlertWakeReceiver
import app.aaps.wear.engine.R
import app.aaps.wear.engine.loan.LoanWatchActivity
import app.aaps.wear.engine.wakeAt
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn

/**
 * The engine's side of the alerts, in place of the phone's `AndroidAlertPlatform`.
 *
 * An alert that rings needs nothing here: the notification list sends it as `EventData.AlarmRinging`, and the watch app
 * shows it, vibrates and offers the answers, as for an alarm of the phone. A WARNING does not go that way: it gets a
 * notification here ([chime]). The watch has no alarm screen.
 */
@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
@Inject
class WatchAlertPlatform(
    private val context: Context,
    private val rh: TextResolver,
    private val aapsLogger: AAPSLogger
) : AlertPlatform {

    private val alarmManager get() = context.getSystemService(AlarmManager::class.java)
    private val notificationManager get() = context.getSystemService(NotificationManager::class.java)

    override val canVibrate: Boolean = true

    override fun showAlarmScreen(alert: Alert, vibrate: Boolean) = Unit

    override fun chime(alert: Alert, sound: AlarmSound, ringtoneUri: String?, vibrateOnly: Boolean, breakThroughDnd: Boolean) {
        notificationManager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.engine_warnings_channel), NotificationManager.IMPORTANCE_HIGH).apply { enableVibration(true) }
        )
        val open = PendingIntent.getActivity(context, 0, Intent(context, LoanWatchActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val text = alert.text?.let { rh.gs(it) }.orEmpty()
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(context.applicationInfo.icon)
            .setContentTitle(alert.notificationTitle ?: rh.gs(alert.title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        notificationManager.notify(NOTIFICATION_ID_OFFSET + code(alert.source, alert.key), notification)
    }

    override fun snoozed(alert: Alert, until: Long) = alarmManager.wakeAt(until, wakeIntent(alert.source, alert.key))

    override fun withdrawn(source: String, key: String) {
        notificationManager.cancel(NOTIFICATION_ID_OFFSET + code(source, key))
        alarmManager.cancel(wakeIntent(source, key))
    }

    override fun book(alert: Alert, at: Long, ring: Boolean): Boolean {
        if (!alarmManager.canScheduleExactAlarms()) {
            aapsLogger.warn(LTag.NOTIFICATION, "Exact alarms not allowed - alert ${alert.source}/${alert.key} not booked")
            return false
        }
        alarmManager.wakeAt(at, bookingIntent(alert.source, alert.key))
        return true
    }

    override fun unbook(source: String, key: String) = alarmManager.cancel(bookingIntent(source, key))

    private fun wakeIntent(source: String, key: String): PendingIntent = receiverIntent(source, key, action = null)

    /** Its own action, so the booking and the silence of one alert do not replace each other. */
    private fun bookingIntent(source: String, key: String): PendingIntent = receiverIntent(source, key, AlertWakeReceiver.ACTION_BOOKING)

    private fun receiverIntent(source: String, key: String, action: String?): PendingIntent = PendingIntent.getBroadcast(
        context, code(source, key),
        Intent(context, AlertWakeReceiver::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun code(source: String, key: String): Int = "$source/$key".hashCode() and 0xFFFF

    private companion object {

        const val CHANNEL_ID = "AndroidAPS-EngineWarnings"

        /** Above every other notification id of the watch app. */
        const val NOTIFICATION_ID_OFFSET = 1_000_000
    }
}
