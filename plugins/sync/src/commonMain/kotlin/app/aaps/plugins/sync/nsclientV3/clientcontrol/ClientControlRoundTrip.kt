package app.aaps.plugins.sync.nsclientV3.clientcontrol

import app.aaps.core.data.json.OrgJsonCompat.optJsonObjectCompat
import app.aaps.core.interfaces.alerts.Alerts
import app.aaps.core.interfaces.alerts.CoreAlert
import app.aaps.core.interfaces.clientcontrol.ActionProgress
import app.aaps.core.interfaces.clientcontrol.ClientControlActionDispatcher
import app.aaps.core.interfaces.clientcontrol.FailureReason
import app.aaps.core.interfaces.clientcontrol.PendingAction
import app.aaps.core.interfaces.configuration.Config
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.nsclient.NSClientRepository
import app.aaps.core.interfaces.pump.BolusProgressData
import app.aaps.core.interfaces.resources.TextResolver
import app.aaps.core.interfaces.scenes.ClientControlSendResult
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.core.nssdk.localmodel.clientcontrol.AckEnvelope
import app.aaps.core.nssdk.localmodel.clientcontrol.AckPhase
import app.aaps.core.nssdk.localmodel.clientcontrol.AckStatus
import app.aaps.core.nssdk.localmodel.clientcontrol.ClientControlMessage
import app.aaps.core.nssdk.localmodel.clientcontrol.PongPayload
import app.aaps.core.nssdk.localmodel.clientcontrol.ProgressEnvelope
import app.aaps.core.nssdk.utils.ClientControlCrypto
import app.aaps.plugins.sync.nsclientV3.NSClientV3Plugin
import app.aaps.plugins.sync.nsclientV3.clientcontrol.ClientControlRoundTrip.Companion.PROPAGATION_MARGIN_MS
import app.aaps.plugins.sync.nsclientV3.clientcontrol.ClientControlRoundTrip.Companion.ROUND_TRIP_TTL_MS
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import dev.zacsweers.metro.binding
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Client-side round-trip coordinator: sends a command via [ClientControlPublisher.publishTracked] and
 * resolves the master's two-step [AckEnvelope] into an [ActionProgress] stream.
 *
 * Wait window is principled — derived from the command's [validUntil] ([ROUND_TRIP_TTL_MS]) plus
 * [PROPAGATION_MARGIN_MS] for the Done ack to travel back. If the master goes unreachable mid-wait we
 * short-circuit to [ActionProgress.Unconfirmed] rather than burning the whole timeout. ACKs arrive via
 * [onAckDoc] (WS push); a single [pollAck] is the last-chance fallback before declaring Unconfirmed.
 *
 * ACK events are buffered with replay so an ack landing in the narrow window between publish and the
 * collector starting is not lost; the per-counter filter discards anything not for the live request.
 */
@OptIn(ExperimentalAtomicApi::class)
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class, binding = binding<ClientControlActionDispatcher>())
@Inject
class ClientControlRoundTrip(
    private val publisher: ClientControlPublisher,
    private val pairingRepository: ClientPairingRepository,
    private val nsClientV3Plugin: () -> NSClientV3Plugin,
    private val nsClientRepository: NSClientRepository,
    private val config: Config,
    private val dateUtil: DateUtil,
    private val alerts: Alerts,
    private val rh: TextResolver,
    private val bolusProgressData: BolusProgressData,
    private val aapsLogger: AAPSLogger,
    private val masterDocVerifier: MasterDocVerifier,
    private val watchLink: WatchCommandLink,
    // Plain CoroutineScope, the same object as @ApplicationScope:
    // AppCoroutineBindings.unqualifiedAppScope provides the same scope unqualified.
    private val appScope: CoroutineScope
) : ClientControlActionDispatcher {

    companion object {

        // The command travels over a live WS to the master and back — a healthy round trip is
        // sub-second, so "fast or never": wait ~10 s total, then treat it as unconfirmed. Validity (8 s)
        // is shorter than the client's give-up (8 s + 2 s margin) so the master never applies a command
        // AFTER the client has stopped waiting; the 2 s margin (and pollAck) catch a last-moment ack.
        const val ROUND_TRIP_TTL_MS = 8_000L

        // A pump-direct commit (a TBR / extended-bolus SET or CANCEL) blocks the master's confirm() until the pump
        // actually enacts it. Unlike a bolus (whose DELIVERY can take minutes — hence its queue-ack + progress mirror),
        // a TBR/cancel is bounded by the master↔pump CONNECTION time (a BLE reconnect is at most ~1 min), and the real
        // enacted result (Ok/Failed) is worth waiting for. So these get a 1-min window; the master enforces the matching
        // validUntil, so it still never applies AFTER the client gives up.
        const val PUMP_ROUND_TRIP_TTL_MS = 60_000L
        const val PROPAGATION_MARGIN_MS = 2_000L
        const val PING_TTL_MS = 10_000L
    }

    private val json = Json { ignoreUnknownKeys = true }

    // Single command in flight at a time: one shared ACK identifier per client, so two concurrent
    // round-trips would race on it. Set when a dispatch starts collecting, cleared in its finally
    // (including cancellation / "stop waiting").
    private val inFlight = AtomicBoolean(false)

    // replay = 2 covers the only race that needs it (the Executing + Done acks for the SINGLE in-flight command can
    // land between publish and collect). The per-counter filter in dispatch() is the real guard; a small replay keeps
    // stale acks from a prior command from lingering in the buffer.
    private val ackEvents = MutableSharedFlow<AckEnvelope>(replay = 2, extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    // Drops a late/out-of-order progress frame (NS can re-deliver or reorder).
    @Volatile private var lastProgressTs = 0L

    private val progressMirror = RemoteBolusProgress(bolusProgressData, aapsLogger, appScope)

    init {
        // Client→master alarm-clear (one-directional, by design): when the user answers the relayed
        // bolus-delivery-failure alarm HERE, tell the master to clear its own copy. The reverse is deliberately NOT
        // done — the master silencing its alarm must not rob the remote initiator of its failed-bolus notice. Best-effort
        // fire-and-forget; app-lifetime scope (singleton, no cancel). Gated to clients so a master never signals itself.
        if (config.AAPSCLIENT) appScope.launch {
            var present = false
            alerts.active.collect { list ->
                // An event alert leaves the list when the user answers it
                val showing = list.any { it.kind == CoreAlert.BOLUS_FAILED }
                if (present && !showing) {
                    val result = publisher.publish(ClientControlMessage.DismissAlarm)
                    nsClientRepository.addLog("► CLIENTCTL", "dismiss_alarm relay: ${result::class.simpleName}")
                }
                present = showing
            }
        }
    }

    /**
     * WS-push entry for a master ACK doc (`aaps_clientcontrol_ack_<clientId>`). Parses, checks it is
     * addressed to this client, verifies the signature against the paired master secret (a forged
     * "Ok" must not surface as Applied), and republishes to the in-process [ackEvents].
     */
    suspend fun onAckDoc(doc: JsonObject) {
        val ackObj = doc.optJsonObjectCompat("ack") ?: return
        val ack = runCatching { json.decodeFromJsonElement(AckEnvelope.serializer(), ackObj) }.getOrNull() ?: run {
            aapsLogger.error(LTag.NSCLIENT, "ClientControl: malformed ACK doc")
            return
        }
        val clientId = pairingRepository.currentPairing()?.clientId ?: return
        if (ack.clientId != clientId) return // ack for a different client sharing this NS
        if (!signedByMaster { ClientControlCrypto.verifyAck(it, ack) }) {
            aapsLogger.error(LTag.NSCLIENT, "ClientControl: ACK signature invalid (counter=${ack.commandCounter})")
            return
        }
        // Any authenticated ACK (a ping pong, or any command result) proves the master is alive right
        // now — feed the liveness clock so masterReachable clears the offline banner without waiting
        // for the next devicestatus heartbeat.
        nsClientV3Plugin().bumpMasterSignal(dateUtil.now())
        nsClientRepository.addLog("◄ CLIENTCTL", "ack ${ack.phase}/${ack.status} counter=${ack.commandCounter}" + (ack.reason?.let { " ($it)" } ?: ""))
        // A pong carries the master's key for its settings docs. Other payloads (a prepared bolus, a failure text) have
        // no such field, or are not JSON at all.
        if (ack.phase == AckPhase.Done && ack.status == AckStatus.Ok)
            ack.payload?.let { runCatching { json.decodeFromString(PongPayload.serializer(), it) }.getOrNull() }?.signingKey
                ?.let { masterDocVerifier.keepKey(it) }
        // A late Delivery/Failed ack relays an async bolus failure the master only learned AFTER its Done ack —
        // raise the alarm here. It is NOT a round-trip response (the commit already terminated), so it does
        // not feed ackEvents; the master itself alarmed locally too (executor, phase 1a).
        if (ack.phase == AckPhase.Delivery) {
            if (ack.status == AckStatus.Failed) {
                alerts.raiseDeliveryFailure(ack, dateUtil.now())
            }
            return
        }
        ackEvents.tryEmit(ack)
    }

    /**
     * WS-push entry for a master→client bolus-progress frame. Verifies the signature (a forged "100% delivered"
     * must not be believable), drops a late/out-of-order frame, then drives the client's OWN [BolusProgressData]
     * so the existing (un-gated) progress dialog lights up — no client-specific UI.
     */
    suspend fun onProgressDoc(doc: JsonObject) {
        val obj = doc.optJsonObjectCompat("progress") ?: return
        val env = runCatching { json.decodeFromJsonElement(ProgressEnvelope.serializer(), obj) }.getOrNull() ?: run {
            aapsLogger.error(LTag.NSCLIENT, "ClientControl: malformed progress doc")
            return
        }
        val clientId = pairingRepository.currentPairing()?.clientId ?: return
        if (env.clientId != clientId) return // progress for a different client sharing this NS
        if (!signedByMaster { ClientControlCrypto.verifyProgress(it, env) }) {
            aapsLogger.error(LTag.NSCLIENT, "ClientControl: progress signature invalid")
            return
        }
        nsClientV3Plugin().bumpMasterSignal(dateUtil.now())
        if (env.timestamp <= lastProgressTs) return // stale / out-of-order
        lastProgressTs = env.timestamp
        progressMirror.show(env)
    }

    /** Fire-and-forget: a StopBolus to the master, or to the watch that has the pump, to abort the bolus being mirrored here. */
    override fun stopBolus() {
        if (watchLink.watchHasPump) {
            watchLink.stopBolus()
            return
        }
        if (!config.AAPSCLIENT) return
        appScope.launch { publisher.publish(ClientControlMessage.StopBolus) }
    }

    /**
     * Fire a liveness probe. Fire-and-forget: the pong arrives via [onAckDoc], which bumps the
     * liveness clock. No-op if unpaired (publishTracked returns NotPaired).
     */
    suspend fun sendPing() {
        publisher.publishTracked(ClientControlMessage.Ping, dateUtil.now() + PING_TTL_MS, wantsAck = true)
    }

    /**
     * Asks the master whether it still knows this phone: a ping, and any answer to it or to a later message of this
     * pairing. A master does not answer a phone it does not know. False = no answer in [PING_TTL_MS]. Null = not known:
     * not paired, the ping could not be sent, or the websocket, which brings the answer, was down.
     */
    suspend fun masterAnswers(): Boolean? {
        val plugin = nsClientV3Plugin()
        if (!plugin.wsConnectedFlow.value) return null
        val clientId = pairingRepository.currentPairing()?.clientId ?: return null
        // Before the ping, as in the probe: the master takes the counters in order.
        sendHelloIfDue()
        val counter = publisher.publishTracked(ClientControlMessage.Ping, dateUtil.now() + PING_TTL_MS, wantsAck = true).counter ?: return null
        val answer = withTimeoutOrNull(PING_TTL_MS + PROPAGATION_MARGIN_MS) { ackEvents.first { it.clientId == clientId && it.commandCounter >= counter } }
        val answered = answer != null || pollAck(counter) != null
        return if (answered) true else if (plugin.wsConnectedFlow.value) false else null
    }

    /**
     * The hello with a key exchange, when this pairing's secret is still to be replaced and no exchange is waiting for
     * its answer: a new pairing (from a QR code too, which could not say hello before it reached Nightscout), or one
     * made before the key exchange existed. Answered by a key doc, no ACK. Null when none was due. Called on each
     * connect and before each probe, which can run at the same time: the lock keeps it to one hello.
     */
    suspend fun sendHelloIfDue(): ClientControlSendResult? = helloMutex.withLock {
        if (pairingRepository.needsKeyExchange(dateUtil.now())) publisher.publishHello() else null
    }
    private val helloMutex = Mutex()

    // The single app-level modal signal (progress + label), fed by every run()/execute() regardless of
    // feature. Hosted once in ComposeMainActivity; round-trips are single-in-flight so at most one shows.
    private val _pending = MutableStateFlow<PendingAction?>(null)
    override val pendingAction: StateFlow<PendingAction?> = _pending.asStateFlow()

    // The currently running run()'s job, so dismissActionProgress() can "stop waiting" on it. AtomicReference so a
    // dismiss tap can't race the assignment in run(): getAndSet atomically takes the job and cancels it exactly once.
    private val currentRun = AtomicReference<Job?>(null)

    override fun dismissActionProgress() {
        _pending.value = null
        currentRun.exchange(null)?.cancel()
    }

    override val watchHasPump: Boolean get() = watchLink.watchHasPump

    override suspend fun execute(command: ClientControlActionDispatcher.Command, label: String, localExecute: suspend () -> ActionProgress): ActionProgress =
        if (config.AAPSCLIENT || watchHasPump) run(command, label)
        else {
            // Master: execute locally (instant). Success is silent; a failure surfaces on the SAME modal.
            val result = localExecute()
            if (result !is ActionProgress.Applied) _pending.value = PendingAction(result, label)
            result
        }

    /**
     * Client-side: run [command] over the round-trip, driving the single app-level modal ([pendingAction])
     * with [label] for the whole lifecycle and returning the terminal for the caller's follow-up. On
     * [ActionProgress.Applied] the modal is held a beat then cleared; Rejected/Unconfirmed stay until
     * dismissed. A dismiss ("stop waiting") cancels this run.
     */
    override suspend fun run(command: ClientControlActionDispatcher.Command, label: String): ActionProgress {
        val shownAt = dateUtil.now()
        val overWatch = watchHasPump
        var terminal: ActionProgress = ActionProgress.Unconfirmed(FailureReason.NoReply)
        try {
            coroutineScope {
                currentRun.store(coroutineContext[Job])
                dispatch(command).collect { p ->
                    terminal = p
                    // Applied is cleared after the loop (with the min-visible hold); show the rest live.
                    if (p !is ActionProgress.Applied && p !is ActionProgress.Prepared) _pending.value = PendingAction(p, label)
                }
            }
            // No ack came back (timeout / connection lost) → we don't actually know the master's state.
            // Flip offline so the app-level probe pings + re-pulls and the real result reconciles, rather
            // than leaving a stale optimistic guess. Self-heals on the next pong/heartbeat.
            if (terminal is ActionProgress.Unconfirmed && !overWatch) nsClientV3Plugin().markMasterUnreachable()
            if (terminal is ActionProgress.Applied || terminal is ActionProgress.Prepared) {
                val visibleMs = dateUtil.now() - shownAt
                if (visibleMs < ClientControlActionDispatcher.MIN_MODAL_VISIBLE_MS)
                    delay(ClientControlActionDispatcher.MIN_MODAL_VISIBLE_MS - visibleMs)
                _pending.value = null
            }
        } finally {
            currentRun.store(null)
            // Cancelled mid-wait (dismiss / scope teardown) — don't leave a stuck spinner.
            val current = _pending.value?.progress
            if (current is ActionProgress.Sending || current is ActionProgress.MasterExecuting)
                _pending.value = null
        }
        return terminal
    }

    override fun dispatch(command: ClientControlActionDispatcher.Command): Flow<ActionProgress> = channelFlow {
        if (!inFlight.compareAndSet(false, true)) {
            send(ActionProgress.Rejected(FailureReason.Busy))
            return@channelFlow
        }
        try {
            send(ActionProgress.Sending)
            val message = command.toMessage()
            if (watchLink.watchHasPump) {
                val pumpDirect = command is ClientControlActionDispatcher.Command.BolusCommit && command.pumpDirect
                send(watchLink.run(message, pumpDirect) { send(ActionProgress.MasterExecuting) })
                return@channelFlow
            }
            // A pump-direct commit waits the longer window (the master blocks on the pump); everything else is fast-or-never.
            val ttl = if (command is ClientControlActionDispatcher.Command.BolusCommit && command.pumpDirect) PUMP_ROUND_TRIP_TTL_MS else ROUND_TRIP_TTL_MS
            val validUntil = dateUtil.now() + ttl
            val tracked = publisher.publishTracked(message, validUntil)
            val counter = when (val r = tracked.result) {
                is ClientControlSendResult.NotPaired     -> {
                    send(ActionProgress.Rejected(FailureReason.NotPaired)); return@channelFlow
                }

                is ClientControlSendResult.PublishFailed -> {
                    send(ActionProgress.Rejected(FailureReason.SendFailed, r.reason)); return@channelFlow
                }

                is ClientControlSendResult.Success       -> tracked.counter
            }
            if (counter == null) {
                send(ActionProgress.Rejected(FailureReason.Internal)); return@channelFlow
            }

            val plugin = nsClientV3Plugin()
            val terminal = CompletableDeferred<ActionProgress>()

            val ackJob = launch {
                ackEvents.filter { it.commandCounter == counter }.collect { ack ->
                    when (ack.phase) {
                        AckPhase.Executing -> if (ack.status == AckStatus.Pending) send(ActionProgress.MasterExecuting)
                        AckPhase.Done      -> ack.outcome()?.let { terminal.complete(it) }
                        AckPhase.Delivery  -> Unit // late async-failure relay; handled out-of-band in onAckDoc, never emitted into ackEvents
                    }
                }
            }
            // React only to a transition to unreachable (drop the current value). If it was already
            // unreachable the timeout/poll path covers it.
            val reachJob = launch {
                plugin.masterReachable.drop(1).filter { !it }.collect {
                    terminal.complete(ActionProgress.Unconfirmed(FailureReason.NotReachable))
                }
            }

            val waitMs = (validUntil + PROPAGATION_MARGIN_MS - dateUtil.now()).coerceAtLeast(0L)
            val result = withTimeoutOrNull(waitMs) { terminal.await() }
                ?: pollAck(counter)
                ?: ActionProgress.Unconfirmed(FailureReason.NoReply)
            ackJob.cancel()
            reachJob.cancel()
            send(result)
        } finally {
            inFlight.store(false)
        }
    }

    /** Last-chance single read of the ACK doc before declaring Unconfirmed (covers a WS-missed ack). */
    private suspend fun pollAck(counter: Long): ActionProgress? {
        val client = nsClientV3Plugin().nsAndroidClient ?: return null
        val clientId = pairingRepository.currentPairing()?.clientId ?: return null
        val identifier = ClientControlPublisher.IDENTIFIER_ACK_PREFIX + clientId
        val doc = runCatching { client.getSettings(identifier) }.getOrNull()?.values ?: return null
        val ackObj = doc.optJsonObjectCompat("ack") ?: return null
        val ack = runCatching { json.decodeFromJsonElement(AckEnvelope.serializer(), ackObj) }.getOrNull() ?: return null
        if (ack.clientId != clientId || ack.commandCounter != counter || ack.phase != AckPhase.Done) return null
        if (!signedByMaster { ClientControlCrypto.verifyAck(it, ack) }) return null
        return ack.outcome()
    }

    /**
     * True when [verify] passes with the pairing secret, or with the one before the key exchange replaced it: the
     * master signs with the old one until it has seen this phone use the new one. The first answer signed with the new
     * secret ends that.
     */
    private suspend fun signedByMaster(verify: (ByteArray) -> Boolean): Boolean {
        val secrets = pairingRepository.verificationSecrets()
        val current = secrets.firstOrNull() ?: return false
        if (verify(current)) {
            if (secrets.size > 1) pairingRepository.forgetPreviousSecret()
            return true
        }
        return secrets.drop(1).any(verify)
    }
}
