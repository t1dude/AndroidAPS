package app.aaps.plugins.sync.nsclientV3.clientcontrol

import app.aaps.core.data.ue.Sources
import app.aaps.core.interfaces.alerts.EatReminder
import app.aaps.core.interfaces.alerts.EatReminderAction
import app.aaps.core.interfaces.bolus.MasterActionExecutor
import app.aaps.core.interfaces.bolus.RemoteCaller
import app.aaps.core.interfaces.clientcontrol.FailureReason
import app.aaps.core.interfaces.handover.LOAN_PROTOCOL
import app.aaps.core.interfaces.handover.PumpOwnership
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.pump.BolusProgressData
import app.aaps.core.interfaces.pump.BolusProgressState
import app.aaps.core.interfaces.queue.CommandQueue
import app.aaps.core.interfaces.resources.TextResolver
import app.aaps.core.interfaces.rx.weardata.EventData
import app.aaps.core.interfaces.scenes.SceneAutomationApi
import app.aaps.core.interfaces.scenes.SceneAutomationResult
import app.aaps.core.interfaces.scenes.SceneChange
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.core.keys.interfaces.ClientRole
import app.aaps.core.nssdk.localmodel.clientcontrol.AckEnvelope
import app.aaps.core.nssdk.localmodel.clientcontrol.AckPhase
import app.aaps.core.nssdk.localmodel.clientcontrol.AckStatus
import app.aaps.core.nssdk.localmodel.clientcontrol.BolusPreview
import app.aaps.core.nssdk.localmodel.clientcontrol.ClientControlMessage
import app.aaps.core.nssdk.localmodel.clientcontrol.ConfirmationLineDto
import app.aaps.core.nssdk.localmodel.clientcontrol.ProgressEnvelope
import app.aaps.core.nssdk.localmodel.clientcontrol.ProgressPhase
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * AAPS on watch, the watch's side: runs what the user does on the phone while the watch has the pump, as a master
 * runs the commands of its client ([ClientControlReceiver]), with the watch's own profile, IOB, COB and limits. The
 * phone's side is [WatchCommandLink].
 *
 * Each command runs once, one at a time, and not after its time. Only a stop of a bolus does not wait for the others.
 */
@OptIn(ExperimentalAtomicApi::class)
@SingleIn(AppScope::class)
@Inject
class WatchCommandRunner(
    private val masterActionExecutor: MasterActionExecutor,
    private val sceneAutomationApi: SceneAutomationApi,
    private val eatReminder: EatReminder,
    private val commandQueue: CommandQueue,
    private val pumpOwnership: PumpOwnership,
    private val bolusProgressData: BolusProgressData,
    private val rh: TextResolver,
    private val dateUtil: DateUtil,
    private val aapsLogger: AAPSLogger,
    private val appScope: CoroutineScope
) {

    private class Outcome(val status: AckStatus, val reason: FailureReason? = null, val payload: String? = null)

    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()
    private val seenMutex = Mutex()
    private val seen = LinkedHashSet<Long>()
    private val caller = RemoteCaller(CALLER_ID, ClientRole.Admin)

    /** Runs [command]. Each answer goes to [reply]: that it started, how it ended, and a late failure of a bolus. */
    fun onCommand(command: EventData.LoanCommand, reply: (EventData) -> Unit) {
        appScope.launch {
            val message = runCatching { json.decodeFromString(ClientControlMessage.serializer(), command.command) }.getOrNull()
            if (!seenMutex.withLock { seen.add(command.commandId).also { if (seen.size > SEEN_MAX) seen.remove(seen.first()) } }) return@launch
            when (message) {
                null                             -> answer(command, reply, AckPhase.Done, Outcome(AckStatus.Failed, FailureReason.Unknown))
                is ClientControlMessage.StopBolus -> if (dateUtil.now() <= command.validUntil) commandQueue.cancelAllBoluses(null)
                else                             -> mutex.withLock { run(command, message, reply) }
            }
        }
    }

    /** Sends how each bolus of the user runs on the watch, until the scope ends. An SMB is not shown. */
    suspend fun mirrorBolusProgress(epoch: Long, send: (EventData) -> Unit) {
        while (true) {
            var last = bolusProgressData.state.first { it != null && !it.isSMB } ?: continue
            val generation = bolusProgressData.currentGeneration
            var sentAt = 0L
            var sent: BolusProgressState? = null
            while (true) {
                val now = bolusProgressData.state.value?.takeIf { bolusProgressData.currentGeneration == generation }
                if (now == null || now.percent >= 100) {
                    send(progress(epoch, if (now == null) ProgressPhase.Cleared else ProgressPhase.Complete, now ?: last))
                    break
                }
                last = now
                if (now != sent || dateUtil.now() - sentAt >= HEARTBEAT_MS) {
                    send(progress(epoch, ProgressPhase.Active, now))
                    sent = now
                    sentAt = dateUtil.now()
                }
                delay(PROGRESS_STEP_MS)
            }
            bolusProgressData.state.first { it == null || bolusProgressData.currentGeneration != generation }
        }
    }

    private suspend fun run(command: EventData.LoanCommand, message: ClientControlMessage, reply: (EventData) -> Unit) {
        val outcome = when {
            dateUtil.now() > command.validUntil -> Outcome(AckStatus.Expired)
            !pumpOwnership.mayCommandPump       -> Outcome(AckStatus.Failed, FailureReason.NotReachable)
            else                                -> {
                answer(command, reply, AckPhase.Executing, Outcome(AckStatus.Pending))
                try {
                    execute(command, message, reply)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    aapsLogger.error(LTag.PUMP, "AAPS on watch: command ${command.commandId} failed", e)
                    Outcome(AckStatus.Failed, FailureReason.ExecutionFailed, e.message)
                }
            }
        }
        aapsLogger.info(LTag.PUMP, "AAPS on watch: command ${command.commandId} ${message::class.simpleName}: ${outcome.status} ${outcome.reason ?: ""}")
        answer(command, reply, AckPhase.Done, outcome)
    }

    private suspend fun execute(command: EventData.LoanCommand, message: ClientControlMessage, reply: (EventData) -> Unit): Outcome = when (message) {
        is ClientControlMessage.BolusPrepare       -> masterActionExecutor.prepareQuickWizard(message.guid, caller).outcome(FailureReason.BolusComputeFailed)
        is ClientControlMessage.WizardPrepare      -> masterActionExecutor.prepareWizard(message.toInputs(Sources.WizardDialog), caller).outcome(FailureReason.BolusComputeFailed)
        is ClientControlMessage.BatchPrepare       -> prepareBatch(message)
        is ClientControlMessage.BolusCommit        -> commit(command, message, reply)
        is ClientControlMessage.ScenePrepare       -> sceneAutomationApi.prepareScene(message.sceneId, message.durationMinutes, owner = CALLER_ID).outcome(FailureReason.ExecutionFailed)
        is ClientControlMessage.SceneCommit        -> commitScene { onError -> sceneAutomationApi.commitScene(message.bolusId, onError, owner = CALLER_ID) }
        is ClientControlMessage.SceneChangePrepare ->
            sceneAutomationApi.prepareSceneChange(SceneChange(message.endsAt, message.profilePercentage, message.targetMgdl, message.smb), owner = CALLER_ID).outcome(FailureReason.ExecutionFailed)

        is ClientControlMessage.SceneChangeCommit  -> commitScene { onError -> sceneAutomationApi.commitSceneChange(message.bolusId, onError, owner = CALLER_ID) }
        is ClientControlMessage.SceneStop          -> {
            val result = if (message.triggerChain) sceneAutomationApi.stopActiveSceneAndChain() else sceneAutomationApi.stopActiveScene()
            if (result.isOk()) Outcome(AckStatus.Ok) else Outcome(AckStatus.Failed, result.failureReason())
        }

        is ClientControlMessage.EatReminderControl -> {
            val done = when (EatReminderAction.entries.firstOrNull { it.name == message.action }) {
                EatReminderAction.STOP   -> {
                    eatReminder.stop()
                    true
                }

                EatReminderAction.EXTEND -> eatReminder.extend()
                null                     -> false
            }
            if (done) Outcome(AckStatus.Ok) else Outcome(AckStatus.Failed, FailureReason.ExecutionFailed)
        }

        else                                       -> Outcome(AckStatus.Failed, FailureReason.Unknown)
    }

    /** An action this version does not know must not be left out in silence: the whole batch is refused. */
    private suspend fun prepareBatch(message: ClientControlMessage.BatchPrepare): Outcome {
        val actions = message.actions.mapNotNull { it.toDomain() }
        if (actions.size != message.actions.size) return Outcome(AckStatus.Failed, FailureReason.Unknown)
        return masterActionExecutor.prepareBatch(actions, caller).outcome(FailureReason.BolusComputeFailed)
    }

    private suspend fun commit(command: EventData.LoanCommand, message: ClientControlMessage.BolusCommit, reply: (EventData) -> Unit): Outcome {
        val failure = AtomicReference<MasterActionExecutor.Failure?>(null)
        // After confirm() a failure is a late one, of the delivery: it goes on its own, the phone alarms
        val confirmed = AtomicBoolean(false)
        val result = masterActionExecutor.confirm(message.bolusId, Sources.WizardDialog, { error ->
            if (!confirmed.load()) failure.store(error)
            else answer(command, reply, AckPhase.Delivery, Outcome(AckStatus.Failed, if (error.cancelled) FailureReason.Cancelled else FailureReason.ExecutionFailed, error.comment))
        }, message.asAdvisor, correctionU = message.correctionU, caller = caller)
        confirmed.store(true)
        val error = failure.load()
        return when {
            result is MasterActionExecutor.ConfirmResult.NoPending  -> Outcome(AckStatus.Failed, FailureReason.NoPendingBolus)
            result is MasterActionExecutor.ConfirmResult.NotAllowed -> Outcome(AckStatus.Failed, FailureReason.NotAllowedForRole)
            result is MasterActionExecutor.ConfirmResult.Cancelled  -> Outcome(AckStatus.Failed, FailureReason.Cancelled, error?.comment)
            error?.partial == true                                  -> Outcome(AckStatus.Failed, FailureReason.PartialFailure, error.comment)
            error != null                                           -> Outcome(AckStatus.Failed, FailureReason.ExecutionFailed, error.comment)
            else                                                    -> Outcome(AckStatus.Ok)
        }
    }

    private suspend fun commitScene(commit: suspend ((MasterActionExecutor.Failure) -> Unit) -> MasterActionExecutor.ConfirmResult): Outcome {
        var error: String? = null
        val result = commit { error = it.comment }
        return when {
            result is MasterActionExecutor.ConfirmResult.NoPending -> Outcome(AckStatus.Failed, FailureReason.NoPendingBolus)
            error != null                                          -> Outcome(AckStatus.Failed, FailureReason.ExecutionFailed, error)
            else                                                   -> Outcome(AckStatus.Ok)
        }
    }

    private fun MasterActionExecutor.PrepareResult.outcome(errorReason: FailureReason): Outcome = when (this) {
        is MasterActionExecutor.PrepareResult.Error   -> Outcome(AckStatus.Failed, errorReason, message)
        MasterActionExecutor.PrepareResult.NoAction   -> Outcome(AckStatus.Failed, FailureReason.NoAction)
        is MasterActionExecutor.PrepareResult.Preview -> Outcome(
            AckStatus.Ok,
            payload = json.encodeToString(
                BolusPreview.serializer(),
                BolusPreview(
                    bolusId = bolusId,
                    lines = lines.map { ConfirmationLineDto(it.role.name, it.text) },
                    advisorApplies = advisorApplies,
                    advisorLines = advisorLines.map { ConfirmationLineDto(it.role.name, it.text) },
                    wizardDetail = wizardDetail?.toDto()
                )
            )
        )
    }

    private fun SceneAutomationResult.isOk() = this is SceneAutomationResult.Success || (this is SceneAutomationResult.ChainCompleted && failedCount == 0)

    private fun answer(command: EventData.LoanCommand, reply: (EventData) -> Unit, phase: AckPhase, outcome: Outcome) {
        // The link between the two devices is trusted, so the fields for the signed way over Nightscout stay empty
        val ack = AckEnvelope(clientId = "", commandCounter = command.commandId, phase = phase, status = outcome.status, reason = outcome.reason?.name, payload = outcome.payload, timestamp = dateUtil.now(), signature = "")
        reply(
            EventData.LoanCommandReply(
                header = header(command.header.epoch, "reply-${command.commandId}-$phase"),
                commandId = command.commandId,
                ack = json.encodeToString(AckEnvelope.serializer(), ack)
            )
        )
    }

    private fun progress(epoch: Long, phase: ProgressPhase, state: BolusProgressState): EventData {
        val now = dateUtil.now()
        val frame = ProgressEnvelope(
            clientId = "", phase = phase, insulin = state.insulin, percent = state.percent, status = rh.gs(state.status),
            delivered = state.delivered.cU, stopDeliveryEnabled = state.stopDeliveryEnabled, timestamp = now, signature = ""
        )
        return EventData.LoanBolusProgress(header(epoch, "progress-$now"), json.encodeToString(ProgressEnvelope.serializer(), frame))
    }

    private fun header(epoch: Long, messageId: String) = EventData.LoanHeader(LOAN_PROTOCOL, epoch, messageId, dateUtil.now())

    companion object {

        private const val CALLER_ID = "phone"
        private const val SEEN_MAX = 100
        private const val PROGRESS_STEP_MS = 1_000L
        private const val HEARTBEAT_MS = 10_000L
    }
}
