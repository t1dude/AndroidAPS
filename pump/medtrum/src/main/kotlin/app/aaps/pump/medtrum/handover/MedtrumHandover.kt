package app.aaps.pump.medtrum.handover

import app.aaps.core.interfaces.handover.LoanRefusal
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.pump.BolusProgressData
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.pump.medtrum.MedtrumPlugin
import app.aaps.pump.medtrum.MedtrumPump
import app.aaps.pump.medtrum.code.ConnectionState
import app.aaps.pump.medtrum.comm.enums.MedtrumPumpState
import app.aaps.pump.medtrum.handover.MedtrumSession.Companion.writeTo
import app.aaps.pump.medtrum.keys.MedtrumBooleanNonKey
import app.aaps.pump.medtrum.keys.MedtrumIntNonKey
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * AAPS on watch, Medtrum: the patch session moves between the phone and the watch.
 *
 * A Medtrum session has no rolling keys (the key comes from the serial), so the other device can carry on with
 * the same values. What must travel is the history position. When this device already has every record the other
 * one made, it goes on from the other device's position. Otherwise (Take Back from a lost watch, a record missing)
 * it reads the patch history again from where it was when it released the patch: it gets every record the other
 * device made from the patch itself, each keyed by its pump id, so nothing twice.
 *
 * Only one device may talk to the patch. [release] sets [MedtrumBooleanNonKey.SessionMovedAway] before anything
 * else: from then on the transport refuses every connection and the plugin reports no active patch.
 *
 * Another controller: see [MedtrumPump.otherControllerAt].
 */
@SingleIn(AppScope::class)
@Inject
class MedtrumHandover(
    private val aapsLogger: AAPSLogger,
    private val preferences: Preferences,
    private val dateUtil: DateUtil,
    private val medtrumPump: MedtrumPump,
    private val bolusProgressData: BolusProgressData,
    // Lazy: the plugin owns this class
    private val medtrumPlugin: Lazy<MedtrumPlugin>
) {

    private val _released = MutableStateFlow(preferences.get(MedtrumBooleanNonKey.SessionMovedAway))
    val released: StateFlow<Boolean> = _released.asStateFlow()

    fun releaseRefusal(): LoanRefusal? = when {
        medtrumPump.pumpSN == 0L                                                                                -> LoanRefusal.PUMP_NOT_RUNNING
        medtrumPump.pumpState !in MedtrumPumpState.ACTIVE..MedtrumPumpState.ACTIVE_ALT                          -> LoanRefusal.PUMP_NOT_RUNNING
        preferences.get(MedtrumBooleanNonKey.SessionMovedAway)                                                  -> LoanRefusal.BUSY
        bolusProgressData.state.value != null || !medtrumPump.bolusDone                                       -> LoanRefusal.PUMP_BUSY
        medtrumPump.connectionState == ConnectionState.CONNECTING                                               -> LoanRefusal.PUMP_BUSY
        else                                                                                                    -> null
    }

    /**
     * Stops talking to the patch and returns the session. The history position is kept, so [take] reads the patch
     * history again from here. The basal the patch reported last goes along, so the other device knows what runs.
     */
    fun release(): String? {
        if (medtrumPump.pumpSN == 0L) return null
        // First: from here no connection and no command
        preferences.put(MedtrumBooleanNonKey.SessionMovedAway, true)
        _released.value = true
        preferences.put(MedtrumIntNonKey.SyncedSequenceAtMoveOut, medtrumPump.syncedSequenceNumber)
        medtrumPump.takenInSerial = null
        medtrumPlugin.value.getService()?.disconnect("AAPS on watch: patch released")
        val extras = HandoverExtras(basalStatus = medtrumPump.basalStatus(readAt = medtrumPump.lastConnection))
        val session = MedtrumSession.read(preferences, dateUtil.now()).withExtras(extras)
        aapsLogger.info(LTag.PUMP, "AAPS on watch: patch ${session.serial.toString(16)} released at history record ${medtrumPump.syncedSequenceNumber}")
        return session.toText()
    }

    /**
     * Takes the patch: with the other device's [session], or with null this device's own (Take Back). The history is
     * read again from this device's own position at its release, unless [recordsComplete].
     */
    fun take(session: String?, recordsComplete: Boolean = false): Boolean {
        val readFrom = preferences.get(MedtrumIntNonKey.SyncedSequenceAtMoveOut)
        if (session != null) {
            val parsed = MedtrumSession.parse(session)
            if (parsed == null || parsed.serial == 0L) {
                aapsLogger.error(LTag.PUMP, "AAPS on watch: the patch session can not be read")
                return false
            }
            // Before the serial is written: the driver resets a patch whose serial changes, unless it is this one
            medtrumPump.takenInSerial = parsed.serial
            parsed.writeTo(preferences)
            preferences.put(MedtrumBooleanNonKey.SessionMovedAway, false)
            medtrumPump.loadVarsFromSP()
            medtrumPump.loadUserSettingsFromSP()
            parsed.extras.basalStatus?.let { status ->
                medtrumPump.handleBasalStatusUpdate(status.type, status.rate, status.sequence, status.patchId, status.startTime, status.readAt)
            }
            aapsLogger.info(LTag.PUMP, "AAPS on watch: patch ${parsed.serial.toString(16)} taken, exported ${dateUtil.dateAndTimeString(parsed.exportedAt)}")
        } else {
            if (medtrumPump.pumpSN == 0L) return false
            preferences.put(MedtrumBooleanNonKey.SessionMovedAway, false)
            medtrumPump.loadVarsFromSP()
            aapsLogger.info(LTag.PUMP, "AAPS on watch: patch ${medtrumPump.pumpSN.toString(16)} taken back with this device's own session")
        }
        _released.value = false
        medtrumPump.startTakeWindow(dateUtil.now())
        if (session != null && recordsComplete) {
            preferences.put(MedtrumIntNonKey.SyncedSequenceAtMoveOut, -1)
            aapsLogger.info(LTag.PUMP, "AAPS on watch: all records are here, the patch history goes on after record ${medtrumPump.syncedSequenceNumber}")
        } else readHistoryAgain(readFrom)
        return true
    }

    /**
     * The other device read the patch history too and moved the position on. Set back to where this device was
     * at its release, the next status read gets every record the other device made, from the patch itself.
     */
    private fun readHistoryAgain(readFrom: Int) {
        preferences.put(MedtrumIntNonKey.SyncedSequenceAtMoveOut, -1)
        if (readFrom < 0 || readFrom >= medtrumPump.syncedSequenceNumber) return
        aapsLogger.info(LTag.PUMP, "AAPS on watch: the patch history from record ${readFrom + 1} is read again (${medtrumPump.syncedSequenceNumber - readFrom} records)")
        medtrumPump.syncedSequenceNumber = readFrom
    }
}
