package app.aaps.wear.engine.loan

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import app.aaps.core.interfaces.handover.LoanStopReason
import app.aaps.wear.engine.R
import app.aaps.wear.engine.wakeAt

/**
 * The watch's alarms of a loan (AAPS on watch). The watch has no critical alerts: they are notifications that
 * vibrate, and can not be snoozed.
 *
 * "Not looping" is set ahead, as an exact alarm, so it goes off even when the app never wakes again: at 20 minutes
 * after the last good loop, then every 20 minutes until 120. Each good loop moves it on ([onGoodLoop]). It is set
 * as the watch saves `Holding`, before the first loop, and stays while the watch stopped: then nobody doses.
 *
 * "The phone did not take the pump" goes off a minute after End, then every 5 minutes, until the phone has the pump.
 */
object LoanAlarms {

    private const val CHANNEL_ID = "AndroidAPS-LoanAlarms"

    // Clear of the companion's (1, 2, 556677, 7700..7971) and the engine's (7980) notification ids
    private const val NOT_LOOPING_ID = 7990
    internal const val CANT_REACH_PUMP_ID = 7991
    private const val BATTERY_ID = 7992
    private const val STOPPED_ID = 7993
    internal const val HAND_BACK_LATE_ID = 7994

    private const val STEP_MINUTES = 20
    private const val LAST_MINUTES = 120
    private const val EXTRA_MINUTES = "minutes"
    private const val EXTRA_HAND_BACK = "hand_back"
    const val HAND_BACK_LATE_MS = 60_000L
    private const val HAND_BACK_AGAIN_MS = 5 * 60_000L

    fun arm(context: Context, lastGoodLoop: Long) {
        schedule(context, lastGoodLoop + STEP_MINUTES * 60_000L, STEP_MINUTES)
        cancelNotification(context, NOT_LOOPING_ID)
        disarmHandBackLate(context)
    }

    fun armHandBackLate(context: Context, now: Long) =
        context.getSystemService(AlarmManager::class.java).wakeAt(now + HAND_BACK_LATE_MS, pendingHandBack(context))

    /** The phone did not take the pump: show it, and again later. */
    fun handBackLate(context: Context) {
        notify(context, HAND_BACK_LATE_ID, context.getString(R.string.loan_alarm_not_looping), context.getString(R.string.loan_hand_back_late))
        context.getSystemService(AlarmManager::class.java).wakeAt(System.currentTimeMillis() + HAND_BACK_AGAIN_MS, pendingHandBack(context))
    }

    private fun disarmHandBackLate(context: Context) {
        context.getSystemService(AlarmManager::class.java).cancel(pendingHandBack(context))
        cancelNotification(context, HAND_BACK_LATE_ID)
    }

    fun onGoodLoop(context: Context, at: Long) = arm(context, at)

    fun disarm(context: Context) {
        context.getSystemService(AlarmManager::class.java).cancel(pending(context, 0))
        cancelNotification(context, NOT_LOOPING_ID)
        cancelNotification(context, CANT_REACH_PUMP_ID)
        cancelNotification(context, BATTERY_ID)
        disarmHandBackLate(context)
    }

    /** The alarm went off [minutes] after the last good loop: show it, and set the next one. */
    internal fun onAlarm(context: Context, minutes: Int) {
        notify(context, NOT_LOOPING_ID, context.getString(R.string.loan_alarm_not_looping), context.getString(R.string.loan_alarm_not_looping_text, minutes))
        if (minutes < LAST_MINUTES) schedule(context, System.currentTimeMillis() + STEP_MINUTES * 60_000L, minutes + STEP_MINUTES)
    }

    fun cantReachPump(context: Context, show: Boolean) {
        if (show) notify(context, CANT_REACH_PUMP_ID, context.getString(R.string.loan_alarm_cant_reach_pump), context.getString(R.string.loan_alarm_cant_reach_pump_text))
        else cancelNotification(context, CANT_REACH_PUMP_ID)
    }

    fun batteryLow(context: Context, critical: Boolean) =
        if (critical) notify(context, BATTERY_ID, context.getString(R.string.loan_alarm_battery_critical), context.getString(R.string.loan_alarm_battery_critical_text))
        else notify(context, BATTERY_ID, context.getString(R.string.loan_alarm_battery_low), context.getString(R.string.loan_alarm_battery_low_text))

    fun stopped(context: Context, reason: LoanStopReason) =
        notify(context, STOPPED_ID, context.getString(R.string.loan_stopped), context.getString(R.string.loan_two_lines, context.getString(stopText(reason)), context.getString(R.string.loan_no_pump_fallback)))

    fun clearStopped(context: Context) = cancelNotification(context, STOPPED_ID)

    fun stopText(reason: LoanStopReason): Int = when (reason) {
        LoanStopReason.REVOKED           -> R.string.loan_stop_revoked
        LoanStopReason.OTHER_CONTROLLER  -> R.string.loan_stop_other_controller
        LoanStopReason.RESUME_TOO_LATE   -> R.string.loan_stop_resume_too_late
        LoanStopReason.TAKE_FAILED       -> R.string.loan_stop_take_failed
        LoanStopReason.STATE_UNREADABLE  -> R.string.loan_stop_state_unreadable
        LoanStopReason.HAND_BACK_LATE    -> R.string.loan_hand_back_late
    }

    private fun schedule(context: Context, at: Long, minutes: Int) {
        context.getSystemService(AlarmManager::class.java).wakeAt(at, pending(context, minutes))
    }

    /** One pending intent, whatever the minutes: a new one replaces the one set before. */
    private fun pending(context: Context, minutes: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context, 0, Intent(context, LoanAlarmReceiver::class.java).putExtra(EXTRA_MINUTES, minutes),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun pendingHandBack(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context, 1, Intent(context, LoanAlarmReceiver::class.java).putExtra(EXTRA_HAND_BACK, true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun notify(context: Context, id: Int, title: String, text: String) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.loan_channel_alarms), NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 800, 400, 800, 400, 800)
            }
        )
        val open = PendingIntent.getActivity(context, id, Intent(context, LoanWatchActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(context.applicationInfo.icon)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVibrate(longArrayOf(0, 800, 400, 800, 400, 800))
            .setContentIntent(open)
            .setOngoing(id == STOPPED_ID)
            .build()
        manager.notify(id, notification)
    }

    private fun cancelNotification(context: Context, id: Int) = context.getSystemService(NotificationManager::class.java).cancel(id)

    /** The alarms set ahead, see [LoanAlarms]. */
    class LoanAlarmReceiver : BroadcastReceiver() {

        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getBooleanExtra(EXTRA_HAND_BACK, false)) {
                val job = WatchLoan.onHandBackLate() ?: return
                val pending = goAsync()
                job.invokeOnCompletion { pending?.finish() }
            } else onAlarm(context, intent.getIntExtra(EXTRA_MINUTES, STEP_MINUTES))
        }
    }
}
