package app.aaps.wear.watchdirect

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.wear.R
import app.aaps.wear.alarm.AlarmVibration
import app.aaps.wear.di.WearScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn

/**
 * The low glucose alarm that the watch raises by itself with direct-to-watch, while the phone is away: a notification
 * with a Silence button, and a vibration that can wake the wearer at night. [WatchDirect] decides when. The alarms of
 * the phone come another way, see [app.aaps.wear.alarm.PhoneAlarmWatch].
 *
 * The channel itself neither sounds nor vibrates, so the length is exactly the one asked for, see [AlarmVibration].
 *
 * Silence (the button, or a swipe) stays on the watch: the phone does not know of this alarm. The alarm comes again
 * while the glucose stays low, see [WatchDirectReadings.shouldRaise].
 *
 * Adapted from `CgmAlarmWear` in nightscout/AndroidAPS pull request 5397 by t1dude (commit
 * `bec1b16ba20`), see the NOTICE file of this module.
 */
@SingleIn(WearScope::class)
@Inject
class WatchLowAlarm(
    private val context: Context,
    private val aapsLogger: AAPSLogger,
    private val alarmVibration: AlarmVibration
) {

    private val notificationManager get() = context.getSystemService(NotificationManager::class.java)

    /** Shows the alarm and vibrates. A low that got deeper takes the place of the one shown. */
    fun show(urgent: Boolean, title: String, message: String) {
        aapsLogger.debug(LTag.WEAR, "Low alarm of the watch: urgent=$urgent")
        notificationManager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.watch_direct_low_channel), NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null)
                enableVibration(false)
            }
        )
        val silence = silenceIntent()
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_icon)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(false)
            .setDeleteIntent(silence)
            .addAction(R.drawable.ic_icon_snooze, context.getString(R.string.phone_alarm_silence), silence)
            .build()
        try {
            notificationManager.notify(NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            aapsLogger.error(LTag.WEAR, "Low alarm notification not allowed", e)
        }
        alarmVibration.start(if (urgent) URGENT_VIBRATION_S else LOW_VIBRATION_S, urgent)
    }

    /** The wearer silenced it, or it is over. Our own cancel does not fire the delete intent. */
    fun remove() {
        notificationManager.cancel(NOTIFICATION_ID)
        alarmVibration.stop()
    }

    private fun silenceIntent(): PendingIntent =
        PendingIntent.getBroadcast(
            context, NOTIFICATION_ID,
            Intent(context, WatchLowAlarmReceiver::class.java).setAction(WatchLowAlarmReceiver.ACTION_SILENCE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    companion object {

        private const val CHANNEL_ID = "AndroidAPS-WatchLowAlarm"

        /** Clear of the ids the other watch notifications use. */
        private const val NOTIFICATION_ID = 7700

        /** About 10 s for an urgent low and 5 s for a low. */
        private const val URGENT_VIBRATION_S = 10
        private const val LOW_VIBRATION_S = 5
    }
}
