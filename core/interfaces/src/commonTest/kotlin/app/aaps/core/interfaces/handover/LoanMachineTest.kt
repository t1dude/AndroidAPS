package app.aaps.core.interfaces.handover

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The rules of a loan, one transition at a time. The search over all orders is in `LoanMachineSearchTest`. */
class LoanMachineTest {

    private val now = 1_000L

    // Phone

    @Test
    fun aRequestTheHomePhoneAcceptsReleasesThePumpForTheNextEpoch() {
        val decision = PhoneLoanMachine.decide(PhoneLoanState.Home(4), PhoneLoanEvent.RequestReceived("r1", refusal = null, now = now))
        assertEquals(PhoneLoanState.Lending(5, "r1", now), decision.state)
        assertEquals(listOf<PhoneLoanEffect>(PhoneLoanEffect.Release(5, "r1")), decision.effects)
    }

    @Test
    fun aRefusedRequestLeavesThePhoneHome() {
        val decision = PhoneLoanMachine.decide(PhoneLoanState.Home(4), PhoneLoanEvent.RequestReceived("r1", LoanRefusal.PUMP_BUSY, now))
        assertEquals(PhoneLoanState.Home(4), decision.state)
        assertEquals(listOf<PhoneLoanEffect>(PhoneLoanEffect.SendRefused("r1", LoanRefusal.PUMP_BUSY)), decision.effects)
    }

    @Test
    fun aFailedReleaseGivesTheLoopBack() {
        val decision = PhoneLoanMachine.decide(PhoneLoanState.Lending(5, "r1", now), PhoneLoanEvent.ReleaseFailed(5, LoanRefusal.RELEASE_FAILED))
        assertEquals(PhoneLoanState.Home(5), decision.state)
        assertTrue(PhoneLoanEffect.ResumeLoop in decision.effects)
    }

    @Test
    fun aGrantThatCouldNotGoTakesThePumpBackWithoutAudit() {
        val decision = PhoneLoanMachine.decide(PhoneLoanState.Lending(5, "r1", now), PhoneLoanEvent.GrantFailed(5, LoanRefusal.GRANT_FAILED, now))
        assertEquals(PhoneLoanState.TakingBack(5, now, sessionFromWatch = false, audit = false), decision.state)
        assertTrue(PhoneLoanEffect.Take(5, sessionFromWatch = false, audit = false) in decision.effects)
    }

    @Test
    fun holdingOfTheSameEpochMakesTheLoanLent() {
        val decision = PhoneLoanMachine.decide(PhoneLoanState.Lending(5, "r1", 0), PhoneLoanEvent.HoldingReceived(5, now))
        assertEquals(PhoneLoanState.Lent(5, now), decision.state)
    }

    @Test
    fun aRecordBatchAlsoMakesTheLoanLentWhenTheHoldingMessageWasLost() {
        val decision = PhoneLoanMachine.decide(PhoneLoanState.Lending(5, "r1", 0), PhoneLoanEvent.RecordsReceived(5, now))
        assertEquals(PhoneLoanState.Lent(5, now), decision.state)
    }

    @Test
    fun aGrantTheWatchRejectedIsTakenBackAtOnce() {
        val decision = PhoneLoanMachine.decide(PhoneLoanState.Lending(5, "r1", 0), PhoneLoanEvent.GrantRejected("r1", UNKNOWN_EPOCH, LoanRefusal.NEVER_ARRIVED, now))
        assertIs<PhoneLoanState.TakingBack>(decision.state)
        assertTrue(PhoneLoanEffect.Take(5, sessionFromWatch = false, audit = false) in decision.effects)
    }

    @Test
    fun aRejectionOfAnOlderGrantWithTheSameRequestIsIgnored() {
        // A duplicated request made two grants; the watch holds this one and rejects a late copy of the other
        val state = PhoneLoanState.Lending(6, "r1", 0)
        assertEquals(state, PhoneLoanMachine.decide(state, PhoneLoanEvent.GrantRejected("r1", 5, LoanRefusal.NOT_REQUESTING, now)).state)
    }

    @Test
    fun aRejectionOfAnotherRequestIsIgnored() {
        val state = PhoneLoanState.Lending(5, "r1", 0)
        assertEquals(state, PhoneLoanMachine.decide(state, PhoneLoanEvent.GrantRejected("r0", 5, LoanRefusal.NOT_REQUESTING, now)).state)
    }

    @Test
    fun aTimeoutWhileLendingOnlyAlerts() {
        val state = PhoneLoanState.Lending(5, "r1", 0)
        val decision = PhoneLoanMachine.decide(state, PhoneLoanEvent.LendingTimedOut)
        assertEquals(state, decision.state)
        assertEquals(listOf<PhoneLoanEffect>(PhoneLoanEffect.Alert(LoanAlert.WATCH_DID_NOT_CONFIRM)), decision.effects)
    }

    @Test
    fun aHandBackTakesThePumpWithTheWatchSessionAndAcks() {
        val decision = PhoneLoanMachine.decide(PhoneLoanState.Lent(5, 0), PhoneLoanEvent.HandBackReceived(5, now))
        assertEquals(PhoneLoanState.TakingBack(5, now, sessionFromWatch = true, audit = false), decision.state)
        assertTrue(PhoneLoanEffect.AckHandBack(5) in decision.effects)
        assertTrue(PhoneLoanEffect.Take(5, sessionFromWatch = true, audit = false) in decision.effects)
    }

    @Test
    fun aHandBackWithARecordMissingIsTakenTooAndChecksTheInsulin() {
        val decision = PhoneLoanMachine.decide(PhoneLoanState.Lent(5, 0), PhoneLoanEvent.HandBackReceived(5, now, recordsMissing = true))
        assertEquals(PhoneLoanState.TakingBack(5, now, sessionFromWatch = true, audit = true), decision.state)
        assertTrue(PhoneLoanEffect.AckHandBack(5) in decision.effects)
        assertTrue(PhoneLoanEffect.Take(5, sessionFromWatch = true, audit = true) in decision.effects)
    }

    @Test
    fun aPumpThatDoesNotComeBackAlertsOnThePhone() {
        val late = listOf<PhoneLoanEffect>(PhoneLoanEffect.Alert(LoanAlert.HAND_BACK_LATE))
        val lent = PhoneLoanState.Lent(5, 0)
        assertEquals(late, PhoneLoanMachine.decide(lent, PhoneLoanEvent.PumpReturnLate(5)).effects)
        assertEquals(late, PhoneLoanMachine.decide(lent, PhoneLoanEvent.WatchStopped(5, LoanStopReason.HAND_BACK_LATE)).effects)
        assertEquals(emptyList(), PhoneLoanMachine.decide(lent, PhoneLoanEvent.PumpReturnLate(4)).effects)
        val taking = PhoneLoanState.TakingBack(5, 0, sessionFromWatch = true, audit = false)
        assertTrue(PhoneLoanEffect.Alert(LoanAlert.CANT_REACH_PUMP) in PhoneLoanMachine.decide(taking, PhoneLoanEvent.PumpReturnLate(5)).effects)
        assertEquals(
            listOf(PhoneLoanEffect.ClearAlert(LoanAlert.CANT_REACH_PUMP), PhoneLoanEffect.Alert(LoanAlert.READING_PUMP)),
            PhoneLoanMachine.decide(taking, PhoneLoanEvent.PumpReadLong(5)).effects
        )
        assertEquals(emptyList(), PhoneLoanMachine.decide(taking, PhoneLoanEvent.PumpReadLong(4)).effects)
        assertEquals(emptyList(), PhoneLoanMachine.decide(PhoneLoanState.Home(5), PhoneLoanEvent.PumpReadLong(5)).effects)
        assertEquals(emptyList(), PhoneLoanMachine.decide(PhoneLoanState.Home(5), PhoneLoanEvent.PumpReturnLate(5)).effects)
        assertTrue(PhoneLoanEffect.ClearAlert(LoanAlert.HAND_BACK_LATE) in PhoneLoanMachine.decide(lent, PhoneLoanEvent.HandBackReceived(5, now)).effects)
        assertTrue(PhoneLoanEffect.ClearAlert(LoanAlert.HAND_BACK_LATE) in PhoneLoanMachine.decide(lent, PhoneLoanEvent.TakeBackConfirmed(now)).effects)
    }

    @Test
    fun aHandBackThePhoneDoesNotTakeAlertsOnBothDevices() {
        val returning = WatchLoanState.Returning(5, 0)
        val decision = WatchLoanMachine.decide(returning, WatchLoanEvent.HandBackLate(5))
        assertEquals(returning, decision.state)
        assertEquals(listOf(WatchLoanEffect.AlertHandBackLate, WatchLoanEffect.SendStopped(5, LoanStopReason.HAND_BACK_LATE)), decision.effects)
        assertEquals(emptyList(), WatchLoanMachine.decide(WatchLoanState.Idle(5), WatchLoanEvent.HandBackLate(5)).effects)
    }

    @Test
    fun takeBackStartsANewEpochAndTellsTheWatch() {
        val decision = PhoneLoanMachine.decide(PhoneLoanState.Lent(5, 0), PhoneLoanEvent.TakeBackConfirmed(now))
        assertEquals(PhoneLoanState.TakingBack(6, now, sessionFromWatch = false, audit = true), decision.state)
        assertTrue(PhoneLoanEffect.SendRevoke(6) in decision.effects)
        assertTrue(PhoneLoanEffect.CancelTransfers in decision.effects)
        assertTrue(PhoneLoanEffect.Take(6, sessionFromWatch = false, audit = true) in decision.effects)
    }

    @Test
    fun aReleaseOfAnEarlierLoanThatFailsLateIsIgnored() {
        // The user took the pump back while the release ran, and a new loan started
        val state = PhoneLoanState.Lending(7, "r2", 0)
        assertEquals(state, PhoneLoanMachine.decide(state, PhoneLoanEvent.ReleaseFailed(5, LoanRefusal.RELEASE_FAILED)).state)
        assertEquals(state, PhoneLoanMachine.decide(state, PhoneLoanEvent.GrantFailed(5, LoanRefusal.GRANT_FAILED, now)).state)
    }

    @Test
    fun aTakenPumpOfAnEarlierStepIsIgnored() {
        val state = PhoneLoanState.TakingBack(6, 0, sessionFromWatch = false, audit = true)
        assertEquals(state, PhoneLoanMachine.decide(state, PhoneLoanEvent.PumpTaken(5)).state)
    }

    @Test
    fun aTakenPumpBringsThePhoneHomeAndLoops() {
        val decision = PhoneLoanMachine.decide(PhoneLoanState.TakingBack(6, 0, sessionFromWatch = false, audit = true), PhoneLoanEvent.PumpTaken(6))
        assertEquals(PhoneLoanState.Home(6), decision.state)
        assertTrue(PhoneLoanEffect.ResumeLoop in decision.effects)
    }

    @Test
    fun aPumpThatCanNotBeReachedKeepsTakingBackAndAlerts() {
        val state = PhoneLoanState.TakingBack(6, 0, sessionFromWatch = false, audit = true)
        val decision = PhoneLoanMachine.decide(state, PhoneLoanEvent.PumpTakeFailed(6))
        assertEquals(state, decision.state)
        assertTrue(PhoneLoanEffect.Alert(LoanAlert.CANT_REACH_PUMP) in decision.effects)
        // A second tap tries again, with the same epoch
        assertEquals(listOf<PhoneLoanEffect>(PhoneLoanEffect.Take(6, sessionFromWatch = false, audit = true)), PhoneLoanMachine.decide(state, PhoneLoanEvent.TakeBackConfirmed(now)).effects)
    }

    @Test
    fun aWatchThatStillHoldsAnOlderLoanIsTold() {
        val decision = PhoneLoanMachine.decide(PhoneLoanState.Home(6), PhoneLoanEvent.HoldingReceived(5, now))
        assertEquals(listOf<PhoneLoanEffect>(PhoneLoanEffect.SendRevoke(6)), decision.effects)
    }

    @Test
    fun aLateHandBackCopyIsAckedAgain() {
        val decision = PhoneLoanMachine.decide(PhoneLoanState.Home(5), PhoneLoanEvent.HandBackReceived(5, now))
        assertEquals(PhoneLoanState.Home(5), decision.state)
        assertEquals(listOf<PhoneLoanEffect>(PhoneLoanEffect.AckHandBack(5)), decision.effects)
    }

    @Test
    fun onlyHomeMayCommandThePump() {
        assertTrue(PhoneLoanState.Home(1).mayCommandPump)
        assertTrue(!PhoneLoanState.Lending(1, "r", 0).mayCommandPump)
        assertTrue(!PhoneLoanState.Lent(1, 0).mayCommandPump)
        assertTrue(!PhoneLoanState.TakingBack(1, 0, sessionFromWatch = true, audit = false).mayCommandPump)
    }

    // Watch

    @Test
    fun startSavesRequestingAndSendsTheRequest() {
        val decision = WatchLoanMachine.decide(WatchLoanState.Idle(4), WatchLoanEvent.StartRequested("r1", null, now))
        assertEquals(WatchLoanState.Requesting("r1", 4, now), decision.state)
        assertEquals(listOf<WatchLoanEffect>(WatchLoanEffect.SendRequest("r1")), decision.effects)
    }

    @Test
    fun aGoodGrantIsHeldBeforeThePumpIsTaken() {
        val decision = WatchLoanMachine.decide(WatchLoanState.Requesting("r1", 4, 0), WatchLoanEvent.GrantReceived(5, "r1", null, now))
        assertEquals(WatchLoanState.Holding(5, now), decision.state)
        // The alarm first: from here nobody else doses
        assertEquals(WatchLoanEffect.ArmNotLooping, decision.effects.first())
        assertTrue(WatchLoanEffect.Take(5) in decision.effects)
        assertTrue(WatchLoanEffect.SendHolding(5) in decision.effects)
    }

    @Test
    fun aGrantWithAProblemIsRejectedAndNotHeld() {
        val decision = WatchLoanMachine.decide(WatchLoanState.Requesting("r1", 4, 0), WatchLoanEvent.GrantReceived(5, "r1", LoanRefusal.CLOCK_OFF, now))
        assertEquals(WatchLoanState.Idle(4), decision.state)
        assertTrue(WatchLoanEffect.SendGrantRejected("r1", 5, LoanRefusal.CLOCK_OFF) in decision.effects)
    }

    @Test
    fun aGrantOfAnOlderEpochIsRejected() {
        val decision = WatchLoanMachine.decide(WatchLoanState.Requesting("r1", 5, 0), WatchLoanEvent.GrantReceived(5, "r1", null, now))
        assertIs<WatchLoanState.Idle>(decision.state)
    }

    @Test
    fun aGrantAfterGivingUpIsRejected() {
        val decision = WatchLoanMachine.decide(WatchLoanState.Idle(4), WatchLoanEvent.GrantReceived(5, "r1", null, now))
        assertEquals(WatchLoanState.Idle(4), decision.state)
        assertEquals(listOf<WatchLoanEffect>(WatchLoanEffect.SendGrantRejected("r1", 5, LoanRefusal.NOT_REQUESTING)), decision.effects)
    }

    @Test
    fun aRequestThatTimesOutTellsThePhone() {
        val decision = WatchLoanMachine.decide(WatchLoanState.Requesting("r1", 4, 0), WatchLoanEvent.RequestTimedOut("r1"))
        assertEquals(WatchLoanState.Idle(4), decision.state)
        assertTrue(WatchLoanEffect.SendGrantRejected("r1", UNKNOWN_EPOCH, LoanRefusal.NEVER_ARRIVED) in decision.effects)
    }

    @Test
    fun endReleasesBeforeItSendsTheHandBack() {
        val decision = WatchLoanMachine.decide(WatchLoanState.Holding(5, 0), WatchLoanEvent.EndRequested(null, now))
        assertEquals(WatchLoanState.Returning(5, now), decision.state)
        assertEquals(listOf(WatchLoanEffect.ArmHandBackLate, WatchLoanEffect.ReleaseAndHandBack(5)), decision.effects)
    }

    @Test
    fun endIsRefusedWithoutThePhone() {
        val decision = WatchLoanMachine.decide(WatchLoanState.Holding(5, 0), WatchLoanEvent.EndRequested(LoanRefusal.PHONE_NOT_IN_REACH, now))
        assertEquals(WatchLoanState.Holding(5, 0), decision.state)
    }

    @Test
    fun aFailedReleaseKeepsHolding() {
        val decision = WatchLoanMachine.decide(WatchLoanState.Returning(5, 0), WatchLoanEvent.ReleaseFailed(5, LoanRefusal.PUMP_BUSY))
        assertEquals(WatchLoanState.Holding(5, 0), decision.state)
        assertTrue(WatchLoanEffect.ArmNotLooping in decision.effects)
    }

    @Test
    fun theAckEndsTheLoan() {
        val decision = WatchLoanMachine.decide(WatchLoanState.Returning(5, 0), WatchLoanEvent.HandBackAcked(5))
        assertEquals(WatchLoanState.Idle(5), decision.state)
        assertTrue(WatchLoanEffect.StopEngine in decision.effects)
    }

    @Test
    fun aNewerEpochStopsTheHoldingWatch() {
        val decision = WatchLoanMachine.decide(WatchLoanState.Holding(5, 0), WatchLoanEvent.RevokeReceived(6, now))
        assertEquals(WatchLoanState.Stopped(5, LoanStopReason.REVOKED, now), decision.state)
        assertTrue(WatchLoanEffect.SendRecords in decision.effects)
        // Nobody doses now: the alarm stays
        assertTrue(WatchLoanEffect.DisarmNotLooping !in decision.effects)
    }

    @Test
    fun aRevokeOfTheSameEpochIsIgnored() {
        assertEquals(WatchLoanState.Holding(5, 0), WatchLoanMachine.decide(WatchLoanState.Holding(5, 0), WatchLoanEvent.RevokeReceived(5, now)).state)
    }

    @Test
    fun anotherControllerStopsTheWatch() {
        val decision = WatchLoanMachine.decide(WatchLoanState.Holding(5, 0), WatchLoanEvent.OtherController(now))
        assertEquals(WatchLoanState.Stopped(5, LoanStopReason.OTHER_CONTROLLER, now), decision.state)
    }

    @Test
    fun aStoppedWatchNeverHoldsAgainInTheSameLoan() {
        val stopped = WatchLoanState.Stopped(5, LoanStopReason.OTHER_CONTROLLER, 0)
        assertEquals(stopped, WatchLoanMachine.decide(stopped, WatchLoanEvent.GrantReceived(5, "r1", null, now)).state)
        assertEquals(WatchLoanState.Idle(5), WatchLoanMachine.decide(stopped, WatchLoanEvent.StopDismissed).state)
    }

    @Test
    fun onlyHoldingMayCommandThePump() {
        assertTrue(WatchLoanState.Holding(1, 0).mayCommandPump)
        assertTrue(!WatchLoanState.Returning(1, 0).mayCommandPump)
        assertTrue(!WatchLoanState.Stopped(1, LoanStopReason.REVOKED, 0).mayCommandPump)
        assertTrue(!WatchLoanState.Requesting("r", 0, 0).mayCommandPump)
    }
}

/** The audit at Take Back: only insulin the records miss by more than rounding is booked. */
class LoanAuditTest {

    @Test
    fun theRecordsHoldWhatThePumpGave() {
        assertEquals(0.0, LoanAudit.excess(given = 3.2, expected = 3.2))
    }

    @Test
    fun aPulseOrTwoOfDifferenceIsRounding() {
        assertEquals(0.0, LoanAudit.excess(given = 3.35, expected = 3.2))
    }

    @Test
    fun insulinTheRecordsMissIsBooked() {
        assertEquals(1.0, LoanAudit.excess(given = 4.2, expected = 3.2), 0.0001)
    }

    @Test
    fun lessGivenThanRecordedBooksNothing() {
        assertEquals(0.0, LoanAudit.excess(given = 2.0, expected = 3.2))
    }
}
