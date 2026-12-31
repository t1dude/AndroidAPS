package app.aaps.implementation.handover

import app.aaps.core.data.model.ActiveSceneState
import app.aaps.core.data.model.BS
import app.aaps.core.data.model.GV
import app.aaps.core.data.ue.Action
import app.aaps.core.data.ue.Sources
import app.aaps.core.interfaces.R as InterfacesR
import app.aaps.core.interfaces.alerts.Alerts
import app.aaps.core.interfaces.aps.Loop
import app.aaps.core.interfaces.configuration.Config
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.handover.LOAN_PROTOCOL
import app.aaps.core.interfaces.handover.LoanAlert
import app.aaps.core.interfaces.handover.LoanAudit
import app.aaps.core.interfaces.handover.LoanData
import app.aaps.core.interfaces.handover.LoanGrant
import app.aaps.core.interfaces.handover.LoanHandBack
import app.aaps.core.interfaces.handover.LoanLink
import app.aaps.core.interfaces.handover.LoanRecordBatch
import app.aaps.core.interfaces.handover.LoanRefusal
import app.aaps.core.interfaces.handover.LoanSlot
import app.aaps.core.interfaces.handover.LoanStateStore
import app.aaps.core.interfaces.handover.LoanWatchStatus
import app.aaps.core.interfaces.handover.PhoneLoan
import app.aaps.core.interfaces.handover.PhoneLoanEffect
import app.aaps.core.interfaces.handover.PhoneLoanEvent
import app.aaps.core.interfaces.handover.PhoneLoanMachine
import app.aaps.core.interfaces.handover.PhoneLoanState
import app.aaps.core.interfaces.handover.PumpHandover
import app.aaps.core.interfaces.handover.handoverPump
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.notifications.NotificationId
import app.aaps.core.interfaces.notifications.NotificationManager
import app.aaps.core.interfaces.plugin.ActivePlugin
import app.aaps.core.interfaces.profile.ProfileFunction
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.core.interfaces.queue.CommandQueue
import app.aaps.core.interfaces.resources.ResourceHelper
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.rx.events.EventMobileToWear
import app.aaps.core.interfaces.rx.events.EventPumpStatusChanged
import app.aaps.core.interfaces.rx.weardata.EventData
import app.aaps.core.interfaces.sharedPreferences.KeyValueStore
import app.aaps.core.interfaces.stats.TddCalculator
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.core.keys.LongNonKey
import app.aaps.core.keys.StringNonKey
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.implementation.R
import app.aaps.implementation.scenes.ActiveSceneManager
import app.aaps.implementation.scenes.SceneExecutor
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import java.util.TimeZone
import java.util.UUID
import kotlin.math.abs
import kotlin.time.Duration.Companion.days
import kotlinx.coroutines.CancellationException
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

/**
 * AAPS on watch, the phone's side: runs [PhoneLoanMachine] and its effects.
 *
 * Every event goes through [decide], one at a time: the new state is saved first (the gate in [PhonePumpOwnership]
 * follows it at once), then the effects run in order. The slow effects (release, take) carry their epoch, so a
 * result that comes late never changes a newer loan. Only one of them talks to the pump at a time ([pumpMutex]).
 *
 * What must arrive goes through [LoanLink], the rest as a plain message.
 */
@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
@Inject
class PhoneLoanCoordinator(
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
    private val settings: KeyValueStore,
    private val preferences: Preferences,
    private val link: LoanLink,
    private val notificationManager: NotificationManager,
    private val tddCalculator: TddCalculator,
    private val merger: LoanRecordMerger,
    private val activeSceneManager: ActiveSceneManager,
    private val sceneExecutor: Lazy<SceneExecutor>,
    // Lazy: the loop needs the command queue, which needs the pump ownership
    private val loop: Lazy<Loop>,
    private val alerts: Lazy<Alerts>
) : PhoneLoan {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val mutex = Mutex()
    private val pumpMutex = Mutex()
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

    private var takeAttempts = 0
    private var lendingTimer: Job? = null
    private var noUpdatesTimer: Job? = null
    private var returnLateTimer: Job? = null
    private var leftBehindTimer: Job? = null

    /** After the user is back: the readings come first, so an alarm that is over does not ring. */
    internal var backMs = BACK_MS

    /** The pump should be back on the phone this long after End, and after the start of a take. */
    internal var returnLateMs = RETURN_LATE_MS

    /** The time between two looks at a take that takes long. */
    internal var takeCheckMs = TAKE_CHECK_MS

    /** When the pump driver last said what it does. A long read says so at every record. */
    @Volatile private var lastPumpWork = 0L

    /** At app start, after the plugins. Picks up a loan that was running when the app stopped. */
    fun start() {
        if (started) return
        started = true
        heardUser()
        scope.launch { link.received.collect { onItem(it) } }
        scope.launch { rxBus.toFlow(EventData.LoanRequest::class).collect { onRequest(it) } }
        scope.launch { rxBus.toFlow(EventData.LoanStartRefused::class).collect { if (fresh(it.header)) _refusals.tryEmit(it.reason) } }
        scope.launch { rxBus.toFlow(EventData.LoanEndRefused::class).collect { onEndRefused(it) } }
        scope.launch { rxBus.toFlow(EventData.LoanPing::class).collect { onPing(it) } }
        scope.launch {
            rxBus.toFlow(EventPumpStatusChanged::class).collect { if (it.status == EventPumpStatusChanged.Status.PERFORMING) lastPumpWork = dateUtil.now() }
        }
        scope.launch { watchOtherController() }
        scope.launch { sendReadingsToWatch() }
        scope.launch { resume() }
    }

    // PhoneLoan

    override suspend fun startRefusal(): LoanRefusal? {
        val pump = activePlugin.handoverPump ?: return LoanRefusal.PUMP_NOT_SUPPORTED
        if (ownership.current !is PhoneLoanState.Home) return LoanRefusal.BUSY
        (pump.releaseRefusal() ?: pump.lendRefusal())?.let { return it }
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

    override fun endOnWatch() {
        send(EventData.LoanEndAsk(header(_state.value.epoch)))
        if (_state.value is PhoneLoanState.Lent && returnLateTimer?.isActive != true) armReturnLate(_state.value.epoch)
    }

    /** The watch keeps the pump and loops on. */
    private fun onEndRefused(refused: EventData.LoanEndRefused) {
        if (!fresh(refused.header)) return
        if (_state.value is PhoneLoanState.Lent) returnLateTimer?.cancel()
        _refusals.tryEmit(refused.reason)
    }

    private fun armReturnLate(epoch: Long) {
        returnLateTimer?.cancel()
        returnLateTimer = scope.launch {
            delay(returnLateMs)
            if (_state.value is PhoneLoanState.TakingBack) watchTake(epoch) else decide(PhoneLoanEvent.PumpReturnLate(epoch))
        }
    }

    /** Says once that the phone still reads the pump, and alerts when the read stops or never started. */
    private suspend fun watchTake(epoch: Long) {
        var wasReading: Boolean? = null
        while (true) {
            val reading = readsPump()
            if (reading != wasReading) decide(if (reading) PhoneLoanEvent.PumpReadLong(epoch) else PhoneLoanEvent.PumpReturnLate(epoch))
            wasReading = reading
            delay(takeCheckMs)
        }
    }

    private fun readsPump(): Boolean =
        activePlugin.activePump.isConnected() && dateUtil.now() - lastPumpWork < PUMP_WORK_FRESH_MS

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
                is PhoneLoanEffect.AckHandBack     -> put(LoanSlot.HAND_BACK_ACK, EventData.LoanHandBackAck(header(effect.epoch)))
                is PhoneLoanEffect.Take            -> take(effect.epoch, effect.sessionFromWatch, effect.audit)
                is PhoneLoanEffect.SendRevoke      -> put(LoanSlot.REVOKE, EventData.LoanRevoke(header(effect.epoch)))
                PhoneLoanEffect.CancelTransfers    -> link.clear(LoanSlot.GRANT)
                PhoneLoanEffect.ResumeLoop         -> {
                    sceneExecutor.value.scheduleRunningSceneEnd()
                    scope.launch { runCatching { loop.value.invoke("AAPS on watch: pump back on the phone", allowNotification = true) } }
                }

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
        if (state is PhoneLoanState.TakingBack) armReturnLate(state.epoch) else returnLateTimer?.cancel()
        if (state is PhoneLoanState.Home) _watchStatus.value = null
        // What was kept quiet on a phone that seemed left behind may ring again
        if (state is PhoneLoanState.TakingBack) heardUser(back = true)
        // The grant holds the keys of the pump: it stays no longer than it is needed
        if (state !is PhoneLoanState.Lending) scope.launch { link.clear(LoanSlot.GRANT) }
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

    /** The watch or the sensor was heard. When nothing more comes the phone was left behind, and what rings becomes quiet. */
    private fun heardUser(back: Boolean = false) {
        val now = dateUtil.now()
        val wasLeftBehind = back || ownership.isLeftBehind(now)
        ownership.heardUser(now)
        if (wasLeftBehind) scope.launch {
            delay(backMs)
            alerts.value.checkLeftBehind()
        }
        leftBehindTimer?.cancel()
        leftBehindTimer = scope.launch {
            delay(PhonePumpOwnership.LEFT_BEHIND_MS)
            alerts.value.checkLeftBehind()
        }
    }

    private suspend fun onRequest(request: EventData.LoanRequest) {
        if (!fresh(request.header)) return
        decide(PhoneLoanEvent.RequestReceived(request.requestId, requestRefusal(request), dateUtil.now(), knownEpoch = request.header.epoch))
    }

    /** The phone's own checks of a start the watch asks for. */
    private suspend fun requestRefusal(request: EventData.LoanRequest): LoanRefusal? {
        if (ownership.current !is PhoneLoanState.Home) return null // the machine answers BUSY
        startRefusal()?.let { return it }
        if (request.versionName != config.VERSION_NAME || request.commit != config.HEAD || request.databaseVersion != persistenceLayer.databaseVersion) {
            aapsLogger.warn(LTag.PUMP, "AAPS on watch: the watch has ${request.versionName} ${request.commit}, this phone has ${config.VERSION_NAME} ${config.HEAD}")
            return LoanRefusal.VERSION_MISMATCH
        }
        if (request.timeZone != TimeZone.getDefault().id) return LoanRefusal.TIME_ZONE_DIFFERS
        if (abs(request.header.sentAt - dateUtil.now()) > LoanData.MAX_CLOCK_OFFSET_MS) return LoanRefusal.CLOCK_OFF
        return null
    }

    private fun onPing(ping: EventData.LoanPing) {
        if (ping.header.protocol != LOAN_PROTOCOL) return
        heardUser()
        send(EventData.LoanPong(header(_state.value.epoch), ping.pingId, phoneMayCommand = ownership.mayCommandPump))
    }

    // Release and grant

    /**
     * Cancels the running temp basal (the watch starts from the scheduled basal), releases the pump, and puts the
     * grant in its slot, but only while the saved state is still this loan's.
     */
    private suspend fun release(epoch: Long, requestId: String) {
        // Decided after the lock is free: the next step can be a take, which needs it
        pumpMutex.withLock { releaseLocked(epoch, requestId) }?.let { decide(it) }
    }

    /** Returns what went wrong, null when the grant is on its way or the loan was given up meanwhile. */
    private suspend fun releaseLocked(epoch: Long, requestId: String): PhoneLoanEvent? {
        if (!stillLending(epoch, requestId)) return null
        val pump = activePlugin.handoverPump ?: return PhoneLoanEvent.ReleaseFailed(epoch, LoanRefusal.PUMP_NOT_SUPPORTED)
        val tempBasalCancelled = ownership.handOff {
            if (pumpSync.expectedPumpState().temporaryBasal == null) true
            else commandQueue.cancelTempBasal(enforceNew = true).success
        }
        if (!tempBasalCancelled) return PhoneLoanEvent.ReleaseFailed(epoch, LoanRefusal.RELEASE_FAILED)
        // The cancel and anything else must be done: the session must not move on after it is sent
        withTimeoutOrNull(QUEUE_EMPTY_WAIT_MS) { while (commandQueue.size() > 0 || commandQueue.performing() != null) delay(POLL_MS) }
            ?: return PhoneLoanEvent.ReleaseFailed(epoch, LoanRefusal.PUMP_BUSY)
        (pump.releaseRefusal() ?: pump.lendRefusal())?.let { return PhoneLoanEvent.ReleaseFailed(epoch, it) }
        if (!stillLending(epoch, requestId)) return null
        val delivered = pump.deliveredInsulin()
        val session = pump.release() ?: return PhoneLoanEvent.ReleaseFailed(epoch, LoanRefusal.RELEASE_FAILED)
        saveRelease(ReleaseInfo(epoch, releasedAt = dateUtil.now(), deliveredAtRelease = delivered))
        val grant = try {
            grant(epoch, requestId, pump, session).also { merger.startLoan(epoch, it.history) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            aapsLogger.error(LTag.PUMP, "AAPS on watch: the grant could not be made", e)
            null
        }
        if (!stillLending(epoch, requestId)) return null
        if (grant == null || !link.put(LoanSlot.GRANT, LoanData.encode(grant)))
            return PhoneLoanEvent.GrantFailed(epoch, LoanRefusal.GRANT_FAILED, dateUtil.now())
        // Given up in the moment it was put
        if (!stillLending(epoch, requestId)) link.clear(LoanSlot.GRANT)
        aapsLogger.info(LTag.PUMP, "AAPS on watch: $grant on its way")
        return null
    }

    private suspend fun grant(epoch: Long, requestId: String, pump: PumpHandover, session: String): LoanGrant {
        val history = persistenceLayer.exportLoanHistory(dateUtil.now() - LoanData.HISTORY_DAYS.days.inWholeMilliseconds)
        val now = dateUtil.now()
        return LoanGrant(
            epoch = epoch,
            requestId = requestId,
            expiresAt = now + LoanData.GRANT_LIFETIME_MS,
            phoneTime = now,
            timeZone = TimeZone.getDefault().id,
            driver = pump.handoverDriver,
            session = session,
            settings = settings.getAll().filterKeys { preferences.isExportableKey(it) }.mapNotNull { (key, value) -> value?.let { key to it.toString() } }.toMap(),
            engineeringMode = config.isEngineeringMode(),
            pumpIdentity = pumpIdentity(),
            activeScene = preferences.get(StringNonKey.ActiveScene),
            history = history
        )
    }

    /** The pump this phone takes records from, null when none is registered yet. */
    private fun pumpIdentity(): LoanGrant.PumpIdentity? {
        val type = preferences.get(StringNonKey.ActivePumpType)
        val serial = preferences.get(StringNonKey.ActivePumpSerialNumber)
        if (type.isEmpty() || serial.isEmpty()) return null
        return LoanGrant.PumpIdentity(type, serial, preferences.get(LongNonKey.ActivePumpChangeTimestamp))
    }

    private fun stillLending(epoch: Long, requestId: String): Boolean =
        (ownership.current as? PhoneLoanState.Lending)?.let { it.epoch == epoch && it.requestId == requestId } == true

    // Take

    private suspend fun take(epoch: Long, sessionFromWatch: Boolean, audit: Boolean) =
        decide(pumpMutex.withLock { takeLocked(epoch, sessionFromWatch, audit) })

    private suspend fun takeLocked(epoch: Long, sessionFromWatch: Boolean, audit: Boolean): PhoneLoanEvent {
        val pump = activePlugin.handoverPump
        if (pump == null) {
            aapsLogger.error(LTag.PUMP, "AAPS on watch: the active pump can not be taken back")
            return PhoneLoanEvent.PumpTakeFailed(epoch)
        }
        // The watch's session from its hand back; without it (Take Back, or it could not be read) this phone's own
        val handBack = if (sessionFromWatch) readHandBack(epoch) else null
        val session = handBack?.session
        val checkInsulin = audit || (sessionFromWatch && session == null)
        // Not released: an earlier try took it already, or the loan was given up before the pump was let go
        val recordsComplete = handBack != null && !checkInsulin && !handBack.records.more
        if (pump.isReleased && !pump.take(session, recordsComplete)) return PhoneLoanEvent.PumpTakeFailed(epoch)
        val read = ownership.handOff {
            // At a Take Back the watch's temp basal may still run
            if (checkInsulin) commandQueue.cancelTempBasal(enforceNew = true)
            commandQueue.readStatus("AAPS on watch: the pump is back on this phone")
        }
        if (!read.success) {
            aapsLogger.warn(LTag.PUMP, "AAPS on watch: the pump did not answer after the take: ${read.comment}")
            scheduleTakeRetry(epoch)
            return PhoneLoanEvent.PumpTakeFailed(epoch)
        }
        takeAttempts = 0
        val release = readRelease()
        if (checkInsulin) audit(pump, release)
        // The daily doses of the loan's days are calculated again from the complete records
        release?.let { persistenceLayer.clearCachedTddData(dateUtil.beginOfDay(it.releasedAt)) }
        return PhoneLoanEvent.PumpTaken(epoch)
    }

    /** The pump could not be reached: try again, soon at first, as a second tap on Take Back would. */
    private fun scheduleTakeRetry(epoch: Long) {
        val wait = TAKE_RETRY_MS[minOf(takeAttempts++, TAKE_RETRY_MS.lastIndex)]
        scope.launch {
            delay(wait)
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
            // The Medtrum patch has no counter: its history is read again, which brings the missing records
            if (pump.handoverDriver != PumpHandover.Driver.MEDTRUM) showAudit(LoanAudit(now, 0.0, 0.0, 0.0, LoanAudit.Problem.NO_COUNTER))
            return
        }
        val iCfg = profileFunction.getRunningOrRequestedICfg() ?: return showAudit(LoanAudit(now, 0.0, 0.0, 0.0, LoanAudit.Problem.NO_COUNTER))
        // The pump counts what it pushes out, the records count units: with U200 one of the pump is two
        val given = (deliveredNow - atRelease) * iCfg.concentration
        if (given < -LoanAudit.PULSE) {
            showAudit(LoanAudit(now, deliveredNow, atRelease, 0.0, LoanAudit.Problem.COUNTER_WENT_DOWN))
            return
        }
        val expected = (tddCalculator.calculateInterval(release.releasedAt, now, allowMissingData = true)?.totalAmount ?: 0.0) - release.auditBooked
        val excess = LoanAudit.excess(given, expected)
        aapsLogger.info(LTag.PUMP, "AAPS on watch: audit given $given U, records $expected U, booked $excess U")
        if (excess <= 0.0 && release.auditBooked <= 0.0) return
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
        val text =
            if (audit.booked > 0.0) rh.gs(R.string.loan_audit_booked, rh.gs(InterfacesR.string.format_insulin_units, audit.booked))
            else rh.gs(R.string.loan_audit_not_checked)
        notificationManager.post(NotificationId.LOAN_AUDIT, text)
    }

    /**
     * The pump driver found that the watch used the pump after this phone took it back (a stale watch). The phone
     * keeps looping: it holds the newer loan. It alerts, tells the watch again, and checks the insulin again.
     */
    private suspend fun watchOtherController() {
        var lastSeen: Long? = null
        while (true) {
            delay(OTHER_CONTROLLER_POLL_MS)
            val at = activePlugin.handoverPump?.otherControllerAt?.value
            if (at == null || at == lastSeen || ownership.current !is PhoneLoanState.Home) continue
            lastSeen = at
            notificationManager.post(NotificationId.LOAN_OTHER_CONTROLLER, rh.gs(R.string.loan_other_controller))
            put(LoanSlot.REVOKE, EventData.LoanRevoke(header(_state.value.epoch)))
            activePlugin.handoverPump?.let { audit(it, readRelease()) }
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
            if (changed.any { it.isValid && it.timestamp > dateUtil.now() - READING_MAX_AGE_MS }) heardUser()
            if (ownership.current !is PhoneLoanState.Lent) return@collect
            val newest = changed.filter { it.isValid && it.timestamp > lastSent && it.timestamp > dateUtil.now() - READING_MAX_AGE_MS }.maxByOrNull { it.timestamp } ?: return@collect
            lastSent = newest.timestamp
            send(EventData.LoanPhoneReading(header(_state.value.epoch), newest.timestamp, newest.value, newest.trendArrow.name))
        }
    }

    // The slots of the watch

    private suspend fun onItem(item: LoanLink.Item) {
        try {
            heardUser()
            when (item.slot) {
                LoanSlot.RECORDS   -> LoanData.decodeBatch(item.text)?.let { onBatch(it) } ?: aapsLogger.error(LTag.PUMP, "AAPS on watch: a record batch could not be read")
                LoanSlot.HAND_BACK -> LoanData.decodeHandBack(item.text)?.let { onHandBack(it, item.text) } ?: aapsLogger.error(LTag.PUMP, "AAPS on watch: the hand back could not be read")
                else               -> onMessage(EventData.deserialize(item.text))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            aapsLogger.error(LTag.PUMP, "AAPS on watch: ${item.slot} could not be handled", e)
        }
    }

    /** Started, not awaited: these can lead to a long talk with the pump, and the next item must not wait for it. */
    private fun onMessage(message: EventData) {
        val event = when (message) {
            is EventData.LoanHolding       -> PhoneLoanEvent.HoldingReceived(message.header.epoch, dateUtil.now()).takeIf { fresh(message.header) }
            is EventData.LoanGrantRejected -> PhoneLoanEvent.GrantRejected(message.requestId, message.grantEpoch, message.reason, dateUtil.now()).takeIf { fresh(message.header) }
            is EventData.LoanStopped       -> PhoneLoanEvent.WatchStopped(message.header.epoch, message.reason).takeIf { fresh(message.header) }
            else                           -> null
        } ?: return
        scope.launch { decide(event) }
    }

    private suspend fun onBatch(batch: LoanRecordBatch) {
        // Not acked when a record could not be stored: the watch sends it again. The rest of the batch counts.
        if (merger.merge(batch)) put(LoanSlot.RECORDS_ACK, EventData.LoanRecordsAck(header(batch.epoch), batch.sequence))
        if (_state.value.epoch == batch.epoch) {
            batch.status?.let { _watchStatus.value = it }
            showScene(batch)
        }
        if (_state.value is PhoneLoanState.Lent) armNoUpdates()
        decide(PhoneLoanEvent.RecordsReceived(batch.epoch, dateUtil.now()))
        // A late batch of a loan the phone took back: the audit may have counted these as missing
        val release = readRelease()
        if (release != null && release.epoch == batch.epoch && release.auditBooked > 0.0 && ownership.current is PhoneLoanState.Home)
            activePlugin.handoverPump?.let { audit(it, release) }
    }

    /** The scene that runs on the watch runs on this phone too, so its screens show it and it can be stopped. */
    private suspend fun showScene(batch: LoanRecordBatch) {
        if (ownership.mayCommandPump) return
        val raw = batch.activeScene ?: return
        val scene = activeSceneManager.readActiveState(raw)?.let { it.copy(scopedRecords = merger.phoneRecords(batch.epoch, it.scopedRecords)) }
        if (scene == null) {
            if (raw.isEmpty() && activeSceneManager.isActive()) activeSceneManager.clearActive()
        } else if (scene.withoutNightscoutIds() != activeSceneManager.getActiveState()?.withoutNightscoutIds()) activeSceneManager.setActive(scene)
    }

    /** The Nightscout ids are added on this phone, after its upload. */
    private fun ActiveSceneState.withoutNightscoutIds() =
        copy(scopedRecords = scopedRecords.copy(ttNsId = null, psNsId = null, rmNsId = null, teNsId = null))

    /**
     * The records first, saved; then the decision, whose Take reads the session from the saved hand back.
     *
     * The watch has released the pump, so nobody loops until the phone has it. Nothing here may hold that up: when a
     * record can not be stored the user is told and the insulin is checked at the take, and without the watch's session
     * the phone uses its own.
     */
    private suspend fun onHandBack(handBack: LoanHandBack, text: String) {
        val complete = merger.merge(handBack.records)
        if (!store.write(handBackName(handBack.epoch), text)) aapsLogger.error(LTag.PUMP, "AAPS on watch: the hand back could not be saved, the phone's own session is used")
        val state = _state.value
        if (state.epoch == handBack.epoch) {
            runCatching { showScene(handBack.records) }.onFailure { aapsLogger.error(LTag.PUMP, "AAPS on watch: the scene could not be shown", it) }
            if (!complete && (state is PhoneLoanState.Lent || state is PhoneLoanState.Lending))
                notificationManager.post(NotificationId.LOAN_RECORDS_MISSING, rh.gs(R.string.loan_records_missing))
        }
        scope.launch { decide(PhoneLoanEvent.HandBackReceived(handBack.epoch, dateUtil.now(), recordsMissing = !complete)) }
    }

    private fun readHandBack(epoch: Long): LoanHandBack? =
        (store.read(handBackName(epoch)) as? LoanStateStore.Read.Text)?.let { LoanData.decodeHandBack(it.text) }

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

    private suspend fun put(slot: LoanSlot, data: EventData) {
        link.put(slot, data.serialize())
    }

    private fun alert(alert: LoanAlert) {
        val text = when (alert) {
            LoanAlert.WATCH_DID_NOT_CONFIRM -> R.string.loan_watch_did_not_confirm
            LoanAlert.NO_UPDATES            -> R.string.loan_no_updates
            LoanAlert.WATCH_STOPPED         -> R.string.loan_watch_stopped
            LoanAlert.CANT_REACH_PUMP       -> R.string.loan_cant_reach_pump
            LoanAlert.READING_PUMP          -> R.string.loan_reading_pump
            LoanAlert.HAND_BACK_LATE        -> R.string.loan_hand_back_late
        }
        notificationManager.post(notificationId(alert), rh.gs(text))
    }

    private fun notificationId(alert: LoanAlert) = when (alert) {
        LoanAlert.WATCH_DID_NOT_CONFIRM -> NotificationId.LOAN_WATCH_DID_NOT_CONFIRM
        LoanAlert.NO_UPDATES            -> NotificationId.LOAN_NO_UPDATES
        LoanAlert.WATCH_STOPPED         -> NotificationId.LOAN_WATCH_STOPPED
        LoanAlert.CANT_REACH_PUMP       -> NotificationId.LOAN_CANT_REACH_PUMP
        LoanAlert.READING_PUMP          -> NotificationId.LOAN_READING_PUMP
        LoanAlert.HAND_BACK_LATE        -> NotificationId.LOAN_HAND_BACK_LATE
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

        private const val RELEASE_NAME = "loan_release"
        private const val LENDING_TIMEOUT_MS = 60_000L
        private const val NO_UPDATES_MS = 30 * 60_000L
        private const val RETURN_LATE_MS = 60_000L
        private const val TAKE_CHECK_MS = 5_000L
        private const val BACK_MS = 60_000L
        private const val PUMP_WORK_FRESH_MS = 30_000L
        private const val QUEUE_EMPTY_WAIT_MS = 60_000L
        private const val POLL_MS = 500L
        private const val OTHER_CONTROLLER_POLL_MS = 30_000L
        private const val SEEN_MAX = 500

        /** The waits between two tries to reach the pump at a take back. The last one repeats. */
        private val TAKE_RETRY_MS = listOf(30_000L, 60_000L, 2 * 60_000L, 5 * 60_000L)
        private const val READING_MAX_AGE_MS = 6 * 60_000L
    }
}
