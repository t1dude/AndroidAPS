package app.aaps.plugins.sync.nsclientV3.clientcontrol

import app.aaps.core.data.ui.ConfirmationLine
import app.aaps.core.data.ui.ConfirmationRole
import app.aaps.core.interfaces.alerts.Alerts
import app.aaps.core.interfaces.alerts.CoreAlert
import app.aaps.core.interfaces.clientcontrol.ActionProgress
import app.aaps.core.interfaces.clientcontrol.ClientControlActionDispatcher.Command
import app.aaps.core.interfaces.clientcontrol.FailureReason
import app.aaps.core.interfaces.notifications.AlarmSound
import app.aaps.core.interfaces.rx.weardata.EventData
import app.aaps.core.keys.interfaces.TextRef
import app.aaps.core.nssdk.localmodel.clientcontrol.AckEnvelope
import app.aaps.core.nssdk.localmodel.clientcontrol.AckStatus
import app.aaps.core.nssdk.localmodel.clientcontrol.BolusPreview
import app.aaps.core.nssdk.localmodel.clientcontrol.ClientControlMessage
import app.aaps.core.nssdk.localmodel.clientcontrol.PrefEntry
import app.aaps.core.nssdk.localmodel.clientcontrol.WizardDetailDto
import app.aaps.core.ui.CoreUiStrings
import kotlinx.serialization.json.Json

// What a remote command and its answer look like on the wire. Shared by the two ways a command leaves this device:
// a client to its master over Nightscout, and the phone to the watch that has the pump.

private val json = Json { ignoreUnknownKeys = true }

/** The wire message of this command. */
internal fun Command.toMessage(): ClientControlMessage = when (this) {
    is Command.PreferenceEdit     -> ClientControlMessage.PreferencesUpdate(prefs.mapValues { (_, v) -> PrefEntry(value = v.first, lastModified = v.second) })
    is Command.ScenePrepare       -> ClientControlMessage.ScenePrepare(sceneId, durationMinutes)
    is Command.SceneCommit        -> ClientControlMessage.SceneCommit(bolusId)
    is Command.SceneStop          -> ClientControlMessage.SceneStop(triggerChain)
    is Command.SceneChangePrepare -> with(change) { ClientControlMessage.SceneChangePrepare(endsAt, profilePercentage, targetMgdl, smb) }
    is Command.SceneChangeCommit  -> ClientControlMessage.SceneChangeCommit(bolusId)
    is Command.BolusPrepare       -> ClientControlMessage.BolusPrepare(guid)
    is Command.BolusCommit        -> ClientControlMessage.BolusCommit(bolusId, asAdvisor, correctionU)
    is Command.WizardPrepare      -> with(inputs) {
        ClientControlMessage.WizardPrepare(bg, carbs, percentage, directCorrection, carbTime, useBg, useCob, useIob, useTt, useTrend, alarm, notes, eCarbsGrams, eCarbsDelayMinutes, eCarbsDurationHours, profileName)
    }

    is Command.BatchPrepare       -> ClientControlMessage.BatchPrepare(actions.map { it.toDto() })
    is Command.EatReminderControl -> ClientControlMessage.EatReminderControl(action.name)
}

/** The end of the round trip that this Done answer brings, null when it does not end it. */
internal fun AckEnvelope.outcome(): ActionProgress? = when (status) {
    // A prepare answer carries the BolusPreview payload → Prepared (hand off to the confirm dialog); every other Ok
    // is a plain Applied (payload PRESENCE disambiguates prepare from commit/scene/TT).
    AckStatus.Ok      -> payload?.let { payloadToPrepared(it) } ?: ActionProgress.Applied
    // reason carries the FailureReason code NAME; map it back, Unknown if newer.
    // payload carries the specific detail (e.g. "no BG") for a BolusComputeFailed.
    AckStatus.Failed  -> ActionProgress.Rejected(reason.toFailureReason(), payload)
    AckStatus.Expired -> ActionProgress.Rejected(FailureReason.Expired)
    AckStatus.Pending -> null // not terminal
}

private fun payloadToPrepared(payload: String): ActionProgress {
    val preview = runCatching { json.decodeFromString<BolusPreview>(payload) }.getOrNull()
        ?: return ActionProgress.Rejected(FailureReason.Internal)
    return ActionProgress.Prepared(
        id = preview.bolusId,
        lines = preview.lines.map { ConfirmationLine(roleOf(it.role), it.text) },
        advisorApplies = preview.advisorApplies,
        advisorLines = preview.advisorLines.map { ConfirmationLine(roleOf(it.role), it.text) },
        wizardDetail = preview.wizardDetail?.toDomain(),
    )
}

private fun roleOf(name: String): ConfirmationRole =
    ConfirmationRole.entries.firstOrNull { it.name == name } ?: ConfirmationRole.NORMAL

internal fun String?.toFailureReason(): FailureReason =
    FailureReason.entries.firstOrNull { it.name == this } ?: FailureReason.Unknown

/** A bolus failed on the other device after its Done answer: this device alarms too. */
internal fun Alerts.raiseDeliveryFailure(ack: AckEnvelope, now: Long) {
    // payload is the full text the other device wrote ("title\n<pump detail>"); show it as-is, don't re-prefix the title.
    val text = ack.payload?.let { TextRef.Literal(it) } ?: CoreUiStrings.treatmentdeliveryerror
    // A command dropped on purpose (its queue was cleared by a settings import) did not fail on the pump, so it must
    // not alarm here either. It still has to be shown: nothing re-sends a bolus.
    if (ack.reason.toFailureReason() == FailureReason.Cancelled) CoreAlert.BOLUS_CANCELLED.raiseEvent(this, text, now)
    else CoreAlert.BOLUS_FAILED.raiseEvent(this, text, now, AlarmSound.BOLUS_ERROR)
}

private fun WizardDetailDto.toDomain() = EventData.WizardDetail(
    totalInsulin = totalInsulin,
    unclampedInsulin = unclampedInsulin,
    carbs = carbs,
    insulinFromBG = insulinFromBG,
    insulinFromTrend = insulinFromTrend,
    insulinFromCOB = insulinFromCOB,
    insulinFromCarbs = insulinFromCarbs,
    insulinFromBolusIOB = insulinFromBolusIOB,
    insulinFromBasalIOB = insulinFromBasalIOB,
    includeBolusIOB = includeBolusIOB,
    includeBasalIOB = includeBasalIOB,
    percentageCorrection = percentageCorrection,
    cob = cob,
    tempTargetLabel = tempTargetLabel,
    ic = ic,
    sens = sens,
    eCarbsGrams = eCarbsGrams,
    eCarbsDelayMinutes = eCarbsDelayMinutes,
    eCarbsDurationHours = eCarbsDurationHours,
    carbTimeMinutes = carbTimeMinutes,
    alarm = alarm,
    maxBolus = maxBolus,
    bolusStep = bolusStep,
)
