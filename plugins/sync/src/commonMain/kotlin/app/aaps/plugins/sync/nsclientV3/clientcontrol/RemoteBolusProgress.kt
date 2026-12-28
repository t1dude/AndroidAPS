package app.aaps.plugins.sync.nsclientV3.clientcontrol

import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.pump.BolusProgressData
import app.aaps.core.interfaces.pump.PumpInsulin
import app.aaps.core.keys.interfaces.TextRef
import app.aaps.core.nssdk.localmodel.clientcontrol.ProgressEnvelope
import app.aaps.core.nssdk.localmodel.clientcontrol.ProgressPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Shows a bolus that runs on another device: drives this device's own [BolusProgressData], so the progress dialog
 * lights up as for a local bolus. The caller drops a late or doubled frame. Not thread safe: one caller at a time.
 */
internal class RemoteBolusProgress(
    private val bolusProgressData: BolusProgressData,
    private val aapsLogger: AAPSLogger,
    private val appScope: CoroutineScope
) {

    private var watchdogJob: Job? = null

    fun show(frame: ProgressEnvelope) {
        when (frame.phase) {
            ProgressPhase.Active   -> {
                if (bolusProgressData.state.value == null) bolusProgressData.start(frame.insulin, isSMB = false)
                bolusProgressData.updateProgress(frame.percent, TextRef.Literal(frame.status), PumpInsulin(frame.delivered))
                bolusProgressData.enableStopDelivery(frame.stopDeliveryEnabled)
                armWatchdog()
            }

            ProgressPhase.Complete -> {
                cancelWatchdog()
                // The last values. The Active frames are throttled to one per second, so the last delivered amount
                // often comes only here; without it the dialog ends on the amount before.
                bolusProgressData.updateProgress(frame.percent, TextRef.Literal(frame.status), PumpInsulin(frame.delivered))
                bolusProgressData.completeAndAutoClear()
            }

            ProgressPhase.Cleared  -> {
                cancelWatchdog()
                bolusProgressData.clear()
            }
        }
    }

    /**
     * (Re)start the progress-stall watchdog after a fresh frame. If [WATCHDOG_MS] passes with no further frame, the
     * dialog is flagged stalled, so it can offer a manual dismiss instead of hanging on a last frame that will never
     * arrive. A false trigger self-heals: the next frame clears the flag (see [BolusProgressData.updateProgress]).
     */
    private fun armWatchdog() {
        // Capture the generation now so a late fire can't flag a newer bolus (markStalled re-checks it).
        val expectedGeneration = bolusProgressData.currentGeneration
        watchdogJob?.cancel()
        watchdogJob = appScope.launch {
            delay(WATCHDOG_MS)
            aapsLogger.debug(LTag.NSCLIENT, "ClientControl: progress watchdog fired — marking bolus dialog stalled")
            bolusProgressData.markStalled(expectedGeneration)
        }
    }

    private fun cancelWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = null
    }

    companion object {

        // The sender streams ~1 frame/s while a bolus runs, so this much silence means the stream stalled.
        const val WATCHDOG_MS = 30_000L
    }
}
