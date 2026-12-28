package app.aaps.wear.engine

import android.app.AlarmManager
import android.app.PendingIntent

/**
 * Wakes the watch at [atMillis]. Exact when the user allows it: the call throws otherwise. Without it Android may be
 * some minutes late, which is better than no alarm.
 */
internal fun AlarmManager.wakeAt(atMillis: Long, intent: PendingIntent) {
    if (canScheduleExactAlarms()) setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, intent)
    else setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, intent)
}
