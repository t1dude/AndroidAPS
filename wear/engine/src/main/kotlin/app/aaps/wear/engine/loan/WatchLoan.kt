package app.aaps.wear.engine.loan

import android.content.Context
import android.os.BatteryManager
import androidx.core.app.NotificationManagerCompat
import app.aaps.core.interfaces.handover.LOAN_PROTOCOL
import app.aaps.core.interfaces.handover.LoanData
import app.aaps.core.interfaces.handover.LoanLink
import app.aaps.core.interfaces.handover.LoanRefusal
import app.aaps.core.interfaces.handover.LoanSlot
import app.aaps.core.interfaces.handover.LoanStateCodec
import app.aaps.core.interfaces.handover.LoanStateStore
import app.aaps.core.interfaces.handover.LoanStopReason
import app.aaps.core.interfaces.handover.WatchLoanEffect
import app.aaps.core.interfaces.handover.WatchLoanEvent
import app.aaps.core.interfaces.handover.WatchLoanMachine
import app.aaps.core.interfaces.handover.WatchLoanState
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.rx.weardata.EventData
import app.aaps.database.DATABASE_VERSION
import app.aaps.implementation.handover.FileLoanStateStore
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * AAPS on watch, the watch's side: runs [WatchLoanMachine] and its effects. Lives outside the engine's graph: the
 * watch must know its loan state before the engine is built (at app start, when a grant arrives).
 *
 * Each event goes through [decide], one at a time: the new state is saved first, then the effects run. The
 * engine's gate (`WatchPumpOwnership`) reads [state].
 */
object WatchLoan {

    /** What the engine does for the loan. `WatchEngine` gives it. */
    interface Engine {

        /** Keeps the grant [text] before the watch decides on it, so a restart in between does not lose the pump. */
        fun keepGrant(text: String): Boolean

        /** The grant is not taken: its text goes. */
        fun dropGrant()

        /** Starts the engine from the grant kept with [keepGrant]. */
        fun startFromGrant(epoch: Long)

        /** Cancels the temp basal, releases the pump and sends the hand back. Answers with [onReleased]. */
        fun releaseAndHandBack(epoch: Long)

        /** Sends a record batch now. */
        fun sendRecords()

        fun onRecordsAcked(sequence: Long)

        /** A reading of the phone's sensor link: the engine uses it if its own for that time does not come. */
        fun onPhoneReading(reading: EventData.LoanPhoneReading)

        /** What the user does on the phone while this watch has the pump. */
        fun onCommand(command: EventData.LoanCommand)

        /** The hand back was acked, or the loan stopped: the engine stops (the app restarts without it). */
        fun stop()
    }

    private lateinit var context: Context
    private lateinit var store: LoanStateStore
    private lateinit var send: (EventData) -> Unit

    /** The engine fills its own slots with it: the records and the hand back. */
    lateinit var link: LoanLink
        private set
    private lateinit var log: AAPSLogger
    private lateinit var engine: Engine
    private lateinit var versionName: String
    private lateinit var commit: String
    private lateinit var checks: Checks

    /** What the rest of the watch app knows, for the checks of a start. */
    interface Checks {

        /** When the watch's own link to the sensor last gave a reading. Null when it gave none. */
        val lastOwnReadingAt: Long?

        /**
         * True when the watch may put the app to sleep, also when it has no setting for it: the loop would then run
         * late or stop.
         */
        val batteryRestricted: Boolean
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private val seen = LinkedHashSet<String>()
    private var requestTimer: Job? = null
    @Volatile private var endAskedByPhone = false
    private val pings = ConcurrentHashMap<String, CompletableDeferred<EventData.LoanPong>>()

    private val _state = MutableStateFlow<WatchLoanState>(WatchLoanState.Idle(0))
    val state: StateFlow<WatchLoanState> = _state.asStateFlow()

    /** Why the last start, end or grant did not happen, for the screen. Null when there is nothing to tell. */
    private val _refusal = MutableStateFlow<LoanRefusal?>(null)
    val refusal: StateFlow<LoanRefusal?> = _refusal.asStateFlow()

    /** True while End waits for the phone. */
    private val _waiting = MutableStateFlow(false)
    val waiting: StateFlow<Boolean> = _waiting.asStateFlow()

    val mayCommandPump: Boolean get() = _state.value.mayCommandPump

    fun install(context: Context, versionName: String, commit: String, send: (EventData) -> Unit, link: LoanLink, engine: Engine, checks: Checks, log: AAPSLogger) {
        this.context = context.applicationContext
        this.store = FileLoanStateStore(this.context)
        this.send = send
        this.engine = engine
        this.versionName = versionName
        this.commit = commit
        this.link = link
        this.checks = checks
        this.log = log
        _state.value = when (val read = store.read(LoanStateCodec.WATCH)) {
            LoanStateStore.Read.Missing    -> WatchLoanState.Idle(0)
            LoanStateStore.Read.Unreadable -> WatchLoanState.Stopped(0, LoanStopReason.STATE_UNREADABLE, System.currentTimeMillis())
            is LoanStateStore.Read.Text    -> LoanStateCodec.decodeWatch(read.text) ?: WatchLoanState.Stopped(0, LoanStopReason.STATE_UNREADABLE, System.currentTimeMillis())
        }
        scope.launch { link.received.collect { onItem(it) } }
        // A request that ran when the app stopped is given up: the phone takes its pump back
        (_state.value as? WatchLoanState.Requesting)?.let { scope.launch { decide(WatchLoanEvent.RequestTimedOut(it.requestId)) } }
        if (_state.value is WatchLoanState.Returning) LoanAlarms.armHandBackLate(this.context, System.currentTimeMillis())
    }

    /** True when the engine must run: the watch has the pump, gives it back, or stopped and must say so. */
    val needsEngine: Boolean get() = _state.value is WatchLoanState.Holding || _state.value is WatchLoanState.Returning

    // User actions

    /** Start AAPS on watch, tapped here or asked by the phone ([fromPhone]). */
    fun requestStart(fromPhone: Boolean = false) {
        scope.launch {
            val refusal = startRefusal()
            if (fromPhone && refusal != null) send(EventData.LoanStartRefused(header(_state.value.knownEpoch), refusal))
            _refusal.value = null
            decide(WatchLoanEvent.StartRequested("${watchId()}:${UUID.randomUUID()}", refusal, System.currentTimeMillis()))
        }
    }

    /** This watch's own id, in each of its requests: a grant reaches every watch of the phone, and only one asked. */
    private fun watchId(): String {
        val prefs = context.getSharedPreferences(STATE_FILE, Context.MODE_PRIVATE)
        return prefs.getString(KEY_WATCH_ID, null) ?: UUID.randomUUID().toString().also { prefs.edit().putString(KEY_WATCH_ID, it).commit() }
    }

    /**
     * End AAPS on watch: only with the phone in reach, which a ping finds out (it keeps trying for a while). An end
     * asked by the phone ([fromPhone]) needs none, and the phone hears it when the end does not happen.
     */
    fun requestEnd(fromPhone: Boolean = false) {
        scope.launch {
            _refusal.value = null
            endAskedByPhone = fromPhone
            if (fromPhone) {
                decide(WatchLoanEvent.EndRequested(null, System.currentTimeMillis()))
                return@launch
            }
            _waiting.value = true
            val reachable = try {
                pingPhone(END_PING_WAIT_MS) != null
            } finally {
                _waiting.value = false
            }
            decide(WatchLoanEvent.EndRequested(if (reachable) null else LoanRefusal.PHONE_NOT_IN_REACH, System.currentTimeMillis()))
        }
    }

    fun dismissStopped() {
        scope.launch { decide(WatchLoanEvent.StopDismissed) }
    }

    fun clearRefusal() {
        _refusal.value = null
    }

    /** The watch's own checks of a start. */
    private fun startRefusal(): LoanRefusal? = startRefusal(
        battery = battery(),
        notificationsOn = NotificationManagerCompat.from(context).areNotificationsEnabled(),
        batteryRestricted = checks.batteryRestricted,
        lastOwnReadingAt = checks.lastOwnReadingAt,
        now = System.currentTimeMillis()
    )

    /** Why the watch may not start, null when it may. [battery] is in percent, below 0 when not known. */
    internal fun startRefusal(battery: Int, notificationsOn: Boolean, batteryRestricted: Boolean, lastOwnReadingAt: Long?, now: Long): LoanRefusal? = when {
        battery in 0 until MIN_START_BATTERY                -> LoanRefusal.WATCH_BATTERY_LOW
        !notificationsOn                                    -> LoanRefusal.WATCH_NOTIFICATIONS_OFF
        batteryRestricted                                   -> LoanRefusal.WATCH_BATTERY_RESTRICTED
        (lastOwnReadingAt ?: 0L) < now - FRESH_READING_MS   -> LoanRefusal.WATCH_NO_GLUCOSE
        else                                                -> null
    }

    // From the engine

    fun onTakeFailed(epoch: Long) = scope.launch { decide(WatchLoanEvent.TakeFailed(epoch, System.currentTimeMillis())) }

    fun onOtherController() = scope.launch { decide(WatchLoanEvent.OtherController(System.currentTimeMillis())) }

    fun onReleaseFailed(epoch: Long, reason: LoanRefusal) = scope.launch { decide(WatchLoanEvent.ReleaseFailed(epoch, reason)) }

    /** The alarm of a hand back the phone did not ack in time. Null when there is none now. */
    internal fun onHandBackLate(): Job? =
        (_state.value as? WatchLoanState.Returning)?.let { scope.launch { decide(WatchLoanEvent.HandBackLate(it.epoch)) } }

    /** After a restart in `Holding`: [lastLoopAt] is when the engine last looped. */
    fun checkResume(lastLoopAt: Long) {
        scope.launch {
            val holding = _state.value as? WatchLoanState.Holding ?: return@launch
            if (System.currentTimeMillis() - maxOf(lastLoopAt, holding.since) > RESUME_HORIZON_MS) {
                decide(WatchLoanEvent.ResumeRefused(LoanStopReason.RESUME_TOO_LATE, System.currentTimeMillis()))
                return@launch
            }
            // The phone, if in reach, says whether it took the pump back meanwhile
            pingPhone(RESUME_PING_WAIT_MS)?.let { pong ->
                if (pong.header.epoch > holding.epoch) decide(WatchLoanEvent.RevokeReceived(pong.header.epoch, System.currentTimeMillis()))
            }
        }
    }

    // From the phone

    /** A message from the phone. False when it is not one of the loan's. */
    fun onMessage(data: EventData): Boolean {
        when (data) {
            // Read by every protocol version
            is EventData.LoanRevoke       -> scope.launch { decide(WatchLoanEvent.RevokeReceived(data.header.epoch, System.currentTimeMillis())) }
            is EventData.LoanRefused      -> if (fresh(data.header)) scope.launch { decide(WatchLoanEvent.RefusedReceived(data.requestId, data.reason)) }
            is EventData.LoanStartAsk     -> if (fresh(data.header)) requestStart(fromPhone = true)
            is EventData.LoanEndAsk       -> if (fresh(data.header) && data.header.epoch == heldEpoch()) requestEnd(fromPhone = true)
            // The sequences start again with each loan
            is EventData.LoanRecordsAck   -> if (fresh(data.header) && data.header.epoch == _state.value.knownEpoch) engine.onRecordsAcked(data.sequence)
            is EventData.LoanCommand      -> if (fresh(data.header) && data.header.epoch == heldEpoch()) engine.onCommand(data)
            is EventData.LoanHandBackAck  -> if (fresh(data.header)) scope.launch { decide(WatchLoanEvent.HandBackAcked(data.header.epoch)) }
            is EventData.LoanPong         -> pings.remove(data.pingId)?.complete(data)
            is EventData.LoanPhoneReading -> if (fresh(data.header) && _state.value is WatchLoanState.Holding) engine.onPhoneReading(data)
            else                          -> return false
        }
        return true
    }

    private fun heldEpoch(): Long? = (_state.value as? WatchLoanState.Holding)?.epoch

    private suspend fun onItem(item: LoanLink.Item) {
        try {
            if (item.slot == LoanSlot.GRANT) onGrant(item.text) else onMessage(EventData.deserialize(item.text))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error(LTag.PUMP, "AAPS on watch: ${item.slot} could not be handled", e)
        }
    }

    /**
     * The grant arrived. Checked here; only a grant the machine accepts goes on to the engine. A grant for another
     * watch is left alone: a rejection would make the phone take its pump back from that watch.
     */
    private suspend fun onGrant(text: String) {
        val grant = LoanData.decodeGrant(text)
        if (grant == null) {
            // The phone hears it when the request times out
            log.error(LTag.PUMP, "AAPS on watch: the grant could not be read")
            return
        }
        if (!grant.requestId.startsWith("${watchId()}:")) return
        if (grant.epoch <= _state.value.knownEpoch) return
        val now = System.currentTimeMillis()
        val problem = when {
            now > grant.expiresAt                                       -> LoanRefusal.GRANT_EXPIRED
            abs(now - grant.phoneTime) > LoanData.MAX_CLOCK_OFFSET_MS   -> LoanRefusal.CLOCK_OFF
            grant.timeZone != TimeZone.getDefault().id                  -> LoanRefusal.TIME_ZONE_DIFFERS
            !engine.keepGrant(text)                                     -> LoanRefusal.GRANT_UNREADABLE
            else                                                        -> null
        }
        if (!decide(WatchLoanEvent.GrantReceived(grant.epoch, grant.requestId, problem, now))) engine.dropGrant()
    }

    // The machine

    /** Returns true when the watch takes the pump of a [WatchLoanEvent.GrantReceived]. */
    private suspend fun decide(event: WatchLoanEvent): Boolean {
        var taken = false
        val effects = mutex.withLock {
            val current = _state.value
            val decision = WatchLoanMachine.decide(current, event)
            if (decision.state != current) {
                if (!store.write(LoanStateCodec.WATCH, LoanStateCodec.encode(decision.state))) {
                    log.error(LTag.PUMP, "AAPS on watch: the loan state could not be saved, $event not acted on")
                    return false
                }
                log.info(LTag.PUMP, "AAPS on watch: $current -> ${decision.state} on $event")
                _state.value = decision.state
                if (decision.state !is WatchLoanState.Requesting) requestTimer?.cancel()
                if (current is WatchLoanState.Holding && decision.state !is WatchLoanState.Holding) scope.launch { link.clear(LoanSlot.HOLDING) }
                // It holds the keys of the pump
                if (current is WatchLoanState.Returning) scope.launch { link.clear(LoanSlot.HAND_BACK) }
            }
            decision.effects
        }
        for (effect in effects) {
            when (effect) {
                is WatchLoanEffect.SendRequest        -> {
                    send(EventData.LoanRequest(header(_state.value.knownEpoch), effect.requestId, versionName, DATABASE_VERSION, TimeZone.getDefault().id, commit))
                    requestTimer?.cancel()
                    requestTimer = scope.launch {
                        delay(REQUEST_TIMEOUT_MS)
                        decide(WatchLoanEvent.RequestTimedOut(effect.requestId))
                    }
                }

                is WatchLoanEffect.SendGrantRejected  -> put(LoanSlot.GRANT_REJECTED, EventData.LoanGrantRejected(header(_state.value.knownEpoch), effect.requestId, effect.epoch, effect.reason))
                is WatchLoanEffect.ShowRefused        -> {
                    _refusal.value = effect.reason
                    if (endAskedByPhone && _state.value is WatchLoanState.Holding) send(EventData.LoanEndRefused(header(_state.value.knownEpoch), effect.reason))
                    endAskedByPhone = false
                }

                is WatchLoanEffect.Take               -> {
                    engine.startFromGrant(effect.epoch)
                    taken = true
                }

                is WatchLoanEffect.SendHolding        -> put(LoanSlot.HOLDING, EventData.LoanHolding(header(effect.epoch)))
                is WatchLoanEffect.ReleaseAndHandBack -> engine.releaseAndHandBack(effect.epoch)
                is WatchLoanEffect.SendStopped        -> put(LoanSlot.STOPPED, EventData.LoanStopped(header(effect.epoch), effect.reason))
                WatchLoanEffect.SendRecords           -> engine.sendRecords()
                is WatchLoanEffect.AlertStopped       -> LoanAlarms.stopped(context, effect.reason)
                WatchLoanEffect.ArmNotLooping         -> LoanAlarms.arm(context, System.currentTimeMillis())
                WatchLoanEffect.ArmHandBackLate       -> LoanAlarms.armHandBackLate(context, System.currentTimeMillis())
                WatchLoanEffect.AlertHandBackLate     -> LoanAlarms.handBackLate(context)
                WatchLoanEffect.DisarmNotLooping      -> {
                    LoanAlarms.disarm(context)
                    LoanAlarms.clearStopped(context)
                }

                WatchLoanEffect.StopEngine            -> engine.stop()
            }
        }
        return taken
    }

    // Messages

    private suspend fun put(slot: LoanSlot, data: EventData) {
        link.put(slot, data.serialize())
    }

    private fun fresh(header: EventData.LoanHeader): Boolean {
        if (header.protocol != LOAN_PROTOCOL) {
            log.warn(LTag.PUMP, "AAPS on watch: a message of protocol ${header.protocol} dropped, this build has $LOAN_PROTOCOL")
            return false
        }
        synchronized(seen) {
            if (!seen.add(header.messageId)) return false
            if (seen.size > SEEN_MAX) seen.remove(seen.first())
        }
        return true
    }

    private fun header(epoch: Long) = EventData.LoanHeader(LOAN_PROTOCOL, epoch, UUID.randomUUID().toString(), System.currentTimeMillis())

    /** Asks the phone, again every few seconds, until it answers or [waitMs] has passed. */
    private suspend fun pingPhone(waitMs: Long): EventData.LoanPong? = withTimeoutOrNull(waitMs) {
        var pong: EventData.LoanPong? = null
        while (pong == null) {
            val id = UUID.randomUUID().toString()
            val answer = CompletableDeferred<EventData.LoanPong>()
            pings[id] = answer
            send(EventData.LoanPing(header(_state.value.knownEpoch), id))
            pong = withTimeoutOrNull(PING_RETRY_MS) { answer.await() }
            pings.remove(id)
        }
        pong
    }

    private fun battery(): Int = context.getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1

    private const val STATE_FILE = "aaps_loan_watch"
    private const val KEY_WATCH_ID = "watch_id"

    /** The watch gives up waiting for the grant after this. */
    private const val REQUEST_TIMEOUT_MS = 120_000L

    /** End keeps asking the phone this long. */
    private const val END_PING_WAIT_MS = 25_000L
    private const val RESUME_PING_WAIT_MS = 15_000L
    private const val PING_RETRY_MS = 5_000L

    /** After a restart, the watch carries on only if it looped this recently. */
    private const val RESUME_HORIZON_MS = 6 * 60 * 60_000L

    private const val MIN_START_BATTERY = 30

    /** The watch's own sensor reading must be this fresh to start. */
    private const val FRESH_READING_MS = 6 * 60_000L
    private const val SEEN_MAX = 500
}
