package app.aaps.core.interfaces.handover

/**
 * The rules of a loan, for both devices. Pure: no IO, no clock. The caller saves the new state, and only
 * then runs the effects, so a crash in between never leaves a device acting on a state it did not save.
 *
 * Rules that make sure there is never more than one controller:
 * - Release before take. The phone releases the pump before it sends the grant; the watch takes the pump
 *   only after it saved [WatchLoanState.Holding]. On the way back the watch releases first.
 * - A timeout never gives a device the pump. It gives the user a message. The one exception: the watch
 *   rejects a grant it did not get ([LoanRefusal.NEVER_ARRIVED]) or does not want, and the phone then takes
 *   the pump back at once. The watch never holds a grant it rejected.
 * - A watch that sees a newer epoch, or another controller on the pump, stops at once.
 */
object PhoneLoanMachine {

    data class Decision(val state: PhoneLoanState, val effects: List<PhoneLoanEffect> = emptyList())

    fun decide(state: PhoneLoanState, event: PhoneLoanEvent): Decision = when (state) {
        is PhoneLoanState.Home       -> home(state, event)
        is PhoneLoanState.Lending    -> lending(state, event)
        is PhoneLoanState.Lent       -> lent(state, event)
        is PhoneLoanState.TakingBack -> takingBack(state, event)
    }

    private fun home(state: PhoneLoanState.Home, event: PhoneLoanEvent): Decision = when (event) {
        is PhoneLoanEvent.RequestReceived  ->
            if (event.refusal == null) {
                val epoch = maxOf(state.epoch, event.knownEpoch) + 1
                Decision(PhoneLoanState.Lending(epoch, event.requestId, event.now), listOf(PhoneLoanEffect.Release(epoch, event.requestId)))
            } else Decision(state, listOf(PhoneLoanEffect.SendRefused(event.requestId, event.refusal)))
        // A copy that comes late: the records were merged already. Ack it again, or the watch keeps sending.
        is PhoneLoanEvent.HandBackReceived -> Decision(state, listOf(PhoneLoanEffect.AckHandBack(event.epoch)))
        // A watch that still thinks it holds an older loan: tell it the phone took the pump back
        is PhoneLoanEvent.HoldingReceived,
        is PhoneLoanEvent.RecordsReceived  -> staleWatch(state, event.epochOf())
        else                               -> Decision(state)
    }

    private fun lending(state: PhoneLoanState.Lending, event: PhoneLoanEvent): Decision = when (event) {
        is PhoneLoanEvent.RequestReceived  ->
            if (event.requestId == state.requestId) Decision(state)
            else Decision(state, listOf(PhoneLoanEffect.SendRefused(event.requestId, LoanRefusal.BUSY)))
        // Before the pump was released: the phone still has it. Results of an earlier loan's step are ignored.
        is PhoneLoanEvent.ReleaseFailed    ->
            if (event.epoch != state.epoch) Decision(state)
            else Decision(PhoneLoanState.Home(state.epoch), listOf(PhoneLoanEffect.SendRefused(state.requestId, event.reason), PhoneLoanEffect.ResumeLoop))
        // After the pump was released, and the grant could not go: the watch never had it
        is PhoneLoanEvent.GrantFailed      ->
            if (event.epoch != state.epoch) Decision(state)
            else Decision(
                PhoneLoanState.TakingBack(state.epoch, event.now, sessionFromWatch = false, audit = false),
                listOf(PhoneLoanEffect.SendRefused(state.requestId, event.reason), PhoneLoanEffect.Take(state.epoch, sessionFromWatch = false, audit = false))
            )
        is PhoneLoanEvent.HoldingReceived,
        is PhoneLoanEvent.RecordsReceived  ->
            if (event.epochOf() == state.epoch) Decision(PhoneLoanState.Lent(state.epoch, event.nowOf()), listOf(PhoneLoanEffect.ClearAlert(LoanAlert.WATCH_DID_NOT_CONFIRM)))
            else staleWatch(state, event.epochOf())
        // Only a rejection of this grant, or from a watch that never got any grant (it does not know the epoch).
        // A watch that holds this loan may reject a late copy of an older grant with the same request id.
        is PhoneLoanEvent.GrantRejected    ->
            if (event.requestId == state.requestId && (event.epoch == state.epoch || event.epoch == UNKNOWN_EPOCH))
                Decision(
                    PhoneLoanState.TakingBack(state.epoch, event.now, sessionFromWatch = false, audit = false),
                    listOf(PhoneLoanEffect.Take(state.epoch, sessionFromWatch = false, audit = false), PhoneLoanEffect.ShowRefused(event.reason))
                )
            else Decision(state)
        is PhoneLoanEvent.LendingTimedOut  -> Decision(state, listOf(PhoneLoanEffect.Alert(LoanAlert.WATCH_DID_NOT_CONFIRM)))
        // The watch had it, and handed it back before its "holding" message arrived
        is PhoneLoanEvent.HandBackReceived ->
            if (event.epoch == state.epoch) handBack(state.epoch, event)
            else Decision(state, listOf(PhoneLoanEffect.AckHandBack(event.epoch)))
        is PhoneLoanEvent.TakeBackConfirmed -> takeBack(state.epoch, event.now)
        else                               -> Decision(state)
    }

    private fun lent(state: PhoneLoanState.Lent, event: PhoneLoanEvent): Decision = when (event) {
        is PhoneLoanEvent.RequestReceived   -> Decision(state, listOf(PhoneLoanEffect.SendRefused(event.requestId, LoanRefusal.BUSY)))
        is PhoneLoanEvent.RecordsReceived   ->
            if (event.epoch == state.epoch) Decision(state, listOf(PhoneLoanEffect.ClearAlert(LoanAlert.NO_UPDATES), PhoneLoanEffect.ClearAlert(LoanAlert.HAND_BACK_LATE)))
            else staleWatch(state, event.epoch)
        is PhoneLoanEvent.HoldingReceived   -> if (event.epoch == state.epoch) Decision(state) else staleWatch(state, event.epoch)
        is PhoneLoanEvent.HandBackReceived  ->
            if (event.epoch == state.epoch) handBack(state.epoch, event)
            else Decision(state, listOf(PhoneLoanEffect.AckHandBack(event.epoch)))
        is PhoneLoanEvent.WatchStopped      -> when {
            event.epoch != state.epoch                    -> Decision(state)
            event.reason == LoanStopReason.HAND_BACK_LATE -> Decision(state, listOf(PhoneLoanEffect.Alert(LoanAlert.HAND_BACK_LATE)))
            else                                          -> Decision(state, listOf(PhoneLoanEffect.Alert(LoanAlert.WATCH_STOPPED)))
        }
        is PhoneLoanEvent.PumpReturnLate    -> if (event.epoch == state.epoch) Decision(state, listOf(PhoneLoanEffect.Alert(LoanAlert.HAND_BACK_LATE))) else Decision(state)
        is PhoneLoanEvent.NoUpdatesTimedOut -> Decision(state, listOf(PhoneLoanEffect.Alert(LoanAlert.NO_UPDATES)))
        is PhoneLoanEvent.TakeBackConfirmed -> takeBack(state.epoch, event.now)
        else                                -> Decision(state)
    }

    private fun takingBack(state: PhoneLoanState.TakingBack, event: PhoneLoanEvent): Decision = when (event) {
        is PhoneLoanEvent.PumpTaken         ->
            if (event.epoch != state.epoch) Decision(state)
            else Decision(PhoneLoanState.Home(state.epoch), listOf(PhoneLoanEffect.ClearAlert(LoanAlert.CANT_REACH_PUMP), PhoneLoanEffect.ClearAlert(LoanAlert.READING_PUMP), PhoneLoanEffect.ResumeLoop))
        is PhoneLoanEvent.PumpTakeFailed    -> if (event.epoch != state.epoch) Decision(state) else Decision(state, cantReachPump())
        is PhoneLoanEvent.PumpReturnLate    -> if (event.epoch != state.epoch) Decision(state) else Decision(state, cantReachPump())
        is PhoneLoanEvent.PumpReadLong      ->
            if (event.epoch != state.epoch) Decision(state)
            else Decision(state, listOf(PhoneLoanEffect.ClearAlert(LoanAlert.CANT_REACH_PUMP), PhoneLoanEffect.Alert(LoanAlert.READING_PUMP)))
        // Try again, with the same epoch
        is PhoneLoanEvent.TakeBackConfirmed -> Decision(state, listOf(PhoneLoanEffect.Take(state.epoch, state.sessionFromWatch, state.audit)))
        is PhoneLoanEvent.HandBackReceived  -> Decision(state, listOf(PhoneLoanEffect.AckHandBack(event.epoch)))
        is PhoneLoanEvent.RequestReceived   -> Decision(state, listOf(PhoneLoanEffect.SendRefused(event.requestId, LoanRefusal.BUSY)))
        is PhoneLoanEvent.HoldingReceived,
        is PhoneLoanEvent.RecordsReceived   -> if (event.epochOf() < state.epoch) staleWatch(state, event.epochOf()) else Decision(state)
        else                                -> Decision(state)
    }

    private fun cantReachPump() = listOf(PhoneLoanEffect.ClearAlert(LoanAlert.READING_PUMP), PhoneLoanEffect.Alert(LoanAlert.CANT_REACH_PUMP))

    /**
     * The watch handed the pump back with its records: they are merged before this is decided. The watch has released
     * the pump, so the phone takes it in any case. With records missing it checks the insulin too.
     */
    private fun handBack(epoch: Long, event: PhoneLoanEvent.HandBackReceived) = Decision(
        PhoneLoanState.TakingBack(epoch, event.now, sessionFromWatch = true, audit = event.recordsMissing),
        listOf(
            PhoneLoanEffect.AckHandBack(epoch),
            PhoneLoanEffect.ClearAlert(LoanAlert.NO_UPDATES),
            PhoneLoanEffect.ClearAlert(LoanAlert.WATCH_DID_NOT_CONFIRM),
            PhoneLoanEffect.ClearAlert(LoanAlert.HAND_BACK_LATE),
            PhoneLoanEffect.Take(epoch, sessionFromWatch = true, audit = event.recordsMissing)
        )
    )

    /** Take Back (a user tap, with a warning). A new epoch, so a watch that comes back later stops. */
    private fun takeBack(epoch: Long, now: Long): Decision {
        val newEpoch = epoch + 1
        return Decision(
            PhoneLoanState.TakingBack(newEpoch, now, sessionFromWatch = false, audit = true),
            listOf(
                PhoneLoanEffect.CancelTransfers,
                PhoneLoanEffect.SendRevoke(newEpoch),
                PhoneLoanEffect.ClearAlert(LoanAlert.NO_UPDATES),
                PhoneLoanEffect.ClearAlert(LoanAlert.WATCH_DID_NOT_CONFIRM),
                PhoneLoanEffect.ClearAlert(LoanAlert.HAND_BACK_LATE),
                PhoneLoanEffect.Take(newEpoch, sessionFromWatch = false, audit = true)
            )
        )
    }

    private fun staleWatch(state: PhoneLoanState, watchEpoch: Long): Decision =
        if (watchEpoch < state.epoch) Decision(state, listOf(PhoneLoanEffect.SendRevoke(state.epoch))) else Decision(state)

    private fun PhoneLoanEvent.epochOf(): Long = when (this) {
        is PhoneLoanEvent.HoldingReceived -> epoch
        is PhoneLoanEvent.RecordsReceived -> epoch
        else                              -> -1L
    }

    private fun PhoneLoanEvent.nowOf(): Long = when (this) {
        is PhoneLoanEvent.HoldingReceived -> now
        is PhoneLoanEvent.RecordsReceived -> now
        else                              -> 0L
    }
}

sealed class PhoneLoanEvent {

    /**
     * The watch asks for the pump. [refusal] is the phone's own check of the start, null when it may start.
     * [knownEpoch] is the highest epoch the watch knows of: higher than the phone's when the phone's data was
     * cleared, and the watch would refuse a loan with a lower one.
     */
    data class RequestReceived(val requestId: String, val refusal: LoanRefusal?, val now: Long, val knownEpoch: Long = 0L) : PhoneLoanEvent()

    /**
     * The pump could not be released for loan [epoch]. The phone still has it.
     *
     * The results of the slow steps (release, take) carry the epoch they were started for: a release that
     * still ran when the user took the pump back must not touch the next loan.
     */
    data class ReleaseFailed(val epoch: Long, val reason: LoanRefusal) : PhoneLoanEvent()

    /** The pump was released, but the grant could not be written. It was never handed to the link to the watch. */
    data class GrantFailed(val epoch: Long, val reason: LoanRefusal, val now: Long) : PhoneLoanEvent()
    data class HoldingReceived(val epoch: Long, val now: Long) : PhoneLoanEvent()

    /** A batch of the watch's records, already merged. */
    data class RecordsReceived(val epoch: Long, val now: Long) : PhoneLoanEvent()
    /** [epoch] is the epoch of the rejected grant, [UNKNOWN_EPOCH] when the watch never got one. */
    data class GrantRejected(val requestId: String, val epoch: Long, val reason: LoanRefusal, val now: Long) : PhoneLoanEvent()

    /** The watch handed the pump back. Its records are already merged; [recordsMissing] when one could not be stored. */
    data class HandBackReceived(val epoch: Long, val now: Long, val recordsMissing: Boolean = false) : PhoneLoanEvent()

    /** The pump of loan [epoch] should be back on the phone by now: End was asked, or the take started, a while ago. */
    data class PumpReturnLate(val epoch: Long) : PhoneLoanEvent()

    /** The take of loan [epoch] runs for a while, and the phone is connected and still reads the pump. */
    data class PumpReadLong(val epoch: Long) : PhoneLoanEvent()
    data class WatchStopped(val epoch: Long, val reason: LoanStopReason) : PhoneLoanEvent()

    /** The user confirmed Take Back (or tapped it again while taking back). */
    data class TakeBackConfirmed(val now: Long) : PhoneLoanEvent()
    data class PumpTaken(val epoch: Long) : PhoneLoanEvent()
    data class PumpTakeFailed(val epoch: Long) : PhoneLoanEvent()
    data object LendingTimedOut : PhoneLoanEvent()
    data object NoUpdatesTimedOut : PhoneLoanEvent()
}

sealed class PhoneLoanEffect {

    /**
     * Cancel the running temp basal, release the pump, write the grant and send it. The grant goes only while
     * the saved state is still `Lending` of this [epoch] and [requestId].
     */
    data class Release(val epoch: Long, val requestId: String) : PhoneLoanEffect()
    data class SendRefused(val requestId: String, val reason: LoanRefusal) : PhoneLoanEffect()

    /** Show why the watch did not take the pump. */
    data class ShowRefused(val reason: LoanRefusal) : PhoneLoanEffect()
    data class AckHandBack(val epoch: Long) : PhoneLoanEffect()

    /**
     * Take the pump: with the session the watch handed back, or with the phone's own. With [audit], check the
     * insulin the pump gave against the records.
     */
    data class Take(val epoch: Long, val sessionFromWatch: Boolean, val audit: Boolean) : PhoneLoanEffect()
    data class SendRevoke(val epoch: Long) : PhoneLoanEffect()

    /** Drop the grant that waits to go to the watch. */
    data object CancelTransfers : PhoneLoanEffect()
    data object ResumeLoop : PhoneLoanEffect()
    data class Alert(val alert: LoanAlert) : PhoneLoanEffect()
    data class ClearAlert(val alert: LoanAlert) : PhoneLoanEffect()
}

object WatchLoanMachine {

    data class Decision(val state: WatchLoanState, val effects: List<WatchLoanEffect> = emptyList())

    fun decide(state: WatchLoanState, event: WatchLoanEvent): Decision = when (state) {
        is WatchLoanState.Idle       -> idle(state, event)
        is WatchLoanState.Requesting -> requesting(state, event)
        is WatchLoanState.Holding    -> holding(state, event)
        is WatchLoanState.Returning  -> returning(state, event)
        is WatchLoanState.Stopped    -> stopped(state, event)
    }

    private fun idle(state: WatchLoanState.Idle, event: WatchLoanEvent): Decision = when (event) {
        is WatchLoanEvent.StartRequested ->
            if (event.refusal == null) Decision(WatchLoanState.Requesting(event.requestId, state.knownEpoch, event.now), listOf(WatchLoanEffect.SendRequest(event.requestId)))
            else Decision(state, listOf(WatchLoanEffect.ShowRefused(event.refusal)))
        // A grant this watch did not ask for, or no longer waits for: the phone must take its pump back
        is WatchLoanEvent.GrantReceived  -> Decision(state, listOf(WatchLoanEffect.SendGrantRejected(event.requestId, event.epoch, LoanRefusal.NOT_REQUESTING)))
        is WatchLoanEvent.RevokeReceived -> Decision(WatchLoanState.Idle(maxOf(state.knownEpoch, event.epoch)))
        else                             -> Decision(state)
    }

    private fun requesting(state: WatchLoanState.Requesting, event: WatchLoanEvent): Decision = when (event) {
        is WatchLoanEvent.RefusedReceived ->
            if (event.requestId == state.requestId) Decision(WatchLoanState.Idle(state.knownEpoch), listOf(WatchLoanEffect.ShowRefused(event.reason)))
            else Decision(state)
        is WatchLoanEvent.GrantReceived   -> when {
            event.requestId != state.requestId -> Decision(state, listOf(WatchLoanEffect.SendGrantRejected(event.requestId, event.epoch, LoanRefusal.NOT_REQUESTING)))
            // Epochs only grow: an older one is a copy of a grant that was given up
            event.epoch <= state.knownEpoch    -> reject(state, event.requestId, event.epoch, LoanRefusal.NOT_REQUESTING)
            event.problem != null              -> reject(state, event.requestId, event.epoch, event.problem)
            else                               ->
                Decision(
                    WatchLoanState.Holding(event.epoch, event.now),
                    listOf(WatchLoanEffect.ArmNotLooping, WatchLoanEffect.Take(event.epoch), WatchLoanEffect.SendHolding(event.epoch))
                )
        }
        is WatchLoanEvent.RequestTimedOut ->
            if (event.requestId == state.requestId)
                Decision(
                    WatchLoanState.Idle(state.knownEpoch),
                    listOf(WatchLoanEffect.SendGrantRejected(state.requestId, UNKNOWN_EPOCH, LoanRefusal.NEVER_ARRIVED), WatchLoanEffect.ShowRefused(LoanRefusal.PHONE_DID_NOT_ANSWER))
                )
            else Decision(state)
        is WatchLoanEvent.RevokeReceived  -> Decision(WatchLoanState.Requesting(state.requestId, maxOf(state.knownEpoch, event.epoch), state.since))
        else                              -> Decision(state)
    }

    private fun reject(state: WatchLoanState.Requesting, requestId: String, epoch: Long, reason: LoanRefusal) = Decision(
        WatchLoanState.Idle(state.knownEpoch),
        listOf(WatchLoanEffect.SendGrantRejected(requestId, epoch, reason), WatchLoanEffect.ShowRefused(reason))
    )

    private fun holding(state: WatchLoanState.Holding, event: WatchLoanEvent): Decision = when (event) {
        // A second copy of the grant this watch holds
        is WatchLoanEvent.GrantReceived     ->
            if (event.epoch == state.epoch) Decision(state, listOf(WatchLoanEffect.SendHolding(state.epoch)))
            else Decision(state, listOf(WatchLoanEffect.SendGrantRejected(event.requestId, event.epoch, LoanRefusal.NOT_REQUESTING)))
        is WatchLoanEvent.EndRequested      ->
            if (event.refusal == null) Decision(WatchLoanState.Returning(state.epoch, event.now), listOf(WatchLoanEffect.ArmHandBackLate, WatchLoanEffect.ReleaseAndHandBack(state.epoch)))
            else Decision(state, listOf(WatchLoanEffect.ShowRefused(event.refusal)))
        is WatchLoanEvent.RevokeReceived    ->
            if (event.epoch > state.epoch) stop(state.epoch, LoanStopReason.REVOKED, event.now) else Decision(state)
        is WatchLoanEvent.OtherController   -> stop(state.epoch, LoanStopReason.OTHER_CONTROLLER, event.now)
        is WatchLoanEvent.TakeFailed        -> if (event.epoch == state.epoch) stop(state.epoch, LoanStopReason.TAKE_FAILED, event.now) else Decision(state)
        is WatchLoanEvent.ResumeRefused     -> stop(state.epoch, event.reason, event.now)
        else                                -> Decision(state)
    }

    private fun returning(state: WatchLoanState.Returning, event: WatchLoanEvent): Decision = when (event) {
        is WatchLoanEvent.HandBackAcked  ->
            if (event.epoch == state.epoch) Decision(WatchLoanState.Idle(state.epoch), listOf(WatchLoanEffect.DisarmNotLooping, WatchLoanEffect.StopEngine)) else Decision(state)
        is WatchLoanEvent.HandBackLate   ->
            if (event.epoch != state.epoch) Decision(state)
            else Decision(state, listOf(WatchLoanEffect.AlertHandBackLate, WatchLoanEffect.SendStopped(state.epoch, LoanStopReason.HAND_BACK_LATE)))
        // The release did not happen: the watch still has the pump
        is WatchLoanEvent.ReleaseFailed  ->
            if (event.epoch != state.epoch) Decision(state)
            else Decision(WatchLoanState.Holding(state.epoch, state.since), listOf(WatchLoanEffect.ArmNotLooping, WatchLoanEffect.ShowRefused(event.reason)))
        // The phone took the pump back meanwhile. This watch has released it already.
        is WatchLoanEvent.RevokeReceived ->
            if (event.epoch > state.epoch) Decision(WatchLoanState.Idle(event.epoch), listOf(WatchLoanEffect.SendRecords, WatchLoanEffect.DisarmNotLooping, WatchLoanEffect.StopEngine)) else Decision(state)
        is WatchLoanEvent.GrantReceived  -> otherGrant(state, state.epoch, event)
        else                             -> Decision(state)
    }

    /**
     * A grant while this watch has, or had, the loan [epoch]. A copy of that loan's grant is ignored: a rejection
     * would make the phone take the pump back while this watch may still have it, or without the audit of
     * what it gave. Another loan's grant is rejected, so the phone takes its pump back.
     */
    private fun otherGrant(state: WatchLoanState, epoch: Long, event: WatchLoanEvent.GrantReceived): Decision =
        if (event.epoch == epoch) Decision(state)
        else Decision(state, listOf(WatchLoanEffect.SendGrantRejected(event.requestId, event.epoch, LoanRefusal.NOT_REQUESTING)))

    private fun stopped(state: WatchLoanState.Stopped, event: WatchLoanEvent): Decision = when (event) {
        is WatchLoanEvent.StopDismissed -> Decision(WatchLoanState.Idle(state.epoch), listOf(WatchLoanEffect.DisarmNotLooping, WatchLoanEffect.StopEngine))
        is WatchLoanEvent.GrantReceived -> otherGrant(state, state.epoch, event)
        else                            -> Decision(state)
    }

    private fun stop(epoch: Long, reason: LoanStopReason, now: Long) = Decision(
        WatchLoanState.Stopped(epoch, reason, now),
        // The "not looping" alarm stays armed: nobody doses now
        listOf(WatchLoanEffect.SendStopped(epoch, reason), WatchLoanEffect.SendRecords, WatchLoanEffect.AlertStopped(reason))
    )
}

sealed class WatchLoanEvent {

    /** Start, on the watch or asked by the phone. [refusal] is the watch's own check, null when it may start. */
    data class StartRequested(val requestId: String, val refusal: LoanRefusal?, val now: Long) : WatchLoanEvent()
    data class RefusedReceived(val requestId: String, val reason: LoanRefusal) : WatchLoanEvent()

    /** The grant arrived. [problem] is the watch's check of it (versions, clock, time zone, expiry), null when fine. */
    data class GrantReceived(val epoch: Long, val requestId: String, val problem: LoanRefusal?, val now: Long) : WatchLoanEvent()
    data class RequestTimedOut(val requestId: String) : WatchLoanEvent()

    /** End, on the watch. [refusal] is the watch's check (phone in reach, no bolus running), null when it may end. */
    data class EndRequested(val refusal: LoanRefusal?, val now: Long) : WatchLoanEvent()
    data class ReleaseFailed(val epoch: Long, val reason: LoanRefusal) : WatchLoanEvent()
    data class HandBackAcked(val epoch: Long) : WatchLoanEvent()

    /** The phone did not ack the hand back of loan [epoch] for a while: nobody loops. */
    data class HandBackLate(val epoch: Long) : WatchLoanEvent()
    data class RevokeReceived(val epoch: Long, val now: Long) : WatchLoanEvent()
    data class OtherController(val now: Long) : WatchLoanEvent()
    data class TakeFailed(val epoch: Long, val now: Long) : WatchLoanEvent()

    /** After a restart in [WatchLoanState.Holding]: the watch must not carry on. */
    data class ResumeRefused(val reason: LoanStopReason, val now: Long) : WatchLoanEvent()
    data object StopDismissed : WatchLoanEvent()
}

sealed class WatchLoanEffect {

    data class SendRequest(val requestId: String) : WatchLoanEffect()
    /** [epoch] is the epoch of the rejected grant, [UNKNOWN_EPOCH] when none arrived. */
    data class SendGrantRejected(val requestId: String, val epoch: Long, val reason: LoanRefusal) : WatchLoanEffect()
    data class ShowRefused(val reason: LoanRefusal) : WatchLoanEffect()

    /** Take the pump session from the grant and start the engine. */
    data class Take(val epoch: Long) : WatchLoanEffect()
    data class SendHolding(val epoch: Long) : WatchLoanEffect()

    /** Cancel the temp basal, release the pump, send the session and the records back, until the phone acks. */
    data class ReleaseAndHandBack(val epoch: Long) : WatchLoanEffect()
    data class SendStopped(val epoch: Long, val reason: LoanStopReason) : WatchLoanEffect()

    /** Send the records the phone has not acked yet. */
    data object SendRecords : WatchLoanEffect()
    data class AlertStopped(val reason: LoanStopReason) : WatchLoanEffect()
    data object ArmNotLooping : WatchLoanEffect()
    data object ArmHandBackLate : WatchLoanEffect()
    data object AlertHandBackLate : WatchLoanEffect()
    data object DisarmNotLooping : WatchLoanEffect()
    data object StopEngine : WatchLoanEffect()
}

/** The epoch of a grant rejection from a watch that never got a grant. */
const val UNKNOWN_EPOCH = -1L

/** The alerts of a loan on the phone. */
enum class LoanAlert {

    /** The phone sent the grant and the watch did not confirm. */
    WATCH_DID_NOT_CONFIRM,

    /** No records from the watch for a while during a loan. */
    NO_UPDATES,

    /** The watch reported it stopped holding the pump. */
    WATCH_STOPPED,

    /** The phone could not reach the pump to take it back. */
    CANT_REACH_PUMP,

    /** The phone took the pump back and still reads it. It does not loop until that is done. */
    READING_PUMP,

    /** The watch ends, and the pump did not come back to the phone yet. */
    HAND_BACK_LATE
}
