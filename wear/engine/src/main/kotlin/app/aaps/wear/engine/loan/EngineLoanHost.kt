package app.aaps.wear.engine.loan

import android.content.Context
import android.os.BatteryManager
import android.os.PowerManager
import app.aaps.core.data.model.GV
import app.aaps.core.data.model.SourceSensor
import app.aaps.core.data.model.TrendArrow
import app.aaps.core.interfaces.aps.Loop
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.handover.LoanData
import app.aaps.core.interfaces.handover.LoanHandBack
import app.aaps.core.interfaces.handover.LoanRecordBatch
import app.aaps.core.interfaces.handover.LoanRefusal
import app.aaps.core.interfaces.handover.LoanSlot
import app.aaps.core.interfaces.handover.LoanWatchStatus
import app.aaps.core.interfaces.handover.WatchLoanState
import app.aaps.core.interfaces.handover.handoverPump
import app.aaps.core.interfaces.iob.IobCobCalculator
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.plugin.ActivePlugin
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.core.interfaces.queue.CommandQueue
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.rx.events.EventLoopUpdateGui
import app.aaps.core.interfaces.rx.events.EventMobileToWear
import app.aaps.core.interfaces.rx.events.EventPumpStatusChanged
import app.aaps.core.interfaces.rx.weardata.EventData
import app.aaps.core.keys.StringNonKey
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.plugins.sync.nsclientV3.clientcontrol.WatchCommandRunner
import app.aaps.plugins.sync.wear.wearintegration.DataHandlerMobile
import app.aaps.wear.engine.CompanionLink
import app.aaps.wear.engine.source.WatchG7SourcePlugin
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The engine's part of a loan (AAPS on watch), on the engine's graph:
 * - what the user does on the phone runs here ([WatchCommandRunner]);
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
    private val commandRunner: WatchCommandRunner,
    private val preferences: Preferences,
    private val aapsLogger: AAPSLogger,
    private val loop: Loop,
    private val iobCobCalculator: IobCobCalculator,
    private val dataHandlerMobile: DataHandlerMobile,
    private val persistenceLayer: PersistenceLayer,
    private val watchG7Source: WatchG7SourcePlugin,
    internal val bolusProgress: WatchBolusProgress
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sendMutex = Mutex()
    private val state by lazy { context.getSharedPreferences(STATE_FILE, Context.MODE_PRIVATE) }
    private var started = false
    private var lastBatchAt = 0L
    private val pumpContact = PumpContact(System.currentTimeMillis())
    private val pumpRetry = PumpRetry(
        contact = pumpContact,
        now = System::currentTimeMillis,
        lastContact = { activePlugin.activePump.lastDataTime.value },
        holdsPump = { WatchLoan.state.value is WatchLoanState.Holding },
        readPump = { commandQueue.readStatus("AAPS on watch: the last connection failed") },
        onBack = ::onPumpBack
    )
    private var retryJob: Job? = null
    private val ownReadingWait = OwnReadingWait { at ->
        persistenceLayer.getBgReadingsDataFromTimeToTime(at - SAME_READING_MS, at + SAME_READING_MS, ascending = true).isNotEmpty()
    }
    private var cantReachPump = false
    private var alarmedForLoop = 0L
    private var batteryWarned = false
    private var batteryCritical = false

    /** When the engine last looped well: for the resume check after a restart. */
    val lastGoodLoopAt: Long get() = lastGoodLoopAt(context)

    /** At the engine's start. [history] is the grant's, right after a grant: the records start after it. */
    @OptIn(FlowPreview::class)
    fun start(epoch: Long, history: LoanRecordBatch?) {
        if (started) return
        started = true
        if (history != null) {
            collector.startLoan(epoch, history)
            state.edit().putLong(KEY_STARTED_AT, System.currentTimeMillis()).putInt(KEY_LOOPS, 0).putInt(KEY_READINGS, 0).putLong(KEY_LAST_LOOP, 0L).commit()
        }
        // The engine's data for the watch's own screens, as the phone would send it
        scope.launch { rxBus.toFlow(EventMobileToWear::class).collect { companion.deliverToCompanion(it.payload) } }
        scope.launch { rxBus.toFlow(EventLoopUpdateGui::class).collect { onLoop() } }
        scope.launch { rxBus.toFlow(EventPumpStatusChanged::class).collect { onPumpStatus(it.status) } }
        scope.launch { watchOtherController() }
        scope.launch { dataHandlerMobile.resendData("AAPS on watch: engine started") }
        scope.launch { commandRunner.mirrorBolusProgress(epoch, companion::sendToPhone) }
        scope.launch { bolusProgress.run(companion::deliverToCompanion) }
        // What the user or the loop did is on the phone a moment later. The first batch tells the phone the watch runs.
        scope.launch { persistenceLayer.observeAnyChange().onStart { emit(emptySet()) }.debounce(CHANGE_WAIT_MS).collect { sendRecords() } }
        // The app stopped during the hand back: made again, the phone takes the same one only once
        if (WatchLoan.state.value is WatchLoanState.Returning) releaseAndHandBack(epoch)
    }

    /** A message of the watch's own screens for the engine (`Action...`): the phone's handler answers it here. */
    fun onAction(data: EventData) {
        rxBus.send(data)
    }

    /** What the user did on the phone. The answers go straight back. */
    fun onCommand(command: EventData.LoanCommand) = commandRunner.onCommand(command, companion::sendToPhone)

    /** A new reading of the watch's own sensor is in the engine: count it and update the watch faces. */
    fun onReading() {
        state.edit().putInt(KEY_READINGS, state.getInt(KEY_READINGS, 0) + 1).apply()
        scope.launch { dataHandlerMobile.resendData("AAPS on watch: new reading") }
    }

    /**
     * A reading of the phone's sensor link. The watch's own reading of the same time comes from the same sensor; when
     * it has not come a minute later, the loop runs on the phone's, so a missed reading does not stop the loop. The
     * watch must not sleep in between, or the wait stops with it: the wake lock is taken before this returns.
     */
    fun onPhoneReading(reading: EventData.LoanPhoneReading) {
        val wakeLock = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AndroidAPS:PhoneReading")
            .apply { acquire(PHONE_READING_WAKE_LOCK_MS) }
        scope.launch {
            try {
                if (!ownReadingWait.isMissed(reading.timestamp)) return@launch
                val trend = TrendArrow.entries.firstOrNull { it.name == reading.trendArrow } ?: TrendArrow.NONE
                watchG7Source.store(listOf(GV(timestamp = reading.timestamp, value = reading.mgdl, raw = null, noise = null, trendArrow = trend, sourceSensor = SourceSensor.DEXCOM_G7)))
                aapsLogger.info(LTag.PUMP, "AAPS on watch: the watch missed the reading of ${reading.timestamp}: the phone's is used")
                delay(LOOP_START_MS)
            } finally {
                if (wakeLock.isHeld) wakeLock.release()
            }
        }
    }

    private suspend fun onLoop() {
        val run = loop.lastRun ?: return
        val change = run.tbrSetByPump
        // The loop still waits for the pump: it tells again when the pump is done
        if (change?.queued == true) return
        val changeFailed = change?.success == false && !activePlugin.activePump.isSuspended()
        if (changeFailed) pumpContact.onCommandFailed(run.lastAPSRun)
        val lost = isPumpLost(run.lastAPSRun)
        if (run.lastAPSRun <= state.getLong(KEY_LAST_LOOP, 0L)) return
        if (!lost && !changeFailed && WatchLoan.state.value is WatchLoanState.Holding) {
            LoanAlarms.onGoodLoop(context, run.lastAPSRun)
            state.edit().putLong(KEY_LAST_LOOP, run.lastAPSRun).putInt(KEY_LOOPS, state.getInt(KEY_LOOPS, 0) + 1).apply()
        }
        checkBattery()
        if (System.currentTimeMillis() - lastBatchAt > MIN_BATCH_GAP_MS) sendRecords()
        dataHandlerMobile.resendData("AAPS on watch: loop ran")
    }

    private fun onPumpStatus(status: EventPumpStatusChanged.Status) {
        when (status) {
            EventPumpStatusChanged.Status.CONNECTING                -> pumpContact.onConnecting(System.currentTimeMillis())
            EventPumpStatusChanged.Status.WAITING_FOR_DISCONNECTION -> pumpContact.onLink()
            EventPumpStatusChanged.Status.DISCONNECTED              -> retryPump()
            else                                                    -> return
        }
        isPumpLost(loopRun = null)
    }

    /** The queue gave up. Without a failed connection there is nothing to do, see [PumpRetry]. The watch must not sleep in between. */
    private fun retryPump() {
        if (retryJob?.isActive == true || !pumpContact.shouldRetry(System.currentTimeMillis(), activePlugin.activePump.lastDataTime.value)) return
        val wakeLock = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AndroidAPS:PumpRetry")
            .apply { acquire(RETRY_WAKE_LOCK_MS) }
        aapsLogger.info(LTag.PUMP, "AAPS on watch: no connection to the pump, trying again every minute")
        retryJob = scope.launch {
            try {
                pumpRetry.run()
            } finally {
                if (wakeLock.isHeld) wakeLock.release()
            }
        }
    }

    /** The pump answers again: the loop runs now when its last run did not get through, or was missed. */
    private suspend fun onPumpBack() {
        val lastRun = loop.lastRun?.lastAPSRun ?: 0L
        val missed = lastRun > state.getLong(KEY_LAST_LOOP, 0L) || System.currentTimeMillis() - lastRun > LOOP_MISSED_MS
        val run = missed && iobCobCalculator.ads.actualBg() != null
        aapsLogger.info(LTag.PUMP, "AAPS on watch: the pump answers again, ${if (run) "the loop runs now" else "no loop needed"}")
        if (run) loop.invoke("AAPS on watch: the pump answers again", allowNotification = true)
    }

    /** Starts and ends the "can't reach your pump" alarm. It vibrates again with each new [loopRun] while the pump is lost. */
    @Synchronized
    private fun isPumpLost(loopRun: Long?): Boolean {
        // A command runs, so there is a link. A big bolus takes many minutes, and the pump sends its data after it.
        if (commandQueue.performing() != null) return false
        val now = System.currentTimeMillis()
        val lastContact = activePlugin.activePump.lastDataTime.value
        val lost = pumpContact.isLost(now, lastContact) && WatchLoan.state.value is WatchLoanState.Holding
        if (lost != cantReachPump) {
            if (lost) aapsLogger.warn(LTag.PUMP, "AAPS on watch: can't reach the pump, alarm on. Last contact ${(now - lastContact) / 60_000} min ago")
            else aapsLogger.info(LTag.PUMP, "AAPS on watch: the pump alarm is off")
        }
        val newLoop = loopRun != null && loopRun != alarmedForLoop
        if (lost != cantReachPump || newLoop) LoanAlarms.cantReachPump(context, lost)
        cantReachPump = lost
        if (loopRun != null) alarmedForLoop = loopRun
        return lost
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
            val at = activePlugin.handoverPump?.otherControllerAt?.value ?: continue
            if (WatchLoan.state.value !is WatchLoanState.Holding) continue
            aapsLogger.error(LTag.PUMP, "Another device used the pump at $at: the watch stops")
            WatchLoan.onOtherController()
        }
    }

    // Records

    fun sendRecords() {
        scope.launch {
            sendMutex.withLock {
                // During the hand back the records go with it
                if (WatchLoan.state.value is WatchLoanState.Returning) return@withLock
                val batch = nextBatch()
                lastBatchAt = System.currentTimeMillis()
                val stored = WatchLoan.link.put(LoanSlot.RECORDS, LoanData.encode(batch))
                aapsLogger.debug(LTag.PUMP, "AAPS on watch: record batch ${batch.sequence} with ${batch.size} records ${if (stored) "on its way" else "could not be sent"}")
            }
        }
    }

    private suspend fun nextBatch(): LoanRecordBatch = collector.next(status(), preferences.get(StringNonKey.ActiveScene))

    fun onRecordsAcked(sequence: Long) {
        if (collector.acked(sequence)) scope.launch { sendMutex.withLock { WatchLoan.link.clear(LoanSlot.RECORDS) } }
    }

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
            tempBasalEnd = tbr?.let { it.timestamp + it.duration },
            stopReason = (WatchLoan.state.value as? WatchLoanState.Stopped)?.reason
        )
    }

    // Hand back

    /**
     * End: the watch's temp basal is cancelled (the phone starts from the scheduled basal), the pump released, and the
     * session goes back with the records. The link keeps it until the phone has it. A release that can not be
     * made tells the loan, which keeps the watch holding.
     */
    fun releaseAndHandBack(epoch: Long) {
        scope.launch {
            val session = release(epoch)
            if (session == null) return@launch
            sendMutex.withLock {
                val handBack = LoanHandBack(epoch, session, nextBatch())
                val text = LoanData.encode(handBack)
                while (!WatchLoan.link.put(LoanSlot.HAND_BACK, text)) delay(HAND_BACK_RETRY_MS)
                WatchLoan.link.clear(LoanSlot.RECORDS)
                aapsLogger.info(LTag.PUMP, "AAPS on watch: pump released, $handBack on its way")
            }
        }
    }

    /** The pump session, or null when the pump could not be released: the loan is told, and the watch keeps it. */
    private suspend fun release(epoch: Long): String? {
        val pump = activePlugin.handoverPump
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

    companion object {

        fun lastGoodLoopAt(context: Context): Long =
            context.getSharedPreferences(STATE_FILE, Context.MODE_PRIVATE).getLong(KEY_LAST_LOOP, 0L)

        private const val STATE_FILE = "aaps_loan_host"
        private const val KEY_LAST_LOOP = "last_loop"
        private const val KEY_STARTED_AT = "started_at"
        private const val KEY_LOOPS = "loops"
        private const val KEY_READINGS = "readings"

        /** The tries, and the last of them, which can take some minutes. */
        private const val RETRY_WAKE_LOCK_MS = PumpContact.RETRY_MS + 5 * 60_000L

        /** A loop is due every 5 minutes. */
        private const val LOOP_MISSED_MS = 6 * 60_000L
        private const val MIN_BATCH_GAP_MS = 60_000L
        private const val LOW_BATTERY = 20
        private const val CRITICAL_BATTERY = 10
        private const val OTHER_CONTROLLER_POLL_MS = 5_000L
        private const val QUEUE_EMPTY_WAIT_MS = 60_000L
        private const val POLL_MS = 500L
        private const val HAND_BACK_RETRY_MS = 5_000L

        /** A bolus or a loop makes several records at once: they go together. */
        private const val CHANGE_WAIT_MS = 3_000L

        /** The loop starts some seconds after a reading is stored, and its pump command keeps the watch awake itself. */
        private const val LOOP_START_MS = 30_000L
        private const val PHONE_READING_WAKE_LOCK_MS = OwnReadingWait.WAIT_MS + LOOP_START_MS + 30_000L

        /** Readings this close in time are the same reading. */
        private const val SAME_READING_MS = 150_000L
    }
}
