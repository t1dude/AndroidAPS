package app.aaps.plugins.sync.nsclientV3.clientcontrol

import app.aaps.core.interfaces.alerts.Alerts
import app.aaps.core.interfaces.clientcontrol.ActionProgress
import app.aaps.core.interfaces.clientcontrol.FailureReason
import app.aaps.core.interfaces.handover.LOAN_PROTOCOL
import app.aaps.core.interfaces.handover.PhoneLoan
import app.aaps.core.interfaces.handover.PhoneLoanState
import app.aaps.core.interfaces.handover.PumpOwnership
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.pump.BolusProgressData
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.rx.events.EventMobileToWear
import app.aaps.core.interfaces.rx.weardata.EventData
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.core.nssdk.localmodel.clientcontrol.AckEnvelope
import app.aaps.core.nssdk.localmodel.clientcontrol.AckPhase
import app.aaps.core.nssdk.localmodel.clientcontrol.ClientControlMessage
import app.aaps.core.nssdk.localmodel.clientcontrol.ProgressEnvelope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlin.concurrent.Volatile

/**
 * AAPS on watch, the phone's side: while the watch has the pump, what the user does on the phone (bolus, carbs, temp
 * target, scene, ...) is sent to the watch, which prepares and runs it as a master does for its client (see
 * [WatchCommandRunner]).
 *
 * A command is sent once and never again: without an answer the result is [ActionProgress.Unconfirmed], and the user
 * looks at the pump's records before they repeat it. The watch does not run a command after its time.
 */
@SingleIn(AppScope::class)
@Inject
class WatchCommandLink(
    private val rxBus: RxBus,
    private val pumpOwnership: PumpOwnership,
    // A provider: the loan reaches the command queue and the scenes, which reach this class
    private val phoneLoan: () -> PhoneLoan,
    private val alerts: Alerts,
    bolusProgressData: BolusProgressData,
    private val dateUtil: DateUtil,
    private val aapsLogger: AAPSLogger,
    appScope: CoroutineScope
) {

    /** True while this phone may not command the pump, because the watch has it or it changes hands. */
    val watchHasPump: Boolean get() = !pumpOwnership.mayCommandPump

    private val json = Json { ignoreUnknownKeys = true }
    private val progressMirror = RemoteBolusProgress(bolusProgressData, aapsLogger, appScope)
    private var lastProgressAt = 0L
    private var lastCommandId = 0L

    private class Running(val id: Long) {

        val executing = CompletableDeferred<Unit>()
        val done = CompletableDeferred<ActionProgress>()
    }

    // One command at a time: ClientControlRoundTrip lets no second one start
    @Volatile private var running: Running? = null

    init {
        appScope.launch { rxBus.toFlow(EventData.LoanCommandReply::class).collect { onReply(it) } }
        appScope.launch { rxBus.toFlow(EventData.LoanBolusProgress::class).collect { onProgress(it) } }
    }

    /**
     * Sends [message] and waits for its result. [onExecuting] is called when the watch has started on it.
     * [pumpDirect]: the watch answers only after the pump did it, which can take a connection's time.
     */
    internal suspend fun run(message: ClientControlMessage, pumpDirect: Boolean, onExecuting: suspend () -> Unit): ActionProgress {
        val epoch = lentEpoch() ?: return ActionProgress.Rejected(FailureReason.NotReachable)
        val command = Running(nextId())
        running = command
        return try {
            val ttl = if (pumpDirect) PUMP_TTL_MS else TTL_MS
            send(epoch, command.id, message, ttl)
            coroutineScope {
                val executing = launch { command.executing.await(); onExecuting() }
                val result = withTimeoutOrNull(ttl + MARGIN_MS) { command.done.await() }
                executing.cancel()
                result ?: ActionProgress.Unconfirmed(FailureReason.NoReply)
            }
        } finally {
            running = null
        }
    }

    /** Stops the bolus that runs on the watch. Not awaited: the progress shows it. */
    fun stopBolus() {
        val epoch = lentEpoch() ?: return
        send(epoch, nextId(), ClientControlMessage.StopBolus, TTL_MS)
    }

    private fun lentEpoch(): Long? = (phoneLoan().state.value as? PhoneLoanState.Lent)?.epoch

    private fun nextId(): Long = maxOf(dateUtil.now(), lastCommandId + 1).also { lastCommandId = it }

    private fun send(epoch: Long, id: Long, message: ClientControlMessage, ttl: Long) {
        val now = dateUtil.now()
        aapsLogger.info(LTag.PUMP, "AAPS on watch: command $id ${message::class.simpleName} to the watch")
        rxBus.send(
            EventMobileToWear(
                EventData.LoanCommand(
                    header = EventData.LoanHeader(LOAN_PROTOCOL, epoch, "command-$id", now),
                    commandId = id,
                    validUntil = now + ttl,
                    command = json.encodeToString(ClientControlMessage.serializer(), message)
                )
            )
        )
    }

    private fun ofThisLoan(header: EventData.LoanHeader) = header.protocol == LOAN_PROTOCOL && header.epoch == phoneLoan().state.value.epoch

    private fun onReply(reply: EventData.LoanCommandReply) {
        if (!ofThisLoan(reply.header)) return
        val ack = runCatching { json.decodeFromString(AckEnvelope.serializer(), reply.ack) }.getOrNull()
        if (ack == null) {
            aapsLogger.error(LTag.PUMP, "AAPS on watch: the answer to command ${reply.commandId} could not be read")
            return
        }
        aapsLogger.info(LTag.PUMP, "AAPS on watch: command ${reply.commandId} ${ack.phase} ${ack.status} ${ack.reason.orEmpty()}")
        val command = running?.takeIf { it.id == reply.commandId }
        when (ack.phase) {
            AckPhase.Executing -> command?.executing?.complete(Unit)
            AckPhase.Done      -> ack.outcome()?.let { command?.done?.complete(it) }
            AckPhase.Delivery  -> alerts.raiseDeliveryFailure(ack, dateUtil.now())
        }
    }

    private fun onProgress(event: EventData.LoanBolusProgress) {
        if (!watchHasPump || !ofThisLoan(event.header)) return
        val frame = runCatching { json.decodeFromString(ProgressEnvelope.serializer(), event.progress) }.getOrNull() ?: return
        if (frame.timestamp <= lastProgressAt) return
        lastProgressAt = frame.timestamp
        progressMirror.show(frame)
    }

    companion object {

        /** How long the watch may still start a command. Longer than over Nightscout: the watch may have to wake up. */
        internal const val TTL_MS = 15_000L

        /** The same for a command that is answered only after the pump did it. */
        internal const val PUMP_TTL_MS = 60_000L

        /** The answer's way back. The time to compute a dose on the watch is in it too. */
        internal const val MARGIN_MS = 5_000L
    }
}
