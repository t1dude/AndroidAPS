package app.aaps.wear.engine.loan

import app.aaps.wear.engine.source.WatchG7SourcePlugin
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.data.model.TrendArrow
import app.aaps.core.data.model.SourceSensor
import app.aaps.core.data.model.GV
import android.content.Context
import android.os.BatteryManager
import app.aaps.core.interfaces.aps.Loop
import app.aaps.core.interfaces.handover.LoanFiles
import app.aaps.core.interfaces.handover.LoanHandBack
import app.aaps.core.interfaces.handover.LoanRefusal
import app.aaps.core.interfaces.handover.LoanWatchStatus
import app.aaps.core.interfaces.handover.PumpHandover
import app.aaps.core.interfaces.handover.WatchLoanState
import app.aaps.core.interfaces.iob.IobCobCalculator
import app.aaps.core.interfaces.plugin.ActivePlugin
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.core.interfaces.queue.CommandQueue
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.rx.events.EventLoopUpdateGui
import app.aaps.core.interfaces.rx.events.EventMobileToWear
import app.aaps.core.interfaces.rx.weardata.EventData
import app.aaps.plugins.sync.wear.wearintegration.DataHandlerMobile
import app.aaps.wear.engine.CompanionLink
import app.aaps.wear.engine.EngineLog
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * The engine's part of a loan (AAPS on watch), on the engine's graph:
 * - after each good loop: the "not looping" alarm moves on, a record batch goes to the phone, the battery and the
 *   pump contact are checked;
 * - another controller found by the pump driver stops the loan;
 * - the hand back: cancel the temp basal, release the pump, send the session and the records until the phone acks;
 * - the link between the engine and the watch's own screens: the engine answers the watch's actions (bolus, carbs,
 *   temp targets, ...) as the phone does, with the phone's own handler, and its data goes to the watch faces.
 */
@SingleIn(AppScope::class)
@Inject
class EngineLoanHost(
    private val context: Context,
    private val rxBus: RxBus,
    private val activePlugin: ActivePlugin,
    private val commandQueue: CommandQueue,
    private val pumpSync: PumpSync,
    private val pumpOwnership: WatchPumpOwnership,
    private val collector: LoanRecordCollector,
    private val companion: CompanionLink,
    private val log: EngineLog,
    private val loop: Loop,
    private val iobCobCalculator: IobCobCalculator,
    private val dataHandlerMobile: DataHandlerMobile,
    private val persistenceLayer: PersistenceLayer,
    private val watchG7Source: WatchG7SourcePlugin
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sendMutex = Mutex()
    private val state by lazy { context.getSharedPreferences(STATE_FILE, Context.MODE_PRIVATE) }
    private var started = false
    private var handBackJob: Job? = null
    private var lastBatchAt = 0L
    private var batteryWarned = false
    private var batteryCritical = false

    /** When the engine last looped well: for the resume check after a restart. */
    val lastGoodLoopAt: Long get() = state.getLong(KEY_LAST_LOOP, 0L)

    /** At the engine's start. [newLoan] is true right after a grant: the records start from the snapshot. */
    fun start(epoch: Long, newLoan: Boolean) {
        if (started) return
        started = true
        if (newLoan) {
            collector.startLoan(epoch)
            state.edit().putLong(KEY_STARTED_AT, System.currentTimeMillis()).putInt(KEY_LOOPS, 0).putInt(KEY_READINGS, 0).putLong(KEY_LAST_LOOP, 0L).commit()
        }
        // The engine's data for the watch's own screens, as the phone would send it
        scope.launch { rxBus.toFlow(EventMobileToWear::class).collect { companion.deliverToCompanion(it.payload) } }
        scope.launch { rxBus.toFlow(EventLoopUpdateGui::class).collect { onLoop() } }
        scope.launch { watchOtherController() }
        scope.launch { dataHandlerMobile.resendData("AAPS on watch: engine started") }
        // A hand back that was on its way when the app stopped goes again
        if (WatchLoan.state.value is WatchLoanState.Returning) handBackFile().takeIf { it.exists() }?.let { resendHandBack(it, epoch) }
    }

    /** A message of the watch's own screens for the engine (`Action...`): the phone's handler answers it here. */
    fun onAction(data: EventData) {
        rxBus.send(data)
    }

    /** A new reading of the watch's own sensor is in the engine: count it and update the watch faces. */
    fun onReading() {
        state.edit().putInt(KEY_READINGS, state.getInt(KEY_READINGS, 0) + 1).apply()
        scope.launch { dataHandlerMobile.resendData("AAPS on watch: new reading") }
    }

    /**
     * A reading of the phone's sensor link. The watch's own reading of the same time comes from the same sensor; when
     * it has not come a minute later, the loop runs on the phone's, so a missed reading does not stop the loop.
     */
    fun onPhoneReading(reading: EventData.LoanPhoneReading) {
        scope.launch {
            delay(PHONE_READING_WAIT_MS)
            val near = persistenceLayer.getBgReadingsDataFromTimeToTime(reading.timestamp - SAME_READING_MS, reading.timestamp + SAME_READING_MS, ascending = true)
            if (near.isNotEmpty()) return@launch
            val trend = TrendArrow.entries.firstOrNull { it.name == reading.trendArrow } ?: TrendArrow.NONE
            watchG7Source.store(listOf(GV(timestamp = reading.timestamp, value = reading.mgdl, raw = null, noise = null, trendArrow = trend, sourceSensor = SourceSensor.DEXCOM_G7)))
            log.note("The watch missed the reading of ${reading.timestamp}: the phone's is used")
        }
    }

    private suspend fun onLoop() {
        val run = loop.lastRun ?: return
        if (run.lastAPSRun <= state.getLong(KEY_LAST_LOOP, 0L)) return
        val pump = activePlugin.activePump
        val pumpFresh = System.currentTimeMillis() - pump.lastDataTime.value < PUMP_FRESH_MS
        LoanAlarms.cantReachPump(context, !pumpFresh)
        if (pumpFresh && WatchLoan.state.value is WatchLoanState.Holding) {
            LoanAlarms.onGoodLoop(context, run.lastAPSRun)
            state.edit().putLong(KEY_LAST_LOOP, run.lastAPSRun).putInt(KEY_LOOPS, state.getInt(KEY_LOOPS, 0) + 1).apply()
        }
        checkBattery()
        if (System.currentTimeMillis() - lastBatchAt > MIN_BATCH_GAP_MS) sendRecords()
        dataHandlerMobile.resendData("AAPS on watch: loop ran")
    }

    private fun checkBattery() {
        val battery = context.getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: return
        when {
            battery in 0 until CRITICAL_BATTERY && !batteryCritical -> {
                batteryCritical = true
                LoanAlarms.batteryLow(context, critical = true)
            }

            battery in 0 until LOW_BATTERY && !batteryWarned        -> {
                batteryWarned = true
                LoanAlarms.batteryLow(context, critical = false)
            }

            battery >= LOW_BATTERY                                   -> {
                batteryWarned = false
                batteryCritical = false
            }
        }
    }

    private suspend fun watchOtherController() {
        while (true) {
            delay(OTHER_CONTROLLER_POLL_MS)
            val at = (activePlugin.activePump as? PumpHandover)?.otherControllerAt?.value ?: continue
            if (WatchLoan.state.value !is WatchLoanState.Holding) continue
            log.note("Another device used the pump at $at: the watch stops")
            WatchLoan.onOtherController()
        }
    }

    // Records

    fun sendRecords() {
        scope.launch {
            sendMutex.withLock {
                val batch = collector.next(status())
                lastBatchAt = System.currentTimeMillis()
                val file = File(context.cacheDir, RECORDS_FILE)
                file.parentFile?.mkdirs()
                file.writeText(LoanFiles.encode(batch))
                val sent = companion.sendFileToPhone(file, LoanFiles.RECORDS_CHANNEL_PATH)
                file.delete()
                log.note("Record batch ${batch.sequence}: ${batch.size} records ${if (sent) "sent" else "not sent (phone not in reach)"}")
            }
        }
    }

    fun onRecordsAcked(sequence: Long) = collector.acked(sequence)

    /** How the watch is doing, for the phone's overview. */
    suspend fun status(): LoanWatchStatus {
        val pump = activePlugin.activePump
        val tbr = pumpSync.expectedPumpState().temporaryBasal
        val bg = iobCobCalculator.ads.actualBg()
        return LoanWatchStatus(
            at = System.currentTimeMillis(),
            startedAt = state.getLong(KEY_STARTED_AT, 0L),
            lastLoopAt = state.getLong(KEY_LAST_LOOP, 0L).takeIf { it > 0 },
            lastLoopOk = loop.lastRun?.let { it.tbrSetByPump?.success != false && it.smbSetByPump?.success != false },
            loops = state.getInt(KEY_LOOPS, 0),
            readings = state.getInt(KEY_READINGS, 0),
            iob = runCatching { iobCobCalculator.calculateIobFromBolus().iob + iobCobCalculator.calculateIobFromTempBasalsIncludingConvertedExtended().basaliob }.getOrNull(),
            cob = runCatching { iobCobCalculator.getCobInfo("AAPS on watch").displayCob }.getOrNull(),
            glucose = bg?.value,
            glucoseAt = bg?.timestamp,
            reservoir = runCatching { pump.reservoirLevel.value?.cU }.getOrNull(),
            pumpLastContact = pump.lastDataTime.value.takeIf { it > 0 },
            battery = context.getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY),
            tempBasalRate = tbr?.rate,
            tempBasalEnd = tbr?.let { it.timestamp + it.duration }
        )
    }

    // Hand back

    /**
     * End: the watch's temp basal is cancelled (the phone starts from the scheduled basal), the pump released, and the
     * session goes back with the records, again every few seconds until the phone acks. A release that can not be
     * made tells the loan, which keeps the watch holding.
     */
    fun releaseAndHandBack(epoch: Long) {
        scope.launch {
            val session = release(epoch)
            if (session == null) return@launch
            val handBack = LoanHandBack(epoch, session, collector.next(status()))
            val file = handBackFile()
            file.parentFile?.mkdirs()
            file.writeText(LoanFiles.encode(handBack))
            log.note("Pump released, hand back with ${handBack.records.size} records")
            resendHandBack(file, epoch)
        }
    }

    /** The pump session, or null when the pump could not be released: the loan is told, and the watch keeps it. */
    private suspend fun release(epoch: Long): String? {
        val pump = activePlugin.activePump as? PumpHandover
        val refusal = when {
            pump == null    -> LoanRefusal.PUMP_NOT_SUPPORTED
            pump.isReleased -> null // released already before a restart: only the session is made again
            else            -> {
                val cancelled = pumpOwnership.handOff {
                    if (pumpSync.expectedPumpState().temporaryBasal == null) true
                    else commandQueue.cancelTempBasal(enforceNew = true).success
                }
                withTimeoutOrNull(QUEUE_EMPTY_WAIT_MS) { while (commandQueue.size() > 0 || commandQueue.performing() != null) delay(POLL_MS) }
                if (!cancelled) LoanRefusal.RELEASE_FAILED else pump.releaseRefusal()
            }
        }
        val session = if (refusal == null) pump?.release() else null
        if (session == null) WatchLoan.onReleaseFailed(epoch, refusal ?: LoanRefusal.RELEASE_FAILED)
        return session
    }

    private fun resendHandBack(file: File, epoch: Long) {
        handBackJob?.cancel()
        handBackJob = scope.launch {
            while ((WatchLoan.state.value as? WatchLoanState.Returning)?.epoch == epoch) {
                val sent = companion.sendFileToPhone(file, LoanFiles.HAND_BACK_CHANNEL_PATH)
                log.note("Hand back ${if (sent) "sent" else "not sent, the phone is not in reach"}")
                delay(HAND_BACK_RESEND_MS)
            }
            if (WatchLoan.state.value !is WatchLoanState.Returning) file.delete()
        }
    }

    private fun handBackFile() = File(context.filesDir, HAND_BACK_FILE)

    companion object {

        private const val STATE_FILE = "aaps_loan_host"
        private const val KEY_LAST_LOOP = "last_loop"
        private const val KEY_STARTED_AT = "started_at"
        private const val KEY_LOOPS = "loops"
        private const val KEY_READINGS = "readings"
        private const val RECORDS_FILE = "handover/records.json"
        private const val HAND_BACK_FILE = "handover/hand_back.json"

        /** A loop counts as good only with a pump status this fresh. */
        private const val PUMP_FRESH_MS = 5 * 60_000L
        private const val MIN_BATCH_GAP_MS = 60_000L
        private const val LOW_BATTERY = 20
        private const val CRITICAL_BATTERY = 10
        private const val OTHER_CONTROLLER_POLL_MS = 5_000L
        private const val QUEUE_EMPTY_WAIT_MS = 60_000L
        private const val POLL_MS = 500L
        private const val HAND_BACK_RESEND_MS = 10_000L

        /** How long the watch waits for its own reading before it takes the phone's. */
        private const val PHONE_READING_WAIT_MS = 60_000L

        /** Readings this close in time are the same reading. */
        private const val SAME_READING_MS = 150_000L
    }
}
