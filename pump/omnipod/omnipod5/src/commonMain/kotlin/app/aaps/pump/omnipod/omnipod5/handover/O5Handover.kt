package app.aaps.pump.omnipod.omnipod5.handover

import app.aaps.core.interfaces.handover.LoanRefusal
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.pump.BolusProgressData
import app.aaps.pump.omnipod.common.bledriver.pod.definition.PodConstants
import app.aaps.pump.omnipod.omnipod5.bledriver.comm.O5BleManager
import app.aaps.pump.omnipod.omnipod5.bledriver.comm.pair.O5RegistrationData
import app.aaps.pump.omnipod.omnipod5.bledriver.pod.security.SecureO5RegistrationStorage
import app.aaps.pump.omnipod.omnipod5.bledriver.pod.state.O5PodStateManager
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * AAPS on watch, Omnipod 5: the pod session moves between phone and watch, as for Dash (see `DashHandover`), plus the
 * O5 registration (the controller's credentials). That is encrypted with the Android Keystore key of the device it
 * was imported on, which never leaves that device. So it goes in plain text inside the session, over the encrypted
 * Wear data layer only, and the receiver encrypts it again with its own key.
 */
@SingleIn(AppScope::class)
@Inject
class O5Handover(
    private val aapsLogger: AAPSLogger,
    private val podStateManager: O5PodStateManager,
    private val bleManager: O5BleManager,
    private val registrationStorage: SecureO5RegistrationStorage,
    private val bolusProgressData: BolusProgressData,
    val guard: O5LoanGuard
) {

    /** The session as it travels: the pod state and the registration, both as text. */
    @Serializable
    private data class Session(val podState: String, val registration: String? = null, val controllerId: Long? = null)

    fun releaseRefusal(bolusDeliveryInProgress: Boolean): LoanRefusal? = when {
        !podStateManager.isActivationCompleted || podStateManager.isPodKaput || podStateManager.isSuspended -> LoanRefusal.PUMP_NOT_RUNNING
        podStateManager.isLentAway                                                                           -> LoanRefusal.BUSY
        podStateManager.pendingDoseCommand != null                                                           -> LoanRefusal.DELIVERY_UNCERTAIN
        bolusDeliveryInProgress || bolusProgressData.state.value != null                                     -> LoanRefusal.PUMP_BUSY
        else                                                                                                 -> null
    }

    /** Without the certificate the pod was paired with, the other device can not open a connection to the pod. */
    fun lendRefusal(): LoanRefusal? =
        if (podStateManager.controllerId?.let { O5RegistrationData.contains(it) } == true) null else LoanRefusal.PUMP_CERTIFICATE_MISSING

    fun release(): String? {
        if (!podStateManager.isActivationCompleted) return null
        val controllerId = podStateManager.controllerId
        val registration = controllerId?.let { registrationStorage.exportForHandover(it) }
        podStateManager.isLentAway = true
        bleManager.closeLink()
        aapsLogger.info(LTag.PUMP, "AAPS on watch: O5 pod released, EAP SQN ${podStateManager.eapAkaSequenceNumber}, registration ${registration != null}")
        return Json.encodeToString(Session.serializer(), Session(podStateManager.exportForHandover(), registration, controllerId))
    }

    fun take(session: String?): Boolean {
        if (session != null) {
            val parsed = try {
                Json.decodeFromString(Session.serializer(), session)
            } catch (ex: Exception) {
                aapsLogger.error(LTag.PUMP, "AAPS on watch: the O5 session can not be read", ex)
                return false
            }
            // The registration first: the pod state alone can not open a session
            parsed.registration?.let { if (!registrationStorage.importFromHandover(it)) return false }
            if (parsed.controllerId == null || !O5RegistrationData.contains(parsed.controllerId)) {
                aapsLogger.error(LTag.PUMP, "AAPS on watch: the O5 pod is not taken, its certificate is not on this device")
                return false
            }
            if (!podStateManager.importFromHandover(parsed.podState)) return false
            aapsLogger.info(LTag.PUMP, "AAPS on watch: O5 pod taken from the other device, EAP SQN ${podStateManager.eapAkaSequenceNumber}")
        } else {
            if (!podStateManager.isActivationCompleted) return false
            podStateManager.isLentAway = false
            aapsLogger.info(LTag.PUMP, "AAPS on watch: O5 pod taken back with this device's own session")
        }
        guard.onTake()
        return true
    }

    fun deliveredInsulin(): Double? = podStateManager.totalPulsesDelivered?.let { it * PodConstants.POD_PULSE_BOLUS_UNITS }
}
