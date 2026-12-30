package app.aaps.pump.medtrum.handover

import org.mockito.kotlin.any
import app.aaps.core.keys.interfaces.StringPreferenceKey
import app.aaps.core.keys.interfaces.StringNonPreferenceKey
import app.aaps.core.interfaces.handover.LoanRefusal
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.core.interfaces.pump.TemporaryBasalStorage
import app.aaps.pump.medtrum.MedtrumPlugin
import app.aaps.pump.medtrum.MedtrumPump
import app.aaps.pump.medtrum.MedtrumTestBase
import app.aaps.pump.medtrum.comm.enums.BasalType
import app.aaps.pump.medtrum.comm.enums.MedtrumPumpState
import app.aaps.pump.medtrum.keys.MedtrumBooleanNonKey
import app.aaps.pump.medtrum.keys.MedtrumIntNonKey
import app.aaps.pump.medtrum.keys.MedtrumStringKey
import app.aaps.pump.medtrum.keys.MedtrumStringNonKey
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import kotlin.math.abs

/** AAPS on watch, Medtrum: the patch session moves between phone and watch, and another controller is found. */
class MedtrumHandoverTest : MedtrumTestBase() {

    @Mock lateinit var medtrumPlugin: MedtrumPlugin

    /** Kept in memory: a temp basal this device set is in it, one another controller set is not. */
    private val storage = object : TemporaryBasalStorage {
        val stored = mutableListOf<PumpSync.PumpState.TemporaryBasal>()
        override fun add(temporaryBasal: PumpSync.PumpState.TemporaryBasal) {
            stored += temporaryBasal
        }

        override fun findTemporaryBasal(time: Long, rate: Double): PumpSync.PumpState.TemporaryBasal? =
            stored.firstOrNull { abs(it.timestamp - time) < 60_000L && abs(it.rate - rate) < 0.01 }?.also { stored.remove(it) }
    }

    private lateinit var pump: MedtrumPump
    private lateinit var handover: MedtrumHandover

    @BeforeEach
    fun prepare() {
        // Text settings at their defaults, so a session can be read from them
        whenever(preferences.get(any<StringNonPreferenceKey>())).thenAnswer { (it.arguments[0] as StringNonPreferenceKey).defaultValue }
        whenever(preferences.get(any<StringPreferenceKey>())).thenAnswer { (it.arguments[0] as StringPreferenceKey).defaultValue }
        whenever(preferences.get(MedtrumStringNonKey.SnInput)).thenReturn("AB12345")
        whenever(preferences.get(MedtrumStringKey.MedtrumAlarmSettings)).thenReturn("6")
        pump = MedtrumPump(aapsLogger, rh, preferences, dateUtil, pumpSync, storage, bolusProgressData)
        // The serial from the settings, as at the plugin's start
        pump.loadVarsFromSP()
        pump.pumpState = MedtrumPumpState.ACTIVE
        runBlocking { whenever(pumpSync.expectedPumpState()).thenReturn(PumpSync.PumpState(null, null, null, null, "")) }
        handover = MedtrumHandover(aapsLogger, preferences, dateUtil, pump, bolusProgressData, lazy { medtrumPlugin })
    }

    @Test
    fun aRunningPatchMayBeReleased() {
        assertThat(handover.releaseRefusal()).isNull()
    }

    @Test
    fun aPatchThatIsNotActiveIsNotReleased() {
        pump.pumpState = MedtrumPumpState.STOPPED
        assertThat(handover.releaseRefusal()).isEqualTo(LoanRefusal.PUMP_NOT_RUNNING)
    }

    @Test
    fun theReleaseStopsTheLinkFirstAndKeepsTheHistoryPosition() {
        pump.syncedSequenceNumber = 418

        val session = handover.release()

        assertThat(session).isNotNull()
        assertThat(MedtrumSession.parse(session!!)?.serial).isEqualTo(0xAB12345L)
        verify(preferences).put(MedtrumBooleanNonKey.SessionMovedAway, true)
        verify(preferences).put(MedtrumIntNonKey.SyncedSequenceAtMoveOut, 418)
        assertThat(handover.released.value).isTrue()
    }

    @Test
    fun theHandBackReadsTheHistoryAgainFromTheRelease() {
        // This phone released the patch at record 418; the watch's session comes back at 431
        whenever(preferences.get(MedtrumIntNonKey.SyncedSequenceAtMoveOut)).thenReturn(418)
        val fromWatch = MedtrumSession(1_000L, mapOf(MedtrumStringNonKey.SnInput.key to "AB12345", MedtrumIntNonKey.SyncedSequenceNumber.key to "431")).toText()
        whenever(preferences.get(MedtrumIntNonKey.SyncedSequenceNumber)).thenReturn(431)

        assertThat(handover.take(fromWatch)).isTrue()

        // The next status read gets the 13 records the watch made, from the patch
        assertThat(pump.syncedSequenceNumber).isEqualTo(418)
        verify(preferences).put(MedtrumBooleanNonKey.SessionMovedAway, false)
        // Used once
        verify(preferences).put(MedtrumIntNonKey.SyncedSequenceAtMoveOut, -1)
    }

    @Test
    fun aHandBackWithAllRecordsGoesOnFromTheWatchsPosition() {
        whenever(preferences.get(MedtrumIntNonKey.SyncedSequenceAtMoveOut)).thenReturn(418)
        whenever(preferences.get(MedtrumIntNonKey.SyncedSequenceNumber)).thenReturn(431)
        val fromWatch = MedtrumSession(1_000L, mapOf(MedtrumStringNonKey.SnInput.key to "AB12345", MedtrumIntNonKey.SyncedSequenceNumber.key to "431")).toText()

        assertThat(handover.take(fromWatch, recordsComplete = true)).isTrue()

        assertThat(pump.syncedSequenceNumber).isEqualTo(431)
        verify(preferences).put(MedtrumIntNonKey.SyncedSequenceAtMoveOut, -1)
    }

    @Test
    fun takingBackGoesOnFromThisDevicesOwnPosition() {
        whenever(preferences.get(MedtrumIntNonKey.SyncedSequenceAtMoveOut)).thenReturn(418)
        whenever(preferences.get(MedtrumIntNonKey.SyncedSequenceNumber)).thenReturn(418)

        assertThat(handover.take(null)).isTrue()

        // Its own saved position: the next status read gets what the watch made from there
        assertThat(pump.syncedSequenceNumber).isEqualTo(418)
        verify(preferences).put(MedtrumBooleanNonKey.SessionMovedAway, false)
    }

    @Test
    fun aSessionThatCanNotBeReadIsNotTaken() {
        assertThat(handover.take("not a session")).isFalse()
    }

    @Test
    fun aTempBasalAnotherControllerSetIsFound() {
        val now = dateUtil.now()
        pump.startTakeWindow(now - 60_000L)

        // Not in the storage: this device did not set it
        pump.handleBasalStatusUpdate(BasalType.ABSOLUTE_TEMP, 0.5, 400, 1L, now, now)

        assertThat(pump.otherControllerAt.value).isNotNull()
    }

    @Test
    fun aTempBasalThisDeviceSetIsNotAnotherController() {
        val now = dateUtil.now()
        pump.startTakeWindow(now - 60_000L)
        storage.add(PumpSync.PumpState.TemporaryBasal(now, 30 * 60_000L, 0.5, true, PumpSync.TemporaryBasalType.NORMAL, 0L, 0L))

        pump.handleBasalStatusUpdate(BasalType.ABSOLUTE_TEMP, 0.5, 400, 1L, now, now)

        assertThat(pump.otherControllerAt.value).isNull()
    }

    @Test
    fun aTempBasalFromBeforeTheTakeIsNotAnotherController() {
        val now = dateUtil.now()
        pump.startTakeWindow(now)

        pump.handleBasalStatusUpdate(BasalType.ABSOLUTE_TEMP, 0.5, 400, 1L, now - 5 * 60_000L, now)

        assertThat(pump.otherControllerAt.value).isNull()
    }

    @Test
    fun withoutATakeNothingIsLookedFor() {
        val now = dateUtil.now()
        pump.handleBasalStatusUpdate(BasalType.ABSOLUTE_TEMP, 0.5, 400, 1L, now, now)
        assertThat(pump.otherControllerAt.value).isNull()
    }
}
