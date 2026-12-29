package app.aaps.wear.engine.loan

import android.content.Context
import app.aaps.core.interfaces.pump.BolusProgressData
import app.aaps.core.interfaces.pump.BolusProgressState
import app.aaps.core.interfaces.rx.weardata.EventData
import app.aaps.core.keys.BooleanKey
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.wear.engine.R
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn

/**
 * AAPS on watch: shows on the watch how a bolus of the engine runs, and how it ended. On the phone the wear plugin does
 * this, and the engine does not run that one. Without it the watch showed 0 % for a bolus the pump gave in full.
 */
@SingleIn(AppScope::class)
@Inject
class WatchBolusProgress(
    private val context: Context,
    internal val bolusProgressData: BolusProgressData,
    private val preferences: Preferences
) {

    /** Runs until the scope ends. [show] gets each step for the watch's own screens. */
    suspend fun run(show: (EventData) -> Unit) {
        // The bolus on the screen, null when its end is shown
        var running: BolusProgressState? = null
        bolusProgressData.state.collect { state ->
            val last = running
            when {
                state == null                                                     -> {
                    if (last != null) show(if (last.isSMB) EventData.BolusProgress(100, "") else failed(last))
                    running = null
                }

                state.isSMB && !preferences.get(BooleanKey.WearNotifyOnSmb)       -> Unit

                state.percent < 100                                               -> {
                    show(EventData.BolusProgress(state.percent, context.getString(R.string.bolus_running, given(state), units(state.insulin))))
                    running = state
                }

                last != null                                                      -> {
                    show(
                        if (state.stopPressed) EventData.BolusProgress(100, context.getString(R.string.bolus_stopped, given(state), units(state.insulin)), problem = true)
                        else EventData.BolusProgress(100, context.getString(R.string.bolus_given, units(state.insulin)))
                    )
                    running = null
                }
            }
        }
    }

    private fun failed(last: BolusProgressState) =
        EventData.BolusProgress(100, context.getString(if (last.stopPressed) R.string.bolus_stopped else R.string.bolus_not_confirmed, given(last), units(last.insulin)), problem = true)

    private fun given(state: BolusProgressState): String = units(bolusProgressData.ch.fromPump(state.delivered, state.isPriming))

    private fun units(insulin: Double): String = context.getString(R.string.bolus_units, insulin)
}
