package app.aaps.wear.engine

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import app.aaps.core.data.model.BS
import app.aaps.core.data.model.CA
import app.aaps.core.data.model.EB
import app.aaps.core.data.model.GV
import app.aaps.core.data.model.GlucoseUnit
import app.aaps.core.data.model.ICfg
import app.aaps.core.data.model.IDs
import app.aaps.core.data.model.RM
import app.aaps.core.data.model.SourceSensor
import app.aaps.core.data.model.TB
import app.aaps.core.data.model.TE
import app.aaps.core.data.model.TT
import app.aaps.core.data.model.TrendArrow
import app.aaps.core.data.pump.defs.PumpType
import app.aaps.core.data.ue.Action
import app.aaps.core.data.ue.DriverLogSource
import app.aaps.core.data.ue.Sources
import app.aaps.core.interfaces.alerts.BgAlert
import app.aaps.core.interfaces.aps.Loop
import app.aaps.core.interfaces.configuration.ExternalOptions
import app.aaps.core.interfaces.di.MetroMemberInjector
import app.aaps.core.interfaces.handover.LoanGrant
import app.aaps.core.interfaces.handover.LoanLink
import app.aaps.core.interfaces.handover.LoanRecord
import app.aaps.core.interfaces.handover.LoanRecordBatch
import app.aaps.core.interfaces.handover.LoanSlot
import app.aaps.core.interfaces.handover.LoanStateCodec
import app.aaps.core.interfaces.handover.PumpHandover
import app.aaps.core.interfaces.handover.WatchLoanState
import app.aaps.core.interfaces.handover.handoverPump
import app.aaps.core.interfaces.notifications.NotificationId
import app.aaps.core.interfaces.pump.BolusProgressData
import app.aaps.core.interfaces.pump.PumpInsulin
import app.aaps.core.interfaces.rx.events.EventLoopUpdateGui
import app.aaps.core.interfaces.rx.events.EventMobileToWear
import app.aaps.core.interfaces.rx.weardata.EventData
import app.aaps.core.keys.BooleanKey
import app.aaps.core.keys.LongNonKey
import app.aaps.core.keys.StringNonKey
import app.aaps.core.objects.constraints.ConstraintObject
import app.aaps.core.objects.di.CoreObjectsGraph
import app.aaps.database.di.DatabaseConfig
import app.aaps.implementation.handover.FileLoanStateStore
import app.aaps.implementation.handover.LoanRecordMerger
import app.aaps.implementation.pump.PumpEnactResultObject
import app.aaps.pump.medtrum.MedtrumPlugin
import app.aaps.pump.medtrum.MedtrumPumpModel
import app.aaps.pump.medtrum.comm.enums.MedtrumPumpState
import app.aaps.pump.medtrum.handover.MedtrumSession
import app.aaps.pump.medtrum.keys.MedtrumIntNonKey
import app.aaps.pump.medtrum.keys.MedtrumStringNonKey
import app.aaps.pump.omnipod.dash.OmnipodDashPumpPlugin
import app.aaps.pump.omnipod.omnipod5.O5PumpPlugin
import app.aaps.shared.tests.AAPSLoggerTest
import app.aaps.wear.engine.di.EngineGraph
import app.aaps.wear.engine.loan.LoanAlarms
import app.aaps.wear.engine.loan.WatchLoan
import app.aaps.wear.engine.source.WatchG7SourcePlugin
import com.google.common.truth.Truth.assertThat
import dev.zacsweers.metro.createGraphFactory
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The engine's start on a real graph, as the watch runs it. Found the hard way: AAPS needs a default plugin
 * in every category, and the engine once had no calibration plugin at all, so its start threw on the watch.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EngineStartTest {

    @Before
    fun setUp() {
        // The engine's start schedules the phone's other workers (running mode expiry), as on the watch
        WorkManagerTestInitHelper.initializeTestWorkManager(RuntimeEnvironment.getApplication())
    }

    /** The loan state is one for the process: the next test starts without a loan. */
    @After
    fun tearDown() = loanState(WatchLoanState.Idle(0))

    /** The saved loan state, read as at the start of the watch app. */
    private fun loanState(state: WatchLoanState) {
        val context = RuntimeEnvironment.getApplication()
        assertThat(FileLoanStateStore(context).write(LoanStateCodec.WATCH, LoanStateCodec.encode(state))).isTrue()
        val link = mock<LoanLink>()
        whenever(link.received).thenReturn(emptyFlow())
        runBlocking { whenever(link.put(any(), any())).thenReturn(true) }
        WatchLoan.install(context, "4.0.0-test", "test", send = {}, link = link, engine = mock(), checks = mock(), log = AAPSLoggerTest())
    }

    private fun graph(): EngineGraph = createGraphFactory<EngineGraph.Factory>().create(
        appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        context = RuntimeEnvironment.getApplication(),
        memberInjector = MetroMemberInjector { false },
        databaseConfig = DatabaseConfig.IN_MEMORY,
        buildInfo = EngineBuildInfo(versionName = "4.0.0-test", commit = "test", buildVersion = "test", applicationId = "info.nightscout.androidaps", buildType = "debug", debug = true),
        companion = object : CompanionLink {
            override fun sendToPhone(data: EventData) = Unit
            override fun deliverToCompanion(data: EventData) = Unit
        },
        coreObjects = CoreObjectsGraph
    )

    @Test
    fun theEngineStartsWithTheWatchsPlugins() = runBlocking {
        val graph = graph()

        assertThat(graph.startEngine(PumpHandover.Driver.MEDTRUM, grant())).isTrue()

        assertThat(graph.activePlugin.activePump.selectedActivePump()).isInstanceOf(MedtrumPlugin::class.java)
        assertThat(graph.activePlugin.handoverPump?.handoverDriver).isEqualTo(PumpHandover.Driver.MEDTRUM)
        assertThat(graph.activePlugin.activeBgSource).isInstanceOf(WatchG7SourcePlugin::class.java)
        assertThat(graph.pluginStore.plugins.map { it::class }).containsNoneIn(EnginePlugins.leftOut)
        assertThat(graph.config.appInitialized).isTrue()
        // Found on the watch: without the keep alive the pump never got the profile, and the loop stopped at "no
        // basal on the pump" on every reading. It runs from the CGM and an alarm, not from WorkManager, which was 13
        // to 29 minutes late on the watch.
        val alarmManager = RuntimeEnvironment.getApplication().getSystemService(AlarmManager::class.java)
        assertThat(shadowOf(alarmManager).scheduledAlarms).isNotEmpty()
        assertThat(WorkManager.getInstance(RuntimeEnvironment.getApplication()).getWorkInfosForUniqueWork("KeepAlive").get()).isEmpty()
    }

    /**
     * Found on the watch: the sensor sends its last three hours again at each connection, a few seconds off the
     * phone's readings and the watch's own. All were stored a second time, and AAPS went to low glucose suspend
     * because of doubled readings.
     */
    @Test
    fun aReadingIsStoredOnceOnTheWatch() = runBlocking {
        val graph = graph()
        val now = System.currentTimeMillis()
        val fromPhone = (1..36).filter { it != 10 }.map { reading(now - it * FIVE_MINUTES) }
        val history = LoanRecordBatch(epoch = 1, sequence = 0, createdAt = 0, glucoseValues = fromPhone.mapIndexed { i, gv -> LoanRecord(i + 1L, original = true, gv.copy(id = i + 1L)) })
        assertThat(graph.startEngine(PumpHandover.Driver.MEDTRUM, grant(history = history))).isTrue()
        val source = graph.activePlugin.activeBgSource as WatchG7SourcePlugin

        source.store(listOf(reading(now)))
        val fromSensorHistory = (0..35).flatMap { source.store(listOf(reading(now - it * FIVE_MINUTES + 4_000))) }

        // Only the one the phone had missed
        assertThat(fromSensorHistory.map { it.timestamp }).containsExactly(now - 10 * FIVE_MINUTES + 4_000)
        val stored = graph.persistenceLayer.getBgReadingsDataFromTimeToTime(now - 37 * FIVE_MINUTES, now + FIVE_MINUTES, ascending = true)
        assertThat(stored).hasSize(37)
        assertThat(stored.zipWithNext { a, b -> b.timestamp - a.timestamp }.min()).isGreaterThan(60_000L)
    }

    /** The phone's side: the watch's copy of a reading and the phone's own, in either order, are one reading. */
    @Test
    fun aReadingOfBothDevicesIsStoredOnceOnThePhone() = runBlocking {
        val graph = graph()
        val persistenceLayer = graph.persistenceLayer
        val merger = LoanRecordMerger(persistenceLayer, FileLoanStateStore(RuntimeEnvironment.getApplication()), AAPSLoggerTest())
        val now = System.currentTimeMillis()
        fun fromWatch(sequence: Long, at: Long) = LoanRecordBatch(epoch = 1, sequence = sequence, createdAt = 0, glucoseValues = listOf(LoanRecord(sequence, original = false, reading(at))))

        persistenceLayer.insertNewGlucoseValues(DriverLogSource("DexcomG7"), listOf(reading(now - 2 * FIVE_MINUTES)))
        assertThat(merger.merge(fromWatch(1, now - 2 * FIVE_MINUTES - 390))).isTrue()
        assertThat(merger.merge(fromWatch(2, now - FIVE_MINUTES))).isTrue()
        persistenceLayer.insertNewGlucoseValues(DriverLogSource("DexcomG7"), listOf(reading(now - FIVE_MINUTES + 390)))
        // Only the watch heard this one
        assertThat(merger.merge(fromWatch(3, now))).isTrue()

        val stored = persistenceLayer.getBgReadingsDataFromTimeToTime(now - 3 * FIVE_MINUTES, now + FIVE_MINUTES, ascending = true)
        assertThat(stored.map { it.timestamp }).containsExactly(now - 2 * FIVE_MINUTES, now - FIVE_MINUTES, now).inOrder()
    }

    /** Both devices' copies at the same moment: still one. */
    @Test
    fun twoCopiesAtTheSameMomentAreOneReading() = runBlocking {
        val persistenceLayer = graph().persistenceLayer
        val now = System.currentTimeMillis()

        (0 until 20).map { async(Dispatchers.Default) { persistenceLayer.insertNewGlucoseValues(Sources.Wear, listOf(reading(now + it * 100L))) } }.awaitAll()

        assertThat(persistenceLayer.getBgReadingsDataFromTimeToTime(now - FIVE_MINUTES, now + FIVE_MINUTES, ascending = true)).hasSize(1)
    }

    /** A reading the user deleted does not come back with the sensor's history. */
    @Test
    fun aDeletedReadingStaysDeleted() = runBlocking {
        val persistenceLayer = graph().persistenceLayer
        val now = System.currentTimeMillis()
        val stored = persistenceLayer.insertNewGlucoseValues(DriverLogSource("DexcomG7"), listOf(reading(now))).inserted.single()
        persistenceLayer.invalidateGlucoseValue(stored.id, Action.BG_REMOVED, Sources.BgFragment, null, emptyList())

        assertThat(persistenceLayer.insertNewGlucoseValues(DriverLogSource("DexcomG7"), listOf(reading(now + 4_000))).inserted).isEmpty()
    }

    /**
     * Found on the watch: a bolus is stored when it starts and changed when the pump confirms it. The phone's database
     * refused the changed record as a new one, and the phone did not take the pump back.
     */
    @Test
    fun aBolusTheWatchConfirmedIsStoredOnceOnThePhone() = runBlocking<Unit> {
        val watch = graph().persistenceLayer
        val phone = graph().persistenceLayer
        val merger = LoanRecordMerger(phone, FileLoanStateStore(RuntimeEnvironment.getApplication()), AAPSLoggerTest())
        val now = System.currentTimeMillis()
        fun bolus(at: Long, pumpId: Long?) = BS(
            timestamp = at, amount = 2.0, type = BS.Type.NORMAL, iCfg = ICfg("test", 45, 7.0, 1.0),
            ids = IDs(pumpType = MedtrumPumpModel.MEDTRUM_NANO.id, pumpSerial = "TEST", temporaryId = now, pumpId = pumpId)
        )
        watch.insertBolusWithTempId(bolus(now, null))
        val confirmed = watch.syncPumpBolusWithTempId(bolus(now - 467, now - 467), BS.Type.NORMAL).updated.single()
        assertThat(confirmed.version).isGreaterThan(0)
        val batch = LoanRecordBatch(epoch = 1, sequence = 1, createdAt = 0, boluses = listOf(LoanRecord(confirmed.id, original = false, confirmed)))

        assertThat(merger.merge(batch)).isTrue()
        assertThat(merger.merge(batch)).isTrue()
        // The phone reads the same bolus from the patch history as well
        phone.syncPumpBolus(bolus(now - 467, now - 467), BS.Type.NORMAL)

        assertThat(phone.getBolusesFromTimeToTime(now - FIVE_MINUTES, now + FIVE_MINUTES, ascending = true).map { it.amount }).containsExactly(2.0)
    }

    /** Each kind of record the watch changed before it was sent goes in as a new row, also next to one that can not. */
    @Test
    fun changedRecordsOfEachKindAreStoredOnThePhone() = runBlocking<Unit> {
        val phone = graph().persistenceLayer
        val merger = LoanRecordMerger(phone, FileLoanStateStore(RuntimeEnvironment.getApplication()), AAPSLoggerTest())
        val now = System.currentTimeMillis()
        val ids = IDs(pumpType = MedtrumPumpModel.MEDTRUM_NANO.id, pumpSerial = "TEST", pumpId = now)
        fun <T> changed(record: T) = listOf(LoanRecord(900, original = false, record))
        val batch = LoanRecordBatch(
            epoch = 1, sequence = 1, createdAt = 0,
            carbs = changed(CA(version = 2, timestamp = now, duration = 0, amount = 20.0)),
            temporaryBasals = changed(TB(version = 2, timestamp = now, duration = 60_000L, rate = 0.5, isAbsolute = true, type = TB.Type.NORMAL, ids = ids)),
            extendedBoluses = changed(EB(version = 2, timestamp = now, duration = 60_000L, amount = 1.0, ids = ids)),
            temporaryTargets = changed(TT(version = 2, timestamp = now, duration = 60_000L, reason = TT.Reason.CUSTOM, highTarget = 120.0, lowTarget = 120.0)),
            runningModes = changed(RM(version = 2, timestamp = now, mode = RM.Mode.CLOSED_LOOP, duration = 0)),
            therapyEvents = changed(TE(version = 2, timestamp = now, type = TE.Type.NOTE, glucoseUnit = GlucoseUnit.MGDL)),
            glucoseValues = changed(reading(now).copy(version = 2))
        )

        assertThat(merger.merge(batch)).isTrue()
        // An unknown phone row: only this one is refused, and the carbs next to it are stored
        val broken = LoanRecordBatch(
            epoch = 1, sequence = 2, createdAt = 0,
            boluses = listOf(LoanRecord(77_777, original = true, BS(timestamp = now, amount = 1.0, type = BS.Type.NORMAL, iCfg = ICfg("test", 45, 7.0, 1.0)))),
            carbs = listOf(LoanRecord(901, original = false, CA(timestamp = now + 1_000, duration = 0, amount = 5.0)))
        )
        assertThat(merger.merge(broken)).isFalse()

        assertThat(phone.getCarbsFromTimeToTimeExpanded(now - FIVE_MINUTES, now + FIVE_MINUTES, ascending = true).map { it.amount }).containsExactly(20.0, 5.0)
    }

    /** What the watch's own screen gets while [bolus] runs on the engine. */
    private suspend fun shownWhile(bolus: suspend (BolusProgressData) -> Unit): List<EventData.BolusProgress> {
        val progress = graph().engineLoanHost.bolusProgress
        val shown = CopyOnWriteArrayList<EventData.BolusProgress>()
        val job = CoroutineScope(Dispatchers.Unconfined).launch { progress.run { shown += it as EventData.BolusProgress } }
        bolus(progress.bolusProgressData)
        delay(200)
        job.cancel()
        return shown
    }

    /** Found on the watch: it showed 0 % for a bolus that was given in full, so the user took it for not given. */
    @Test
    fun theWatchShowsItsOwnBolusToTheEnd() = runBlocking<Unit> {
        val shown = shownWhile { data ->
            val generation = data.start(2.0, isSMB = false)
            delay(50)
            data.updateProgress(PumpInsulin(0.5))
            delay(50)
            data.updateProgress(PumpInsulin(1.3))
            delay(50)
            data.completeAndAutoClear(generation)
        }

        assertThat(shown.map { it.percent }).containsExactly(0, 25, 65, 100).inOrder()
        assertThat(shown.last().status).contains("2.00 U given")
        assertThat(shown.none { it.problem }).isTrue()
    }

    @Test
    fun aStoppedOrFailedBolusSaysHowMuchWasGiven() = runBlocking<Unit> {
        val stopped = shownWhile { data ->
            val generation = data.start(2.0, isSMB = false)
            data.updateProgress(PumpInsulin(0.5))
            data.stopPressed()
            data.completeAndAutoClear(generation)
        }
        val failed = shownWhile { data ->
            val generation = data.start(2.0, isSMB = false)
            data.updateProgress(PumpInsulin(0.5))
            data.clear(generation)
        }

        assertThat(stopped.last().problem).isTrue()
        assertThat(stopped.last().status).contains("0.50 U of 2.00 U")
        assertThat(failed.last().problem).isTrue()
        assertThat(failed.last().status).contains("Check the pump")
    }

    /** As after a restart of the watch app during End: a minute later the watch says that nobody loops, and tells the phone. */
    @Test
    fun aHandBackThePhoneDoesNotTakeRingsOnTheWatch() = runBlocking<Unit> {
        loanState(WatchLoanState.Returning(epoch = 4, since = System.currentTimeMillis()))
        val context = RuntimeEnvironment.getApplication()
        assertThat(shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms).isNotEmpty()

        WatchLoan.onHandBackLate()!!.join()

        val notifications = shadowOf(context.getSystemService(NotificationManager::class.java))
        assertThat(notifications.getNotification(LoanAlarms.HAND_BACK_LATE_ID)).isNotNull()
        verifyBlocking(WatchLoan.link) { put(eq(LoanSlot.STOPPED), any()) }
        assertThat(WatchLoan.state.value).isInstanceOf(WatchLoanState.Returning::class.java)
    }

    /** The temp basal is right already, so the loop does not connect to the pump: it still looped, and nothing is wrong. */
    @Test
    fun aLoopWithoutAChangeIsAGoodLoop() = runBlocking<Unit> {
        loanState(WatchLoanState.Holding(epoch = 1, since = System.currentTimeMillis()))
        val graph = graph()
        assertThat(graph.startEngine(PumpHandover.Driver.MEDTRUM, grant())).isTrue()
        val host = graph.engineLoanHost
        host.start(epoch = 1, history = LoanRecordBatch(epoch = 1, sequence = 0, createdAt = 0))
        assertThat(System.currentTimeMillis() - graph.activePlugin.activePump.lastDataTime.value).isGreaterThan(5 * 60_000L)

        val ranAt = System.currentTimeMillis()
        graph.loop.lastRun = Loop.LastRun().apply { lastAPSRun = ranAt }
        withTimeout(10_000) {
            while (host.lastGoodLoopAt != ranAt) {
                graph.rxBus.send(EventLoopUpdateGui())
                delay(50)
            }
        }

        val notifications = shadowOf(RuntimeEnvironment.getApplication().getSystemService(NotificationManager::class.java))
        assertThat(notifications.getNotification(LoanAlarms.CANT_REACH_PUMP_ID)).isNull()

        // A change the pump did not make is not a good loop
        graph.loop.lastRun = Loop.LastRun().apply {
            lastAPSRun = ranAt + 1
            tbrSetByPump = PumpEnactResultObject(graph.resourceHelperImpl).success(false)
        }
        repeat(10) {
            graph.rxBus.send(EventLoopUpdateGui())
            delay(50)
        }
        assertThat(host.lastGoodLoopAt).isEqualTo(ranAt)
    }

    /**
     * The watch's screens wait for an answer to a request, and for another one after the ✓. While the watch has the pump
     * the engine gives both. Without them the wearer reads that the phone did not answer.
     */
    @Test
    fun theEngineAnswersTheScreensThatWait() = runBlocking<Unit> {
        loanState(WatchLoanState.Holding(epoch = 1, since = System.currentTimeMillis()))
        val graph = graph()
        assertThat(graph.startEngine(PumpHandover.Driver.MEDTRUM, grant())).isTrue()
        val host = graph.engineLoanHost
        host.start(epoch = 1, history = LoanRecordBatch(epoch = 1, sequence = 0, createdAt = 0))
        graph.preferences.put(BooleanKey.WearControl, true)
        val answers = CopyOnWriteArrayList<EventData>()
        val job = CoroutineScope(Dispatchers.Unconfined).launch { graph.rxBus.toFlow(EventMobileToWear::class).collect { answers += it.payload } }

        host.onAction(EventData.ActionTempTargetPreCheck(EventData.ActionTempTargetPreCheck.TempTargetCommand.MANUAL, isMgdl = true, duration = 30, low = 120.0, high = 120.0))
        withTimeout(10_000) { while (answers.none { it is EventData.ConfirmAction }) delay(50) }
        val confirm = answers.filterIsInstance<EventData.ConfirmAction>().single()
        assertThat(confirm.returnCommand).isInstanceOf(EventData.ActionTempTargetConfirmed::class.java)
        assertThat(confirm.deferConfirm).isTrue()

        host.onAction(confirm.returnCommand!!)
        withTimeout(10_000) { while (EventData.RemoteDelivered !in answers) delay(50) }
        job.cancel()

        assertThat(graph.persistenceLayer.getTemporaryTargetActiveAt(System.currentTimeMillis())?.lowTarget).isEqualTo(120.0)
    }

    private fun reading(at: Long) = GV(timestamp = at, value = 110.0, raw = null, noise = null, trendArrow = TrendArrow.FLAT, sourceSensor = SourceSensor.DEXCOM_G7)

    /** The urgent low alarm exists only for a source that reads the sensor itself, as the watch does. */
    @Test
    fun anUrgentLowRingsOnTheWatch() = runBlocking {
        val graph = graph()
        assertThat(graph.startEngine(PumpHandover.Driver.MEDTRUM, grant())).isTrue()
        val ringing = async(Dispatchers.Default) {
            graph.rxBus.toFlow(EventMobileToWear::class).mapNotNull { it.payload as? EventData.AlarmRinging }.first { it.source == BgAlert.SOURCE }
        }
        delay(500)

        (graph.activePlugin.activeBgSource as WatchG7SourcePlugin).store(
            listOf(GV(timestamp = System.currentTimeMillis() - 1_000, value = 45.0, raw = null, noise = null, trendArrow = TrendArrow.FLAT, sourceSensor = SourceSensor.DEXCOM_G7))
        )

        val alarm = withTimeout(20_000) { ringing.await() }
        assertThat(alarm.title.lowercase()).contains("urgent low")
        // The note about the new BG alarms is for the phone only
        assertThat(graph.notificationManager.notifications.value.map { it.id }).doesNotContain(NotificationId.BG_ALARMS_INTRO)
    }

    /** Each pump that can go to the watch has its driver in the engine, and only that one runs. */
    @Test
    fun eachDriverOfTheGrantIsTheEnginesPump() = runBlocking {
        mapOf(
            PumpHandover.Driver.MEDTRUM to MedtrumPlugin::class.java,
            PumpHandover.Driver.OMNIPOD_DASH to OmnipodDashPumpPlugin::class.java,
            PumpHandover.Driver.OMNIPOD_5 to O5PumpPlugin::class.java
        ).forEach { (driver, plugin) ->
            val graph = graph()
            // No session: a restart, the driver goes on from its own saved state
            assertThat(graph.startEngine(driver)).isTrue()
            assertThat(graph.activePlugin.activePump.selectedActivePump()).isInstanceOf(plugin)
        }
    }

    /**
     * As in a real loan: the watch holds the pump before its engine starts. Found on the watch: the gate asked for
     * the active pump while the plugin list was being built, so the start threw, with every pump.
     */
    @Test
    fun theEngineStartsWhileTheWatchHoldsThePump() = runBlocking {
        loanState(WatchLoanState.Holding(epoch = 1, since = System.currentTimeMillis()))
        val graph = graph()

        assertThat(graph.startEngine(PumpHandover.Driver.MEDTRUM, grant())).isTrue()

        assertThat(graph.config.appInitialized).isTrue()
        assertThat(graph.pumpOwnership.mayCommandPump).isTrue()
    }

    /** The same after a restart of the watch app, with each pump. */
    @Test
    fun theEngineStartsAgainWhileTheWatchHoldsThePump() = runBlocking {
        PumpHandover.Driver.entries.forEach { driver ->
            loanState(WatchLoanState.Holding(epoch = 1, since = System.currentTimeMillis()))
            val graph = graph()

            assertThat(graph.startEngine(driver)).isTrue()

            assertThat(graph.activePlugin.handoverPump?.handoverDriver).isEqualTo(driver)
            assertThat(graph.pumpOwnership.mayCommandPump).isTrue()
        }
    }

    /** A session the driver can not read: the engine does not start, and sends nothing to the pump. */
    @Test
    fun aSessionThatCanNotBeTakenStopsTheStart() = runBlocking {
        val graph = graph()

        assertThat(graph.startEngine(PumpHandover.Driver.MEDTRUM, grant(session = "not a session"))).isFalse()
        assertThat(graph.config.appInitialized).isFalse()
    }

    private fun grant(
        session: String = patchSession(),
        settings: Map<String, String> = emptyMap(),
        pumpIdentity: LoanGrant.PumpIdentity? = null,
        history: LoanRecordBatch = LoanRecordBatch(epoch = 1, sequence = 0, createdAt = 0)
    ) = LoanGrant(
        epoch = 1, requestId = "watch:1", expiresAt = 0, phoneTime = 0, timeZone = "UTC", driver = PumpHandover.Driver.MEDTRUM, session = session,
        settings = settings, engineeringMode = false, pumpIdentity = pumpIdentity, activeScene = "", history = history
    )

    private fun patchSession(): String = MedtrumSession(
        exportedAt = 1_700_000_000_000L,
        values = mapOf(MedtrumStringNonKey.SnInput.key to "00AA11BB", MedtrumIntNonKey.PumpState.key to MedtrumPumpState.ACTIVE.state.toInt().toString())
    ).toText()

    /** What an earlier run left on the watch: another pump registered. */
    private fun EngineGraph.registerAnotherPump() {
        preferences.put(StringNonKey.ActivePumpType, PumpType.GENERIC_AAPS.description)
        preferences.put(StringNonKey.ActivePumpSerialNumber, "OLDPUMP001")
        preferences.put(LongNonKey.ActivePumpChangeTimestamp, 1_600_000_000_000L)
    }

    /**
     * Found on the watch: it still had the virtual pump of an earlier test registered, and threw away the
     * patch's records ("Ignoring pump history record"). The engine takes the pump the phone takes records from.
     */
    @Test
    fun theEngineTakesRecordsFromThePhonesPump() = runBlocking {
        val graph = graph()
        graph.registerAnotherPump()
        val phones = LoanGrant.PumpIdentity(type = MedtrumPumpModel.MEDTRUM_NANO.description, serial = "00aa11bb", since = 1_700_000_000_000L)

        graph.startEngine(PumpHandover.Driver.MEDTRUM, grant(pumpIdentity = phones))

        assertThat(graph.pumpSync.verifyPumpIdentification(MedtrumPumpModel.MEDTRUM_NANO, "00aa11bb")).isTrue()
        // From the phone's time: a temporary basal the phone set before the handover ends on the watch
        assertThat(graph.preferences.get(LongNonKey.ActivePumpChangeTimestamp)).isEqualTo(phones.since)
    }

    /** A phone without a registered pump: the old one goes, so the pump's first record registers it. */
    @Test
    fun withoutThePhonesPumpTheOldOneGoes() = runBlocking {
        val graph = graph()
        graph.registerAnotherPump()

        graph.startEngine(PumpHandover.Driver.MEDTRUM, grant(pumpIdentity = null))

        assertThat(graph.preferences.get(StringNonKey.ActivePumpType)).isEmpty()
        assertThat(graph.preferences.get(StringNonKey.ActivePumpSerialNumber)).isEmpty()
    }

    /**
     * The engine's limit: the loop asks for a zero temp of 120 minutes, the watch sets 30 at most, so a watch that
     * dies leaves the profile basal again within half an hour. Closed loop with SMB is allowed (user decision 13).
     */
    @Test
    fun theWatchSetsShortTempBasalsInClosedLoop() = runBlocking {
        val graph = graph()

        graph.startEngine(PumpHandover.Driver.MEDTRUM, grant())

        assertThat(graph.pluginStore.plugins.filterIsInstance<WatchEngineSafetyPlugin>().single().isEnabled()).isTrue()
        assertThat(graph.constraintsChecker.applyTempBasalDurationConstraints(ConstraintObject(120, graph.aapsLogger)).value()).isEqualTo(30)
        assertThat(graph.constraintsChecker.applyTempBasalDurationConstraints(ConstraintObject(20, graph.aapsLogger)).value()).isEqualTo(20)
        assertThat(graph.constraintsChecker.isLgsForced().value()).isFalse()
    }

    /** No loan held: the engine's gate refuses every pump command. */
    @Test
    fun withoutALoanTheGateIsClosed() = runBlocking {
        val graph = graph()

        graph.startEngine(PumpHandover.Driver.MEDTRUM, grant())

        assertThat(graph.pumpOwnership.mayCommandPump).isFalse()
    }

    /**
     * Files the engine's plugins read from the assets. Found on the watch: without `definition.json` the
     * version checker threw inside the loop's constraints, and the algorithm never gave a result.
     */
    @Test
    fun theAssetsThePluginsReadAreThere() {
        val assets = RuntimeEnvironment.getApplication().assets
        listOf("definition.json", "revoked_certs.txt").forEach { name ->
            assertThat(assets.open(name).use { it.readBytes() }).isNotEmpty()
        }
        // The phone's log setup must not change how the watch app logs
        assertThat(assets.list("").orEmpty().toList()).doesNotContain("logback.xml")
    }

    /** Engineering mode is the phone's, as the last grant brought it: the watch has no AAPS folder for the file. */
    @Test
    fun engineeringModeFollowsThePhone() {
        val graph = graph()
        val state = RuntimeEnvironment.getApplication().getSharedPreferences(EngineConfig.STATE_FILE, Context.MODE_PRIVATE)

        state.edit().putBoolean(EngineConfig.ENGINEERING_MODE_KEY, false).commit()
        assertThat(graph.config.isEngineeringMode()).isFalse()
        assertThat(graph.config.isEnabled(ExternalOptions.ENGINEERING_MODE)).isFalse()

        state.edit().putBoolean(EngineConfig.ENGINEERING_MODE_KEY, true).commit()
        assertThat(graph.config.isEngineeringMode()).isTrue()
        assertThat(graph.config.isEnabled(ExternalOptions.ENGINEERING_MODE)).isTrue()
        assertThat(graph.config.isEngineeringModeOrRelease()).isTrue()
    }

    /**
     * With the phone's settings, as a grant brings them. Found on the watch: the import reads the
     * plugin list to find each setting's key, and the settings were applied before the list existed.
     */
    @Test
    fun theEngineStartsWithThePhonesSettings() = runBlocking {
        val graph = graph()
        val settings = mapOf(
            // A setting of a plugin the engine has, and a phone glucose source the watch does not run
            "ConfigBuilder_Enabled_APS_OpenAPSSMBPlugin" to "true",
            "ConfigBuilder_Enabled_BGSOURCE_DexcomPlugin" to "true",
            "ConfigBuilder_Enabled_PUMP_MedtrumPlugin" to "true"
        )

        graph.startEngine(PumpHandover.Driver.MEDTRUM, grant(settings = settings))

        assertThat(graph.config.appInitialized).isTrue()
        // The pump is the grant's, and the glucose source the watch's G7
        assertThat(graph.activePlugin.activePump.selectedActivePump()).isInstanceOf(MedtrumPlugin::class.java)
        assertThat(graph.activePlugin.activeBgSource).isInstanceOf(WatchG7SourcePlugin::class.java)
    }

    private companion object {

        const val FIVE_MINUTES = 5 * 60_000L
    }
}
