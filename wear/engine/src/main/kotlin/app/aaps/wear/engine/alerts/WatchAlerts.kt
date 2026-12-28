package app.aaps.wear.engine.alerts

import app.aaps.core.interfaces.notifications.AlarmSound
import app.aaps.core.interfaces.notifications.AlarmSoundPlayer
import app.aaps.core.interfaces.resources.TextResolver
import app.aaps.core.interfaces.ui.AndroidActivities
import app.aaps.core.interfaces.ui.UiInteraction
import app.aaps.core.ui.CoreUiStrings
import app.aaps.implementation.alerts.EatReminderAlarm
import app.aaps.wear.engine.loan.LoanWatchActivity
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlin.reflect.KClass

/** The watch app makes the sound of an alarm with its own notification (see [WatchAlertPlatform]), so nothing plays here. */
@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
@Inject
class WatchAlarmSoundPlayer : AlarmSoundPlayer {

    override fun play(sound: AlarmSound, ownerTag: String, breakThroughDnd: Boolean, ringtoneUri: String?) = Unit
    override fun vibrate(sound: AlarmSound, ownerTag: String) = Unit
    override fun stop(ownerTag: String) = Unit
}

/** The "time to eat" timer: the watch app shows the countdown and rings from the status it gets, the booked alert ends the timer. */
@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
@Inject
class WatchEatReminderAlarm(
    private val rh: TextResolver,
    private val uiInteraction: () -> UiInteraction
) : EatReminderAlarm {

    override fun schedule(startedAt: Long, endsAt: Long): Boolean {
        val title = rh.gs(CoreUiStrings.eat_reminder_title)
        return uiInteraction().scheduleEatReminderAlarm(endsAt, status = title, title = title)
    }

    override fun cancel() = uiInteraction().cancelScheduledAlarm(UiInteraction.KEY_EAT_REMINDER)
}

/** The engine has one screen. */
@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
@Inject
class WatchActivities : AndroidActivities {

    override val main: KClass<*> = LoanWatchActivity::class
    override val alarm: KClass<*> = LoanWatchActivity::class
}
