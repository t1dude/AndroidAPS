package app.aaps.implementation.handover

import app.aaps.core.data.model.GV
import android.content.Context
import app.aaps.core.data.model.BS
import app.aaps.core.data.ue.Action
import app.aaps.core.data.ue.Sources
import app.aaps.core.interfaces.aps.Loop
import app.aaps.core.interfaces.configuration.Config
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.handover.HandoverDatabase
import app.aaps.core.interfaces.handover.HandoverSnapshotWriter
import app.aaps.core.interfaces.handover.LOAN_PROTOCOL
import app.aaps.core.interfaces.handover.LoanAlert
import app.aaps.core.interfaces.handover.LoanAudit
import app.aaps.core.interfaces.handover.LoanFiles
import app.aaps.core.interfaces.handover.LoanHandBack
import app.aaps.core.interfaces.handover.LoanRecordBatch
import app.aaps.core.interfaces.handover.LoanRefusal
import app.aaps.core.interfaces.handover.LoanStateStore
import app.aaps.core.interfaces.handover.LoanWatchStatus
import app.aaps.core.interfaces.handover.PhoneLoan
import app.aaps.core.interfaces.handover.PhoneLoanEffect
import app.aaps.core.interfaces.handover.PhoneLoanEvent
import app.aaps.core.interfaces.handover.PhoneLoanMachine
import app.aaps.core.interfaces.handover.PhoneLoanState
import app.aaps.core.interfaces.handover.PumpHandover
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.maintenance.FileListProvider
import app.aaps.core.interfaces.notifications.NotificationId
import app.aaps.core.interfaces.notifications.NotificationManager
import app.aaps.core.interfaces.plugin.ActivePlugin
import app.aaps.core.interfaces.profile.ProfileFunction
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.core.interfaces.queue.CommandQueue
import app.aaps.core.interfaces.resources.ResourceHelper
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.rx.events.EventLoanFileFromWatch
import app.aaps.core.interfaces.rx.events.EventMobileToWear
import app.aaps.core.interfaces.rx.events.EventMobileToWearFile
import app.aaps.core.interfaces.rx.weardata.EventData
import app.aaps.core.interfaces.stats.TddCalculator
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.implementation.R
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlin.math.abs
import app.aaps.core.interfaces.R as InterfacesR

/**
 * AAPS on watch, the phone's side: runs [PhoneLoanMachine] and its effects. See the plan in
 * `.claude/plans/watch-handover.md`.
 *
 * Every event goes through [decide], one at a time: the new state is saved first (the gate in [PhonePumpOwnership]
 * follows it at once), then the effects run in order. The slow effects (release, take) carry their epoch, so a
 * result that comes late never changes a newer loan.
 */
@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
@Inject
class PhoneLoanCoordinator(
    private val context: Context,
    private val aapsLogger: AAPSLogger,
    private val rh: ResourceHelper,
    private val config: Config,
    private val dateUtil: DateUtil,
    private val rxBus: RxBus,
    private val ownership: PhonePumpOwnership,
    private val store: LoanStateStore,
    private val activePlugin: ActivePlugin,
    private val commandQueue: CommandQueue,
    private val pumpSync: PumpSync,
    private val persistenceLayer: PersistenceLayer,
    private val profileFunction: ProfileFunction,
    private val handoverDatabase: HandoverDatabase,
    private val snapshotWriter: HandoverSnapshotWriter,
    private val notificationManager: NotificationManager,
    private val tddCalculator: TddCalculator,
    private val merger: LoanRecordMerger,
    private val fileListProvider: FileListProvider,
    // Lazy: the loop needs the command queue, which needs the pump ownership
    private val loop: Lazy<Loop>
) : PhoneLoan {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private var started = false

    override val state: StateFlow<PhoneLoanState> get() = _state.asStateFlow()
    private val _state = MutableStateFlow(ownership.current ?: PhoneLoanState.Home(0))

    private val _watchStatus = MutableStateFlow<LoanWatchStatus?>(null)
    override val watchStatus: StateFlow<LoanWatchStatus?> = _watchStatus.asStateFlow()

    private val _refusals = MutableSharedFlow<LoanRefusal>(extraBufferCapacity = 4)
    override val refusals: SharedFlow<LoanRefusal> = _refusals.asSharedFlow()

    private val _auditNotice = MutableStateFlow<LoanAudit?>(null)
    override val auditNotice: StateFlow<LoanAudit?> = _auditNotice.asStateFlow()

    /** Messages already handled, by id: a copy is dropped. */
    private val seen = LinkedHashSet<String>()

    private var grantJob: Job? = null
    private var lendingTimer: Job? = null
    private var noUpdatesTimer: Job? = null

    /** At app start, after the plugins. Picks up a loan that was running when the app stopped. */
    fun start() {
        if (started) return
        started = true
        scope.launch { rxBus.toFlow(EventData.LoanRequest::class).collect { onRequest(it) } }
        scope.launch { rxBus.toFlow(EventData.LoanGrantRejected::class).collect { if (fresh(it.header)) decide(PhoneLoanEvent.GrantRejected(it.requestId, it.grantEpoch, it.reason, dateUtil.now())) } }
        scope.launch { rxBus.toFlow(EventData.LoanHolding::class).collect { if (fresh(it.header)) decide(PhoneLoanEvent.HoldingReceived(it.header.epoch, dateUtil.now())) } }
        scope.launch { rxBus.toFlow(EventData.LoanStopped::class).collect { if (fresh(it.header)) decide(PhoneLoanEvent.WatchStopped(it.header.epoch, it.reason)) } }
        scope.launch {
            rxBus.toFlow(EventData.LoanStartRefused::class).collect { if (fresh(it.header)) _refusals.tryEmit(it.reason) }
        }
        scope.launch { rxBus.toFlow(EventData.LoanPing::class).collect { onPing(it) } }
        scope.launch { rxBus.toFlow(EventLoanFileFromWatch::class).collect { onFile(it) } }
        scope.launch { rxBus.toFlow(EventData.MedtrumWatchLog::class).collect { saveWatchLog(it.log) } }
        scope.launch { watchOtherController() }
        scope.launch { sendReadingsToWatch() }
        scope.launch { resume() }
    }

    // PhoneLoan

    override suspend fun startRefusal(): LoanRefusal? {
        val pump = activePlugin.activePump as? PumpHandover ?: return LoanRefusal.PUMP_NOT_SUPPORTED
        if (ownership.current !is PhoneLoanState.Home) return LoanRefusal.BUSY
        pump.releaseRefusal()?.let { return it }
        if (commandQueue.size() > 0 || commandQueue.performing() != null || commandQueue.bolusInQueue()) return LoanRefusal.PUMP_BUSY
        if (profileFunction.getProfile() == null) return LoanRefusal.NO_PROFILE
        if (!persistenceLayer.getRunningModeActiveAt(dateUtil.now()).mode.isClosedLoopOrLgs()) return LoanRefusal.LOOP_NOT_CLOSED
        return null
    }

    override fun startOnWatch() {
        scope.launch {
            startRefusal()?.let {
                _refusals.tryEmit(it)
                return@launch
            }
            send(EventData.LoanStartAsk(header(_state.value.epoch)))
        }
    }

    override fun takeBack() {
        scope.launch {
            // A state that could not be read: the phone does not know the epoch, so it takes one above any the
            // watch can have, and checks the insulin
            if (ownership.current == null) {
                mutex.withLock {
                    val epoch = dateUtil.now()
                    if (!ownership.save(PhoneLoanState.TakingBack(epoch, dateUtil.now(), sessionFromWatch = false, audit = true))) return@launch
                    _state.value = ownership.current ?: return@launch
                }
                runEffects(listOf(PhoneLoanEffect.SendRevoke(_state.value.epoch), PhoneLoanEffect.Take(_state.value.epoch, sessionFromWatch = false, audit = true)))
                return@launch
            }
            decide(PhoneLoanEvent.TakeBackConfirmed(dateUtil.now()))
        }
    }

    override fun dismissAuditNotice() {
        _auditNotice.value = null
        notificationManager.dismiss(NotificationId.LOAN_AUDIT)
    }

    // Events

    private suspend fun decide(event: PhoneLoanEvent) {
        val effects = mutex.withLock {
            val current = ownership.current ?: run {
                aapsLogger.warn(LTag.PUMP, "AAPS on watch: the loan state can not be read, $event ignored")
                return
            }
            val decision = PhoneLoanMachine.decide(current, event)
            if (decision.state != current) {
                if (!ownership.save(decision.state)) {
                    aapsLogger.error(LTag.PUMP, "AAPS on watch: the loan state could not be saved, $event not acted on")
                    return
                }
                aapsLogger.info(LTag.PUMP, "AAPS on watch: $current -> ${decision.state} on $event")
                _state.value = decision.state
                onStateChanged(decision.state)
            }
            decision.effects
        }
        runEffects(effects)
    }

    private suspend fun runEffects(effects: List<PhoneLoanEffect>) {
        for (effect in effects) {
            when (effect) {
                is PhoneLoanEffect.Release         -> release(effect.epoch, effect.requestId)
                is PhoneLoanEffect.SendRefused     -> send(EventData.LoanRefused(header(_state.value.epoch), effect.requestId, effect.reason))
                is PhoneLoanEffect.ShowRefused     -> _refusals.tryEmit(effect.reason)
                is PhoneLoanEffect.AckHandBack     -> send(EventData.LoanHandBackAck(header(effect.epoch)))
                is PhoneLoanEffect.Take            -> take(effect.epoch, effect.sessionFromWatch, effect.audit)
                is PhoneLoanEffect.SendRevoke      -> send(EventData.LoanRevoke(header(effect.epoch)))
                PhoneLoanEffect.CancelTransfers    -> grantJob?.cancel()
                PhoneLoanEffect.ResumeLoop         -> scope.launch { runCatching { loop.value.invoke("AAPS on watch: pump back on the phone", allowNotification = true) } }
                is PhoneLoanEffect.Alert           -> alert(effect.alert)
                is PhoneLoanEffect.ClearAlert      -> notificationManager.dismiss(notificationId(effect.alert))
            }
        }
    }

    private fun onStateChanged(state: PhoneLoanState) {
        lendingTimer?.cancel()
        if (state is PhoneLoanState.Lending)
            lendingTimer = scope.launch {
                delay(LENDING_TIMEOUT_MS)
                decide(PhoneLoanEvent.LendingTimedOut)
            }
        if (state is PhoneLoanState.Lent) armNoUpdates() else noUpdatesTimer?.cancel()
        if (state is PhoneLoanState.Home) _watchStatus.value = null
    }

    private fun armNoUpdates() {
        noUpdatesTimer?.cancel()
        noUpdatesTimer = scope.launch {
            while (true) {
                delay(NO_UPDATES_MS)
                decide(PhoneLoanEvent.NoUpdatesTimedOut)
            }
        }
    }

    private suspend fun onRequest(request: EventData.LoanRequest) {
        if (!fresh(request.header)) return
        decide(PhoneLoanEvent.RequestReceived(request.requestId, requestRefusal(request), dateUtil.now()))
    }

    /** The phone's own checks of a start the watch asks for. */
    private suspend fun requestRefusal(request: EventData.LoanRequest): LoanRefusal? {
        if (ownership.current !is PhoneLoanState.Home) return null // the machine answers BUSY
        startRefusal()?.let { return it }
        if (request.versionName != config.VERSION_NAME || request.databaseVersion != handoverDatabase.version) return LoanRefusal.VERSION_MISMATCH
        if (request.timeZone != TimeZone.getDefault().id) return LoanRefusal.TIME_ZONE_DIFFERS
        if (abs(request.header.sentAt - dateUtil.now()) > LoanFiles.MAX_CLOCK_OFFSET_MS) return LoanRefusal.CLOCK_OFF
        return null
    }

    private fun onPing(ping: EventData.LoanPing) {
        if (ping.header.protocol != LOAN_PROTOCOL) return
        send(EventData.LoanPong(header(_state.value.epoch), ping.pingId, phoneMayCommand = ownership.mayCommandPump))
    }

    // Release and grant

    /**
     * Cancels the running temp basal (the watch starts from the scheduled basal), releases the pump, and sends the
     * grant: the snapshot with the pump session. It goes again every few seconds until the watch answers or the grant
     * expires, and only while the saved state is still this loan's.
     */
    private suspend fun release(epoch: Long, requestId: String) {
        val pump = activePlugin.activePump as? PumpHandover ?: return decide(PhoneLoanEvent.ReleaseFailed(epoch, LoanRefusal.PUMP_NOT_SUPPORTED))
        val tempBasalCancelled = ownership.handOff {
            if (pumpSync.expectedPumpState().temporaryBasal == null) true
            else commandQueue.cancelTempBasal(enforceNew = true).success
        }
        if (!tempBasalCancelled) return decide(PhoneLoanEvent.ReleaseFailed(epoch, LoanRefusal.RELEASE_FAILED))
        // The cancel and anything else must be done: the session must not move on after it is sent
        withTimeoutOrNull(QUEUE_EMPTY_WAIT_MS) { while (commandQueue.size() > 0 || commandQueue.performing() != null) delay(POLL_MS) }
        pump.releaseRefusal()?.let { return decide(PhoneLoanEvent.ReleaseFailed(epoch, it)) }
        val delivered = pump.deliveredInsulin()
        val session = pump.release() ?: return decide(PhoneLoanEvent.ReleaseFailed(epoch, LoanRefusal.RELEASE_FAILED))
        saveRelease(ReleaseInfo(epoch, releasedAt = dateUtil.now(), deliveredAtRelease = delivered))
        val now = dateUtil.now()
        val expiresAt = now + LoanFiles.GRANT_LIFETIME_MS
        val manifest = mapOf(
            LoanFiles.KEY_EPOCH to epoch.toString(),
            LoanFiles.KEY_REQUEST_ID to requestId,
            LoanFiles.KEY_EXPIRES_AT to expiresAt.toString(),
            LoanFiles.KEY_PHONE_TIME to now.toString(),
            LoanFiles.KEY_TIME_ZONE to TimeZone.getDefault().id,
            LoanFiles.KEY_DRIVER to pump.handoverDriver.name
        )
        val file = File(context.cacheDir, GRANT_FILE)
        if (!snapshotWriter.write(file.absolutePath, session, manifest)) return decide(PhoneLoanEvent.GrantFailed(epoch, LoanRefusal.GRANT_FAILED, dateUtil.now()))
        grantJob?.cancel()
        grantJob = scope.launch {
            while (stillLending(epoch, requestId) && dateUtil.now() < expiresAt) {
                aapsLogger.info(LTag.PUMP, "AAPS on watch: grant of loan $epoch sent (${file.length() / 1024} KB)")
                rxBus.send(EventMobileToWearFile(file.absolutePath, LoanFiles.GRANT_CHANNEL_PATH))
                delay(GRANT_RESEND_MS)
            }
        }
    }

    private fun stillLending(epoch: Long, requestId: String): Boolean =
        (ownership.current as? PhoneLoanState.Lending)?.let { it.epoch == epoch && it.requestId == requestId } == true

    // Take

    private suspend fun take(epoch: Long, sessionFromWatch: Boolean, audit: Boolean) {
        val pump = activePlugin.activePump as? PumpHandover
        if (pump == null) {
            aapsLogger.error(LTag.PUMP, "AAPS on watch: the active pump can not be taken back")
            return decide(PhoneLoanEvent.PumpTakeFailed(epoch))
        }
        // The watch's session from its hand back; without it (Take Back, or it could not be read) this phone's own
        val session = if (sessionFromWatch) readHandBack(epoch)?.session else null
        val checkInsulin = audit || (sessionFromWatch && session == null)
        if (!pump.take(session)) return decide(PhoneLoanEvent.PumpTakeFailed(epoch))
        val read = ownership.handOff {
            // At a Take Back the watch's temp basal may still run
            if (checkInsulin) commandQueue.cancelTempBasal(enforceNew = true)
            commandQueue.readStatus("AAPS on watch: the pump is back on this phone")
        }
        if (!read.success) {
            aapsLogger.warn(LTag.PUMP, "AAPS on watch: the pump did not answer after the take: ${read.comment}")
            scheduleTakeRetry(epoch)
            return decide(PhoneLoanEvent.PumpTakeFailed(epoch))
        }
        val release = readRelease()
        if (checkInsulin) audit(pump, release)
        // The daily doses of the loan's days are calculated again from the complete records
        release?.let { persistenceLayer.clearCachedTddData(dateUtil.beginOfDay(it.releasedAt)) }
        decide(PhoneLoanEvent.PumpTaken(epoch))
    }

    /** The pump could not be reached: try again in a while, as a second tap on Take Back would. */
    private fun scheduleTakeRetry(epoch: Long) {
        scope.launch {
            delay(TAKE_RETRY_MS)
            if ((ownership.current as? PhoneLoanState.TakingBack)?.epoch == epoch) decide(PhoneLoanEvent.TakeBackConfirmed(dateUtil.now()))
        }
    }

    /**
     * The insulin the pump gave since the release, against the records the phone has for the same time. More given
     * than recorded is booked as a bolus (IOB errs high), shown in a notice. A pump without a counter (Medtrum) has
     * its history read again at the take instead.
     */
    private suspend fun audit(pump: PumpHandover, release: ReleaseInfo?) {
        val now = dateUtil.now()
        val deliveredNow = pump.deliveredInsulin()
        val atRelease = release?.deliveredAtRelease
        if (deliveredNow == null || atRelease == null || release == null) {
            aapsLogger.info(LTag.PUMP, "AAPS on watch: no delivered counter, no audit (records only)")
            return
        }
        val given = deliveredNow - atRelease
        if (given < -LoanAudit.PULSE) {
            showAudit(LoanAudit(now, deliveredNow, atRelease, 0.0, LoanAudit.Problem.COUNTER_WENT_DOWN))
            return
        }
        val expected = (tddCalculator.calculateInterval(release.releasedAt, now, allowMissingData = true)?.totalAmount ?: 0.0) - release.auditBooked
        val excess = LoanAudit.excess(given, expected)
        aapsLogger.info(LTag.PUMP, "AAPS on watch: audit given $given U, records $expected U, booked $excess U")
        if (excess <= 0.0 && release.auditBooked <= 0.0) return
        val iCfg = profileFunction.getRunningOrRequestedICfg() ?: return
        val bolus = BS(
            id = release.auditBolusId,
            timestamp = release.auditBolusAt.takeIf { it > 0 } ?: now,
            amount = excess,
            type = BS.Type.NORMAL,
            notes = rh.gs(R.string.loan_audit_bolus_note),
            iCfg = iCfg,
            isValid = excess > 0.0
        )
        val result = persistenceLayer.insertOrUpdateBolus(bolus, Action.BOLUS, Sources.Aaps)
        val id = (result.inserted.firstOrNull() ?: result.updated.firstOrNull())?.id ?: release.auditBolusId
        saveRelease(release.copy(auditBooked = excess, auditBolusId = id, auditBolusAt = bolus.timestamp))
        if (excess > 0.0) showAudit(LoanAudit(now, given, expected, excess))
    }

    private fun showAudit(audit: LoanAudit) {
        _auditNotice.value = audit
        if (audit.booked > 0.0) notificationManager.post(NotificationId.LOAN_AUDIT, rh.gs(R.string.loan_audit_booked, rh.gs(InterfacesR.string.format_insulin_units, audit.booked)))
    }

    /**
     * The pump driver found that the watch used the pump after this phone took it back (a stale watch). The phone
     * keeps looping: it holds the newer loan. It alerts, tells the watch again, and checks the insulin again.
     */
    private suspend fun watchOtherController() {
        var lastSeen: Long? = null
        while (true) {
            delay(OTHER_CONTROLLER_POLL_MS)
            val at = (activePlugin.activePump as? PumpHandover)?.otherControllerAt?.value
            if (at == null || at == lastSeen || ownership.current !is PhoneLoanState.Home) continue
            lastSeen = at
            notificationManager.post(NotificationId.LOAN_OTHER_CONTROLLER, rh.gs(R.string.loan_other_controller))
            send(EventData.LoanRevoke(header(_state.value.epoch)))
            (activePlugin.activePump as? PumpHandover)?.let { audit(it, readRelease()) }
        }
    }

    /**
     * While the watch has the pump, each new reading of the phone's own sensor goes to the watch as well: the watch
     * uses it when it missed its own. The readings the watch sent back are the same readings, by time, and change
     * nothing there.
     */
    private suspend fun sendReadingsToWatch() {
        var lastSent = 0L
        persistenceLayer.observeChanges(GV::class).collect { changed ->
            if (ownership.current !is PhoneLoanState.Lent) return@collect
            val newest = changed.filter { it.isValid && it.timestamp > lastSent && it.timestamp > dateUtil.now() - READING_MAX_AGE_MS }.maxByOrNull { it.timestamp } ?: return@collect
            lastSent = newest.timestamp
            send(EventData.LoanPhoneReading(header(_state.value.epoch), newest.timestamp, newest.value, newest.trendArrow.name))
        }
    }

    // Files from the watch

    private suspend fun onFile(event: EventLoanFileFromWatch) {
        val file = File(event.path)
        try {
            val text = file.readText()
            when (event.channelPath) {
                LoanFiles.RECORDS_CHANNEL_PATH   -> LoanFiles.decodeBatch(text)?.let { onBatch(it) }
                    ?: aapsLogger.error(LTag.PUMP, "AAPS on watch: a record batch could not be read")

                LoanFiles.HAND_BACK_CHANNEL_PATH -> LoanFiles.decodeHandBack(text)?.let { onHandBack(it, text) }
                    ?: aapsLogger.error(LTag.PUMP, "AAPS on watch: the hand back could not be read")
            }
        } catch (e: Exception) {
            aapsLogger.error(LTag.PUMP, "AAPS on watch: a file from the watch could not be read", e)
        } finally {
            file.delete()
        }
    }

    private suspend fun onBatch(batch: LoanRecordBatch) {
        if (!merger.merge(batch)) return
        send(EventData.LoanRecordsAck(header(batch.epoch), batch.sequence))
        batch.status?.let { status -> if (_state.value.epoch == batch.epoch) _watchStatus.value = status }
        if (_state.value is PhoneLoanState.Lent) armNoUpdates()
        decide(PhoneLoanEvent.RecordsReceived(batch.epoch, dateUtil.now()))
        // A late batch of a loan the phone took back: the audit may have counted these as missing
        val release = readRelease()
        if (release != null && release.epoch == batch.epoch && release.auditBooked > 0.0 && ownership.current is PhoneLoanState.Home)
            (activePlugin.activePump as? PumpHandover)?.let { audit(it, release) }
    }

    /** The records first, saved; then the decision, whose Take reads the session from the saved hand back. */
    private suspend fun onHandBack(handBack: LoanHandBack, text: String) {
        if (!merger.merge(handBack.records)) return
        if (!store.write(handBackName(handBack.epoch), text)) return
        decide(PhoneLoanEvent.HandBackReceived(handBack.epoch, dateUtil.now()))
    }

    private fun readHandBack(epoch: Long): LoanHandBack? =
        (store.read(handBackName(epoch)) as? LoanStateStore.Read.Text)?.let { LoanFiles.decodeHandBack(it.text) }

    // A loan that was running when the app stopped

    private suspend fun resume() {
        val current = ownership.current
        if (current == null) {
            aapsLogger.error(LTag.PUMP, "AAPS on watch: the loan state can not be read")
            notificationManager.post(NotificationId.LOAN_STATE_UNREADABLE, rh.gs(R.string.loan_state_unreadable))
            return
        }
        _state.value = current
        onStateChanged(current)
        when (current) {
            is PhoneLoanState.Lending    -> alert(LoanAlert.WATCH_DID_NOT_CONFIRM)
            is PhoneLoanState.TakingBack -> take(current.epoch, current.sessionFromWatch, current.audit)
            else                         -> Unit
        }
    }

    // Messages

    private fun fresh(header: EventData.LoanHeader): Boolean {
        if (header.protocol != LOAN_PROTOCOL) {
            aapsLogger.warn(LTag.PUMP, "AAPS on watch: a message of protocol ${header.protocol} dropped, this build has $LOAN_PROTOCOL")
            return false
        }
        synchronized(seen) {
            if (!seen.add(header.messageId)) return false
            if (seen.size > SEEN_MAX) seen.remove(seen.first())
        }
        return true
    }

    private fun header(epoch: Long) = EventData.LoanHeader(LOAN_PROTOCOL, epoch, UUID.randomUUID().toString(), dateUtil.now())

    private fun send(data: EventData) {
        aapsLogger.debug(LTag.PUMP, "AAPS on watch: to the watch $data")
        rxBus.send(EventMobileToWear(data))
    }

    private fun alert(alert: LoanAlert) {
        val text = when (alert) {
            LoanAlert.WATCH_DID_NOT_CONFIRM -> R.string.loan_watch_did_not_confirm
            LoanAlert.NO_UPDATES            -> R.string.loan_no_updates
            LoanAlert.WATCH_STOPPED         -> R.string.loan_watch_stopped
            LoanAlert.CANT_REACH_PUMP       -> R.string.loan_cant_reach_pump
        }
        notificationManager.post(notificationId(alert), rh.gs(text))
    }

    private fun notificationId(alert: LoanAlert) = when (alert) {
        LoanAlert.WATCH_DID_NOT_CONFIRM -> NotificationId.LOAN_WATCH_DID_NOT_CONFIRM
        LoanAlert.NO_UPDATES            -> NotificationId.LOAN_NO_UPDATES
        LoanAlert.WATCH_STOPPED         -> NotificationId.LOAN_WATCH_STOPPED
        LoanAlert.CANT_REACH_PUMP       -> NotificationId.LOAN_CANT_REACH_PUMP
    }

    /** The watch's log, next to the exports in the AAPS handover folder. */
    private fun saveWatchLog(log: String) {
        if (log.isBlank()) return
        val dir = fileListProvider.ensureHandoverDirExists() ?: return
        val name = WATCH_LOG_PREFIX + SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US).format(Date()) + ".txt"
        runCatching {
            val file = dir.createFile("text/plain", name) ?: error("could not create $name")
            context.contentResolver.openOutputStream(file.uri)?.use { it.write(log.toByteArray()) } ?: error("could not write $name")
        }.onSuccess { aapsLogger.info(LTag.PUMP, "AAPS on watch: watch log saved as handover/$name") }
            .onFailure { aapsLogger.error(LTag.PUMP, "AAPS on watch: the watch log could not be saved", it) }
    }

    // What the phone keeps of the release, for the take and the audit

    @Serializable
    private data class ReleaseInfo(
        val epoch: Long,
        val releasedAt: Long,
        val deliveredAtRelease: Double?,
        val auditBooked: Double = 0.0,
        val auditBolusId: Long = 0L,
        val auditBolusAt: Long = 0L
    )

    private fun saveRelease(info: ReleaseInfo) {
        store.write(RELEASE_NAME, json.encodeToString(ReleaseInfo.serializer(), info))
    }

    private fun readRelease(): ReleaseInfo? =
        (store.read(RELEASE_NAME) as? LoanStateStore.Read.Text)?.let { runCatching { json.decodeFromString(ReleaseInfo.serializer(), it.text) }.getOrNull() }

    private fun handBackName(epoch: Long) = "loan_hand_back_$epoch"

    companion object {

        private const val GRANT_FILE = "handover/grant.zip"
        private const val RELEASE_NAME = "loan_release"
        private const val WATCH_LOG_PREFIX = "AAPS_watch_log_"
        private const val LENDING_TIMEOUT_MS = 60_000L
        private const val NO_UPDATES_MS = 30 * 60_000L
        private const val GRANT_RESEND_MS = 10_000L
        private const val QUEUE_EMPTY_WAIT_MS = 60_000L
        private const val POLL_MS = 500L
        private const val TAKE_RETRY_MS = 5 * 60_000L
        private const val OTHER_CONTROLLER_POLL_MS = 30_000L
        private const val SEEN_MAX = 500
        private const val READING_MAX_AGE_MS = 6 * 60_000L
    }
}
