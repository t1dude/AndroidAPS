package app.aaps.core.interfaces.alerts

import app.aaps.core.keys.IntNonKey
import app.aaps.core.keys.interfaces.Preferences

/** How long the watch vibrates for the BG alarms: the user's choice on this phone for each card of the BG alarms screen. */
object WatchVibration {

    /** The watch vibrates as for every alarm. */
    const val DEFAULT = 0

    /** What the user can choose, in seconds. */
    val CHOICES: List<Int> = listOf(DEFAULT, 3, 5, 7)

    /** Where the choice for [setting] is stored. Null: it has none, only the BG alarms do. */
    fun keyFor(setting: AlertSetting): IntNonKey? = when (setting) {
        BgAlert.URGENT_LOW  -> IntNonKey.BgUrgentLowWatchVibration
        AlertGroup.BG_LOWS  -> IntNonKey.BgLowsWatchVibration
        AlertGroup.BG_HIGHS -> IntNonKey.BgHighsWatchVibration
        BgAlert.STALE       -> IntNonKey.BgMissedReadingsWatchVibration
        else                -> null
    }

    /** The seconds for an alert of [kind]: those of its group, or of the kind when it has none. */
    fun secondsFor(kind: AlertKind, preferences: Preferences): Int =
        keyFor(kind.group ?: kind)?.let { preferences.get(it) }?.takeIf { it in CHOICES } ?: DEFAULT
}
