package app.aaps.implementation.handover

import app.aaps.core.data.model.BS
import app.aaps.core.data.model.GV
import app.aaps.core.data.model.IDs
import app.aaps.core.data.model.RM
import app.aaps.core.data.model.SourceSensor
import app.aaps.core.data.model.TrendArrow
import app.aaps.core.data.pump.defs.PumpType
import app.aaps.core.interfaces.alerts.Alerts
import app.aaps.core.interfaces.aps.Loop
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.handover.LOAN_PROTOCOL
import app.aaps.core.interfaces.handover.LoanData
import app.aaps.core.interfaces.handover.LoanGrant
import app.aaps.core.interfaces.handover.LoanHandBack
import app.aaps.core.interfaces.handover.LoanLink
import app.aaps.core.interfaces.handover.LoanRecord
import app.aaps.core.interfaces.handover.LoanRecordBatch
import app.aaps.core.interfaces.handover.LoanRefusal
import app.aaps.core.interfaces.handover.LoanSlot
import app.aaps.core.interfaces.handover.LoanStateCodec
import app.aaps.core.interfaces.handover.PhoneLoanState
import app.aaps.core.interfaces.handover.PumpHandover
import app.aaps.core.interfaces.notifications.NotificationId
import app.aaps.core.interfaces.pump.Pump
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.core.interfaces.pump.PumpWithConcentration
import app.aaps.core.interfaces.queue.CommandQueue
import app.aaps.core.interfaces.rx.events.EventMobileToWear
import app.aaps.core.interfaces.rx.events.EventPumpStatusChanged
import app.aaps.core.interfaces.rx.weardata.EventData
import app.aaps.core.interfaces.sharedPreferences.KeyValueStore
import app.aaps.core.interfaces.stats.TddCalculator
import app.aaps.core.keys.interfaces.StringNonPreferenceKey
import app.aaps.implementation.scenes.ActiveSceneManager
import app.aaps.implementation.scenes.SceneExecutor
import app.aaps.shared.tests.TestBaseWithProfile
import com.google.common.truth.Truth.assertThat
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.reflect.KClass
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mock
import org.mockito.Mockito.mockingDetails
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.timeout
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever

/** The phone's side of a whole session: the grant, the records, the hand back, and Take back pump. */
class PhoneLoanCoordinatorTest : TestBaseWithProfile() {

    @Mock lateinit var persistenceLayer: PersistenceLayer
    @Mock lateinit var commandQueue: CommandQueue
    @Mock lateinit var pumpSync: PumpSync
    @Mock lateinit var settings: KeyValueStore
    @Mock lateinit var tddCalculator: TddCalculator
    @Mock lateinit var activeSceneManager: ActiveSceneManager
    @Mock lateinit var sceneExecutor: SceneExecutor
    @Mock lateinit var loop: Loop
    @Mock lateinit var alerts: Alerts

    private class FakeLink : LoanLink {

        val incoming = MutableSharedFlow<LoanLink.Item>(replay = 10)
        val slots = ConcurrentHashMap<LoanSlot, String>()
        override val received: Flow<LoanLink.Item> = incoming
        override suspend fun put(slot: LoanSlot, text: String): Boolean {
            slots[slot] = text
            return true
        }

        override suspend fun clear(slot: LoanSlot) {
            slots.remove(slot)
        }
    }

    private val store = MemoryLoanStateStore()
    private val link = FakeLink()
    private val sent = CopyOnWriteArrayList<EventData>()
    private val sentScope = CoroutineScope(Dispatchers.Unconfined)
    private val pump = mock<Pump>(extraInterfaces = arrayOf(PumpHandover::class))
    private val handover get() = pump as PumpHandover
    @Volatile private var released = false
    @Volatile private var connected = false
    private lateinit var ownership: PhonePumpOwnership
    private lateinit var coordinator: PhoneLoanCoordinator
    private var messages = 0

    @BeforeEach
    fun prepare() {
        sentScope.launch { rxBus.toFlow(EventMobileToWear::class).collect { sent += it.payload } }
        val done = pumpEnactResultProvider().success(true).enacted(true)
        // As in the app: the active pump is the wrapper, and the driver is behind it
        val wrapper = mock<PumpWithConcentration> { on { selectedActivePump() } doReturn pump }
        whenever(wrapper.isConnected()).thenAnswer { connected }
        whenever(activePlugin.activePump).thenReturn(wrapper)
        whenever(handover.handoverDriver).thenReturn(PumpHandover.Driver.OMNIPOD_DASH)
        whenever(handover.isReleased).thenAnswer { released }
        whenever(handover.deliveredInsulin()).thenReturn(10.0)
        whenever(handover.otherControllerAt).thenReturn(MutableStateFlow(null))
        whenever(config.VERSION_NAME).thenReturn("test")
        whenever(config.HEAD).thenReturn("a1b2c3d")
        whenever(preferences.isExportableKey(any())).thenReturn(true)
        whenever(preferences.get(any<StringNonPreferenceKey>())).thenReturn("")
        whenever(settings.getAll()).thenReturn(mapOf("a_key" to 5))
        whenever(rh.gs(any<Int>())).thenReturn("text")
        whenever(persistenceLayer.observeChanges(any<KClass<Any>>())).thenReturn(emptyFlow())
        whenever(persistenceLayer.databaseVersion).thenReturn(1)
        runBlocking {
            whenever(handover.release()).thenAnswer { released = true; "session-of-the-phone" }
            whenever(handover.take(anyOrNull(), any())).thenAnswer { released = false; true }
            whenever(profileFunction.getProfile()).thenReturn(effectiveProfile)
            whenever(profileFunction.getRunningOrRequestedICfg()).thenReturn(someICfg)
            whenever(persistenceLayer.getRunningModeActiveAt(any())).thenReturn(RM(timestamp = 0, mode = RM.Mode.CLOSED_LOOP, duration = 0))
            whenever(persistenceLayer.exportLoanHistory(any())).thenReturn(LoanRecordBatch(0, 0, 0))
            whenever(persistenceLayer.insertOrUpdateBolus(any(), any(), any(), anyOrNull())).thenReturn(PersistenceLayer.TransactionResult())
            whenever(pumpSync.expectedPumpState()).thenReturn(PumpSync.PumpState(null, null, null, null, "TEST"))
            whenever(commandQueue.readStatus(any())).thenReturn(done)
            whenever(commandQueue.cancelTempBasal(any(), any())).thenReturn(done)
        }
        startCoordinator()
    }

    @AfterEach
    fun stop() = sentScope.cancel()

    private fun startCoordinator() {
        ownership = PhonePumpOwnership(store)
        coordinator = PhoneLoanCoordinator(
            aapsLogger, rh, config, dateUtil, rxBus, ownership, store, activePlugin, commandQueue, pumpSync, persistenceLayer, profileFunction, settings, preferences,
            link, notificationManager, tddCalculator, LoanRecordMerger(persistenceLayer, store, aapsLogger), activeSceneManager, lazy { sceneExecutor }, lazy { loop }, lazy { alerts }
        )
        coordinator.start()
    }

    private fun header(epoch: Long) = EventData.LoanHeader(LOAN_PROTOCOL, epoch, "message-${messages++}", dateUtil.now())

    private fun request(versionName: String = "test", commit: String = "a1b2c3d") =
        EventData.LoanRequest(header(0), "watch:1", versionName, 1, TimeZone.getDefault().id, commit)

    private suspend fun fromWatch(slot: LoanSlot, text: String) = link.incoming.emit(LoanLink.Item(slot, text))

    private suspend fun <T : Any> eventually(value: () -> T?): T = withTimeout(10_000) {
        var found = value()
        while (found == null) {
            delay(10)
            found = value()
        }
        found
    }

    /** Sends [request] until something comes of it: the coordinator listens a moment after its start. */
    private suspend fun ask(request: () -> EventData, answered: () -> Boolean) = withTimeout(10_000) {
        while (!answered()) {
            rxBus.send(request())
            delay(50)
        }
    }

    private fun posted(): List<Any?> = mockingDetails(notificationManager).invocations.filter { it.method.name.startsWith("post") }.map { it.arguments.first() }

    private suspend fun lend(): LoanGrant {
        ask({ request() }) { coordinator.state.value !is PhoneLoanState.Home }
        val grant = LoanData.decodeGrant(eventually { link.slots[LoanSlot.GRANT] })!!
        fromWatch(LoanSlot.HOLDING, EventData.LoanHolding(header(grant.epoch)).serialize())
        eventually { coordinator.state.value as? PhoneLoanState.Lent }
        return grant
    }

    @Test
    fun `the phone lets go of the pump before the watch gets it, and removes the keys after`() = runBlocking<Unit> {
        ask({ request() }) { coordinator.state.value !is PhoneLoanState.Home }
        val grant = LoanData.decodeGrant(eventually { link.slots[LoanSlot.GRANT] })!!

        assertThat(released).isTrue()
        assertThat(ownership.mayCommandPump).isFalse()
        assertThat(grant.session).isEqualTo("session-of-the-phone")
        assertThat(grant.requestId).isEqualTo("watch:1")
        assertThat(grant.settings).containsEntry("a_key", "5")

        fromWatch(LoanSlot.HOLDING, EventData.LoanHolding(header(grant.epoch)).serialize())
        eventually { coordinator.state.value as? PhoneLoanState.Lent }
        assertThat(eventually { if (link.slots.containsKey(LoanSlot.GRANT)) null else true }).isTrue()
    }

    @Test
    fun `a watch with another version gets no pump`() = runBlocking<Unit> {
        ask({ request(versionName = "other") }) { sent.any { it is EventData.LoanRefused } }

        assertThat(sent.filterIsInstance<EventData.LoanRefused>().first().reason).isEqualTo(LoanRefusal.VERSION_MISMATCH)
        assertThat(ownership.mayCommandPump).isTrue()
        verifyBlocking(handover, never()) { release() }
    }

    /** A real evening: the phone app was updated and the watch app was not. Both had the same version name. */
    @Test
    fun `a watch with another build of the same version gets no pump`() = runBlocking<Unit> {
        ask({ request(commit = "d4e5f6a") }) { sent.any { it is EventData.LoanRefused } }

        assertThat(sent.filterIsInstance<EventData.LoanRefused>().first().reason).isEqualTo(LoanRefusal.VERSION_MISMATCH)
        assertThat(ownership.mayCommandPump).isTrue()
        verifyBlocking(handover, never()) { release() }
    }

    @Test
    fun `a pump the watch could not reach stays on the phone`() = runBlocking<Unit> {
        whenever(handover.lendRefusal()).thenReturn(LoanRefusal.PUMP_CERTIFICATE_MISSING)

        ask({ request() }) { sent.any { it is EventData.LoanRefused } }

        assertThat(sent.filterIsInstance<EventData.LoanRefused>().first().reason).isEqualTo(LoanRefusal.PUMP_CERTIFICATE_MISSING)
        assertThat(ownership.mayCommandPump).isTrue()
        verifyBlocking(handover, never()) { release() }
    }

    @Test
    fun `without a saved state the pump is not released`() = runBlocking<Unit> {
        store.writable = false

        rxBus.send(request())
        delay(300)
        rxBus.send(request())
        delay(300)

        assertThat(coordinator.state.value).isInstanceOf(PhoneLoanState.Home::class.java)
        verifyBlocking(handover, never()) { release() }
    }

    @Test
    fun `the hand back brings the pump and its session back`() = runBlocking<Unit> {
        val grant = lend()

        fromWatch(LoanSlot.HAND_BACK, LoanData.encode(LoanHandBack(grant.epoch, "session-of-the-watch", LoanRecordBatch(grant.epoch, 1, 0))))

        eventually { coordinator.state.value as? PhoneLoanState.Home }
        verifyBlocking(handover) { take("session-of-the-watch", true) }
        assertThat(ownership.mayCommandPump).isTrue()
        eventually { link.slots[LoanSlot.HAND_BACK_ACK] }
        verifyBlocking(persistenceLayer, never()) { insertOrUpdateBolus(any(), any(), any(), anyOrNull()) }
    }

    @Test
    fun `take back revokes the watch and books insulin the records do not show`() = runBlocking<Unit> {
        lend()
        whenever(handover.deliveredInsulin()).thenReturn(12.0)

        coordinator.takeBack()

        eventually { coordinator.state.value as? PhoneLoanState.Home }
        verifyBlocking(handover) { take(null, false) }
        eventually { link.slots[LoanSlot.REVOKE] }
        val bolus = argumentCaptor<BS>()
        verifyBlocking(persistenceLayer) { insertOrUpdateBolus(bolus.capture(), any(), any(), anyOrNull()) }
        assertThat(bolus.firstValue.amount).isWithin(0.001).of(2.0)
        assertThat(coordinator.auditNotice.value?.booked).isWithin(0.001).of(2.0)
    }

    @Test
    fun `the check of the insulin counts in units also with U200`() = runBlocking<Unit> {
        whenever(profileFunction.getRunningOrRequestedICfg()).thenReturn(someICfg.copy(concentration = 2.0))
        lend()
        whenever(handover.deliveredInsulin()).thenReturn(12.0)

        coordinator.takeBack()

        eventually { coordinator.state.value as? PhoneLoanState.Home }
        assertThat(coordinator.auditNotice.value?.booked).isWithin(0.001).of(4.0)
    }

    @Test
    fun `take back says so when the insulin could not be checked`() = runBlocking<Unit> {
        lend()
        whenever(handover.deliveredInsulin()).thenReturn(null)

        coordinator.takeBack()

        eventually { coordinator.state.value as? PhoneLoanState.Home }
        assertThat(eventually { coordinator.auditNotice.value }.problem).isNotNull()
        verifyBlocking(persistenceLayer, never()) { insertOrUpdateBolus(any(), any(), any(), anyOrNull()) }
    }

    @Test
    fun `the watch keeps the pump over a restart of the phone app`() = runBlocking<Unit> {
        lend()

        startCoordinator()

        assertThat(ownership.mayCommandPump).isFalse()
        assertThat(coordinator.state.value).isInstanceOf(PhoneLoanState.Lent::class.java)
    }

    @Test
    fun `a state that can not be read stops all commands`() {
        store.texts[LoanStateCodec.PHONE] = "broken"

        assertThat(PhonePumpOwnership(store).mayCommandPump).isFalse()
        verify(notificationManager, never()).dismiss(any<NotificationId>())
    }

    @Test
    fun `a batch is acknowledged after it is stored`() = runBlocking<Unit> {
        val grant = lend()

        fromWatch(LoanSlot.RECORDS, LoanData.encode(LoanRecordBatch(grant.epoch, 4, 0)))

        val ack = EventData.deserialize(eventually { link.slots[LoanSlot.RECORDS_ACK] }) as EventData.LoanRecordsAck
        assertThat(ack.sequence).isEqualTo(4)
    }

    /** The hand back of a real session: a bolus the phone could not store. The phone never took the pump, and nobody looped. */
    @Test
    fun `a record that can not be stored does not keep the pump from coming back`() = runBlocking<Unit> {
        val grant = lend()
        val bolus = BS(id = 4, timestamp = 1_000L, amount = 2.0, type = BS.Type.NORMAL, iCfg = someICfg, ids = IDs(pumpType = PumpType.GENERIC_AAPS.id, pumpSerial = "TEST", pumpId = 99))
        whenever(persistenceLayer.syncPumpBolus(any(), anyOrNull())).thenThrow(IllegalArgumentException("broken"))
        val records = LoanRecordBatch(grant.epoch, 1, 0, boluses = listOf(LoanRecord(4, original = false, bolus)))

        fromWatch(LoanSlot.HAND_BACK, LoanData.encode(LoanHandBack(grant.epoch, "session-of-the-watch", records)))

        eventually { coordinator.state.value as? PhoneLoanState.Home }
        verifyBlocking(handover) { take("session-of-the-watch", false) }
        assertThat(ownership.mayCommandPump).isTrue()
        eventually { link.slots[LoanSlot.HAND_BACK_ACK] }
        assertThat(posted()).contains(NotificationId.LOAN_RECORDS_MISSING)
        // The insulin is checked, as at Take back pump
        verifyBlocking(tddCalculator) { calculateInterval(any(), any(), any()) }
    }

    @Test
    fun `a hand back that can not be saved still brings the pump back`() = runBlocking<Unit> {
        val grant = lend()
        store.unwritable = "loan_hand_back"

        fromWatch(LoanSlot.HAND_BACK, LoanData.encode(LoanHandBack(grant.epoch, "session-of-the-watch", LoanRecordBatch(grant.epoch, 1, 0))))

        eventually { coordinator.state.value as? PhoneLoanState.Home }
        verifyBlocking(handover) { take(null, false) }
    }

    @Test
    fun `the phone counts as left behind when it hears neither the watch nor the sensor`() = runBlocking<Unit> {
        val grant = lend()
        coordinator.backMs = 0
        val heard = dateUtil.now()
        val later = heard + PhonePumpOwnership.LEFT_BEHIND_MS
        assertThat(ownership.isLeftBehind(heard + 5 * 60_000L)).isFalse()
        assertThat(ownership.isLeftBehind(later)).isTrue()

        whenever(dateUtil.now()).thenReturn(later)
        fromWatch(LoanSlot.RECORDS, LoanData.encode(LoanRecordBatch(grant.epoch, 1, 0)))

        eventually { true.takeIf { !ownership.isLeftBehind(later) } }
        verify(alerts, timeout(5_000)).checkLeftBehind()
    }

    @Test
    fun `a new reading of the sensor shows that the user is near`() = runBlocking<Unit> {
        val readings = MutableSharedFlow<List<GV>>(replay = 1)
        whenever(persistenceLayer.observeChanges(GV::class)).thenReturn(readings)
        startCoordinator()
        lend()
        val later = dateUtil.now() + PhonePumpOwnership.LEFT_BEHIND_MS
        whenever(dateUtil.now()).thenReturn(later)
        assertThat(ownership.isLeftBehind(later)).isTrue()

        readings.emit(listOf(GV(timestamp = later - 10_000L, value = 100.0, raw = null, noise = null, trendArrow = TrendArrow.FLAT, sourceSensor = SourceSensor.UNKNOWN)))

        val near = eventually { true.takeIf { !ownership.isLeftBehind(later) } }
        assertThat(near).isTrue()
    }

    @Test
    fun `a phone that has the pump is never left behind`() {
        ownership.heardUser(0L)

        assertThat(ownership.isLeftBehind(Long.MAX_VALUE)).isFalse()
    }

    @Test
    fun `the phone alerts when the pump does not come back after End`() = runBlocking<Unit> {
        lend()
        coordinator.returnLateMs = 100

        coordinator.endOnWatch()

        delay(1_000)
        assertThat(posted()).contains(NotificationId.LOAN_HAND_BACK_LATE)
    }

    @Test
    fun `a hand back with more records to come reads the pump history again`() = runBlocking<Unit> {
        val grant = lend()

        fromWatch(LoanSlot.HAND_BACK, LoanData.encode(LoanHandBack(grant.epoch, "session-of-the-watch", LoanRecordBatch(grant.epoch, 1, 0, more = true))))

        eventually { coordinator.state.value as? PhoneLoanState.Home }
        verifyBlocking(handover) { take("session-of-the-watch", false) }
    }

    /** The hand back of a real session: the phone was connected and read the history for five minutes, and said it can not reach the pump. */
    @Test
    fun `a long read of the pump is not shown as a pump out of reach, until it stops`() = runBlocking<Unit> {
        val grant = lend()
        val read = CompletableDeferred<Unit>()
        whenever(commandQueue.readStatus(any())).doSuspendableAnswer {
            read.await()
            pumpEnactResultProvider().success(true).enacted(true)
        }
        coordinator.returnLateMs = 300
        coordinator.takeCheckMs = 20
        connected = true

        fromWatch(LoanSlot.HAND_BACK, LoanData.encode(LoanHandBack(grant.epoch, "session-of-the-watch", LoanRecordBatch(grant.epoch, 1, 0))))
        eventually { coordinator.state.value as? PhoneLoanState.TakingBack }
        assertThat(ownership.pumpComesBack).isTrue()
        rxBus.send(EventPumpStatusChanged("Syncing records"))

        eventually { posted().contains(NotificationId.LOAN_READING_PUMP).takeIf { it } }
        assertThat(posted()).doesNotContain(NotificationId.LOAN_CANT_REACH_PUMP)

        connected = false
        eventually { posted().contains(NotificationId.LOAN_CANT_REACH_PUMP).takeIf { it } }

        read.complete(Unit)
        eventually { coordinator.state.value as? PhoneLoanState.Home }
        assertThat(ownership.pumpComesBack).isFalse()
    }
}
