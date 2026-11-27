package app.aaps.wear.engine.loan

import android.content.Context
import android.os.BatteryManager
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import app.aaps.core.interfaces.handover.HandoverSnapshot
import app.aaps.core.interfaces.handover.LOAN_PROTOCOL
import app.aaps.core.interfaces.handover.LoanFiles
import app.aaps.core.interfaces.handover.LoanRefusal
import app.aaps.core.interfaces.handover.LoanStateCodec
import app.aaps.core.interfaces.handover.LoanStateStore
import app.aaps.core.interfaces.handover.LoanStopReason
import app.aaps.core.interfaces.handover.PumpHandover
import app.aaps.core.interfaces.handover.WatchLoanEffect
import app.aaps.core.interfaces.handover.WatchLoanEvent
import app.aaps.core.interfaces.handover.WatchLoanMachine
import app.aaps.core.interfaces.handover.WatchLoanState
import app.aaps.core.interfaces.rx.weardata.EventData
import app.aaps.database.DATABASE_VERSION
import app.aaps.implementation.handover.FileLoanStateStore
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
import java.io.File
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipInputStream
import kotlin.math.abs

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

        /** Starts the engine from the grant [file] (the snapshot), with the pump session in it. */
        fun startFromGrant(file: File, epoch: Long)

        /** Cancels the temp basal, releases the pump and sends the hand back. Answers with [onReleased]. */
        fun releaseAndHandBack(epoch: Long)

        /** Sends a record batch now. */
        fun sendRecords()

        fun onRecordsAcked(sequence: Long)

        /** A reading of the phone's sensor link: the engine uses it if its own for that time does not come. */
        fun onPhoneReading(reading: EventData.LoanPhoneReading)

        /** The hand back was acked, or the loan stopped: the engine stops (the app restarts without it). */
        fun stop()
    }

    private lateinit var context: Context
    private lateinit var store: LoanStateStore
    private lateinit var send: (EventData) -> Unit
    private lateinit var engine: Engine
    private lateinit var versionName: String
    private var lastOwnReadingAt: () -> Long? = { null }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private val seen = LinkedHashSet<String>()
    private var requestTimer: Job? = null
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

    fun install(context: Context, versionName: String, send: (EventData) -> Unit, engine: Engine, lastOwnReadingAt: () -> Long?) {
        this.context = context.applicationContext
        this.store = FileLoanStateStore(this.context)
        this.send = send
        this.engine = engine
        this.versionName = versionName
        this.lastOwnReadingAt = lastOwnReadingAt
        _state.value = when (val read = store.read(LoanStateCodec.WATCH)) {
            LoanStateStore.Read.Missing    -> WatchLoanState.Idle(0)
            LoanStateStore.Read.Unreadable -> WatchLoanState.Stopped(0, LoanStopReason.STATE_UNREADABLE, System.currentTimeMillis())
            is LoanStateStore.Read.Text    -> LoanStateCodec.decodeWatch(read.text) ?: WatchLoanState.Stopped(0, LoanStopReason.STATE_UNREADABLE, System.currentTimeMillis())
        }
        // A request that ran when the app stopped is given up: the phone takes its pump back
        (_state.value as? WatchLoanState.Requesting)?.let { scope.launch { decide(WatchLoanEvent.RequestTimedOut(it.requestId)) } }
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
            decide(WatchLoanEvent.StartRequested(UUID.randomUUID().toString(), refusal, System.currentTimeMillis()))
        }
    }

    /** End AAPS on watch: only with the phone in reach, which a ping finds out (it keeps trying for a while). */
    fun requestEnd() {
        scope.launch {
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
    private fun startRefusal(): LoanRefusal? {
        val battery = battery()
        return when {
            battery in 0 until MIN_START_BATTERY                                                                   -> LoanRefusal.WATCH_BATTERY_LOW
            !NotificationManagerCompat.from(context).areNotificationsEnabled()                                     -> LoanRefusal.WATCH_NOTIFICATIONS_OFF
            context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) != true -> LoanRefusal.WATCH_BATTERY_RESTRICTED
            (lastOwnReadingAt() ?: 0L) < System.currentTimeMillis() - FRESH_READING_MS                             -> LoanRefusal.WATCH_NO_GLUCOSE
            else                                                                                                   -> null
        }
    }

    // From the engine

    fun onTakeFailed(epoch: Long) = scope.launch { decide(WatchLoanEvent.TakeFailed(epoch, System.currentTimeMillis())) }

    fun onOtherController() = scope.launch { decide(WatchLoanEvent.OtherController(System.currentTimeMillis())) }

    fun onReleaseFailed(epoch: Long, reason: LoanRefusal) = scope.launch { decide(WatchLoanEvent.ReleaseFailed(epoch, reason)) }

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
            is EventData.LoanRecordsAck   -> if (fresh(data.header)) engine.onRecordsAcked(data.sequence)
            is EventData.LoanHandBackAck  -> if (fresh(data.header)) scope.launch { decide(WatchLoanEvent.HandBackAcked(data.header.epoch)) }
            is EventData.LoanPong         -> pings.remove(data.pingId)?.complete(data)
            is EventData.LoanPhoneReading -> if (fresh(data.header) && _state.value is WatchLoanState.Holding) engine.onPhoneReading(data)
            else                          -> return false
        }
        return true
    }

    /**
     * The grant arrived (the snapshot with the loan's keys). Checked here; only a grant the machine accepts goes on
     * to the engine. A copy of the one already held is dropped. Returns true when [file] was taken (the engine owns
     * it now); false when the caller may delete it.
     */
    suspend fun onGrant(file: File): Boolean {
        val manifest = readManifest(file)
        val epoch = manifest[LoanFiles.KEY_EPOCH]?.toLongOrNull()
        val requestId = manifest[LoanFiles.KEY_REQUEST_ID]
        if (epoch == null || requestId == null) {
            Log.w(TAG, "AAPS on watch: a snapshot without the loan's keys, not a grant")
            return false
        }
        val now = System.currentTimeMillis()
        val problem = when {
            now > (manifest[LoanFiles.KEY_EXPIRES_AT]?.toLongOrNull() ?: 0L)                                            -> LoanRefusal.GRANT_EXPIRED
            manifest[HandoverSnapshot.KEY_DATABASE_VERSION]?.toIntOrNull() != DATABASE_VERSION                          -> LoanRefusal.VERSION_MISMATCH
            abs(now - (manifest[LoanFiles.KEY_PHONE_TIME]?.toLongOrNull() ?: 0L)) > LoanFiles.MAX_CLOCK_OFFSET_MS       -> LoanRefusal.CLOCK_OFF
            manifest[LoanFiles.KEY_TIME_ZONE] != TimeZone.getDefault().id                                               -> LoanRefusal.TIME_ZONE_DIFFERS
            PumpHandover.Driver.entries.none { it.name == manifest[LoanFiles.KEY_DRIVER] }                              -> LoanRefusal.GRANT_UNREADABLE
            else                                                                                                       -> null
        }
        return decide(WatchLoanEvent.GrantReceived(epoch, requestId, problem, now), grant = file)
    }

    // The machine

    /** [grant] is the grant file of a [WatchLoanEvent.GrantReceived]: a Take effect starts the engine from it. */
    private suspend fun decide(event: WatchLoanEvent, grant: File? = null): Boolean {
        var taken = false
        val effects = mutex.withLock {
            val current = _state.value
            val decision = WatchLoanMachine.decide(current, event)
            if (decision.state != current) {
                if (!store.write(LoanStateCodec.WATCH, LoanStateCodec.encode(decision.state))) {
                    Log.e(TAG, "AAPS on watch: the loan state could not be saved, $event not acted on")
                    return false
                }
                Log.i(TAG, "AAPS on watch: $current -> ${decision.state} on $event")
                _state.value = decision.state
                if (decision.state !is WatchLoanState.Requesting) requestTimer?.cancel()
            }
            decision.effects
        }
        for (effect in effects) {
            when (effect) {
                is WatchLoanEffect.SendRequest        -> {
                    send(EventData.LoanRequest(header(_state.value.knownEpoch), effect.requestId, versionName, DATABASE_VERSION, TimeZone.getDefault().id))
                    requestTimer?.cancel()
                    requestTimer = scope.launch {
                        delay(REQUEST_TIMEOUT_MS)
                        decide(WatchLoanEvent.RequestTimedOut(effect.requestId))
                    }
                }

                is WatchLoanEffect.SendGrantRejected  -> send(EventData.LoanGrantRejected(header(_state.value.knownEpoch), effect.requestId, effect.epoch, effect.reason))
                is WatchLoanEffect.ShowRefused        -> _refusal.value = effect.reason
                is WatchLoanEffect.Take               -> grant?.let {
                    engine.startFromGrant(it, effect.epoch)
                    taken = true
                }

                is WatchLoanEffect.SendHolding        -> send(EventData.LoanHolding(header(effect.epoch)))
                is WatchLoanEffect.ReleaseAndHandBack -> engine.releaseAndHandBack(effect.epoch)
                is WatchLoanEffect.SendStopped        -> send(EventData.LoanStopped(header(effect.epoch), effect.reason))
                WatchLoanEffect.SendRecords           -> engine.sendRecords()
                is WatchLoanEffect.AlertStopped       -> LoanAlarms.stopped(context, effect.reason)
                WatchLoanEffect.ArmNotLooping         -> LoanAlarms.arm(context, System.currentTimeMillis())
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

    private fun fresh(header: EventData.LoanHeader): Boolean {
        if (header.protocol != LOAN_PROTOCOL) {
            Log.w(TAG, "AAPS on watch: a message of protocol ${header.protocol} dropped, this build has $LOAN_PROTOCOL")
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

    private fun readManifest(file: File): Map<String, String> = try {
        ZipInputStream(file.inputStream().buffered()).use { zip ->
            generateSequence { zip.nextEntry }.firstOrNull { it.name == HandoverSnapshot.MANIFEST }?.let { HandoverSnapshot.decodeLines(zip.readBytes().decodeToString()) }
        } ?: emptyMap()
    } catch (e: Exception) {
        Log.e(TAG, "AAPS on watch: the grant could not be read", e)
        emptyMap()
    }

    private fun battery(): Int = context.getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1

    private const val TAG = "AAPS-Engine"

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
