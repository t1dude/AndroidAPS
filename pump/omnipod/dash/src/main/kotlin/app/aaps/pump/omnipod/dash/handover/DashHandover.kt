package app.aaps.pump.omnipod.dash.handover

import app.aaps.core.interfaces.handover.LoanRefusal
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.pump.BolusProgressData
import app.aaps.pump.omnipod.common.bledriver.comm.OmnipodBleManager
import app.aaps.pump.omnipod.common.bledriver.pod.definition.PodConstants
import app.aaps.pump.omnipod.common.bledriver.pod.state.OmnipodDashPodStateManager
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn

/**
 * AAPS on watch, Omnipod Dash: the pod session moves between phone and watch.
 *
 * The session is the pod state (LTK, the EAP-AKA counter, the pod's own state). After the other device talked to
 * the pod its counter is ahead of this device's copy: the hand back brings the newer one. A Take Back goes on with
 * this device's own older copy, and the pod asks it to resynchronize once, which the guard expects.
 *
 * A pod has no history to read back, so the other device's insulin comes back as records (the record batches and
 * the hand back), and at a Take Back the phone checks the pod's delivered total against them (the audit).
 */
@SingleIn(AppScope::class)
@Inject
class DashHandover(
    private val aapsLogger: AAPSLogger,
    private val podStateManager: OmnipodDashPodStateManager,
    private val bleManager: OmnipodBleManager,
    private val bolusProgressData: BolusProgressData,
    val guard: DashLoanGuard
) {

    fun releaseRefusal(bolusDeliveryInProgress: Boolean): LoanRefusal? = when {
        !podStateManager.isActivationCompleted || podStateManager.isPodKaput || podStateManager.isSuspended -> LoanRefusal.PUMP_NOT_RUNNING
        podStateManager.isLentAway                                                                           -> LoanRefusal.BUSY
        podStateManager.activeCommand != null                                                                -> LoanRefusal.DELIVERY_UNCERTAIN
        bolusDeliveryInProgress || bolusProgressData.state.value != null                                     -> LoanRefusal.PUMP_BUSY
        else                                                                                                 -> null
    }

    /** Stops talking to the pod (saved with the pod state, so it holds after a restart) and returns the session. */
    fun release(): String? {
        if (!podStateManager.isActivationCompleted) return null
        podStateManager.isLentAway = true
        bleManager.closeLink()
        aapsLogger.info(LTag.PUMP, "AAPS on watch: pod released, EAP SQN ${podStateManager.eapAkaSequenceNumber}")
        return podStateManager.exportForHandover()
    }

    fun take(session: String?): Boolean {
        if (session != null) {
            if (!podStateManager.importFromHandover(session)) return false
            aapsLogger.info(LTag.PUMP, "AAPS on watch: pod taken from the other device, EAP SQN ${podStateManager.eapAkaSequenceNumber}")
        } else {
            if (!podStateManager.isActivationCompleted) return false
            podStateManager.isLentAway = false
            aapsLogger.info(LTag.PUMP, "AAPS on watch: pod taken back with this device's own session")
        }
        guard.onTake()
        return true
    }

    /** What the pod says it gave since its activation. */
    fun deliveredInsulin(): Double? = podStateManager.pulsesDelivered?.let { it * PodConstants.POD_PULSE_BOLUS_UNITS }
}
