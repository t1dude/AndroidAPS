package app.aaps.core.interfaces.handover

import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Runs both state machines against each other over every order of events the search can reach: messages
 * lost, delivered twice or in any order, releases and takes that fail, timeouts, Start, End and Take Back
 * at any moment.
 *
 * Checked in every reached state:
 * - The phone may command the pump ([PhoneLoanState.Home]) only when no watch holds a loan of the same or a
 *   newer epoch. A watch that holds an older loan is one the phone took the pump back from: the pump
 *   driver stops it at its next contact (another controller), and the phone tells it (revoke).
 * - Epochs never go down on either device.
 */
class LoanMachineSearchTest {

    private sealed class Msg {
        data class Request(val requestId: String) : Msg()
        data class Refused(val requestId: String) : Msg()
        data class Grant(val epoch: Long, val requestId: String) : Msg()
        data class GrantRejected(val requestId: String, val epoch: Long) : Msg()
        data class Holding(val epoch: Long) : Msg()
        data class Records(val epoch: Long) : Msg()
        data class HandBack(val epoch: Long) : Msg()
        data class HandBackAck(val epoch: Long) : Msg()
        data class Revoke(val epoch: Long) : Msg()
        data class Stopped(val epoch: Long) : Msg()
    }

    /** Effects that run later, each a step of its own: they can succeed or fail. */
    private sealed class Pending {
        data class PhoneRelease(val epoch: Long, val requestId: String) : Pending()
        data class PhoneTake(val epoch: Long) : Pending()
        data class WatchTake(val epoch: Long) : Pending()
        data class WatchHandBack(val epoch: Long) : Pending()
    }

    private data class World(
        val phone: PhoneLoanState,
        val watch: WatchLoanState,
        val toPhone: List<Msg>,
        val toWatch: List<Msg>,
        val pending: List<Pending>,
        val starts: Int,
        val takeBacks: Int,
        val duplicates: Int
    )

    private val maxStarts = 2
    private val maxTakeBacks = 1
    private val maxDuplicates = 1
    private val maxInFlight = 3

    @Test
    fun neverTwoControllersForOnePump() {
        val start = World(PhoneLoanState.Home(0), WatchLoanState.Idle(0), emptyList(), emptyList(), emptyList(), 0, 0, 0)
        // Each reached state with the one it was reached from, so a failure shows the whole path
        val parent = HashMap<World, World?>()
        val queue = ArrayDeque<World>()
        queue.add(start)
        parent[start] = null
        var holdingReached = false
        var lentReached = false
        var endedReached = false
        while (queue.isNotEmpty()) {
            val world = queue.removeFirst()
            check(world) { path(parent, world) }
            if (world.watch is WatchLoanState.Holding) holdingReached = true
            if (world.phone is PhoneLoanState.Lent) lentReached = true
            if (world.phone is PhoneLoanState.Home && world.phone.epoch > 0 && world.watch is WatchLoanState.Idle && world.watch.knownEpoch > 0) endedReached = true
            for (next in steps(world)) {
                checkEpochsGrow(world, next)
                if (next !in parent) {
                    parent[next] = world
                    queue.add(next)
                }
            }
            if (parent.size > 6_000_000) fail("The search is too big: ${parent.size} states")
        }
        println("Loan search: ${parent.size} states")
        // The search must really have run loans to their end
        assertTrue(holdingReached && lentReached && endedReached, "holding $holdingReached, lent $lentReached, ended $endedReached")
    }

    private fun check(world: World, path: () -> String) {
        val phone = world.phone
        val watch = world.watch
        if (phone is PhoneLoanState.Home && watch is WatchLoanState.Holding && watch.epoch >= phone.epoch)
            fail("Two controllers: phone $phone, watch $watch\n${path()}")
    }

    private fun path(parent: Map<World, World?>, end: World): String =
        generateSequence(end) { parent[it] }.toList().reversed().joinToString("\n")

    private fun checkEpochsGrow(before: World, after: World) {
        if (after.phone.epoch < before.phone.epoch) fail("The phone's epoch went down: ${before.phone} -> ${after.phone}")
        if (after.watch.knownEpoch < before.watch.knownEpoch) fail("The watch's epoch went down: ${before.watch} -> ${after.watch}")
    }

    private fun steps(w: World): List<World> = buildList {
        // The user
        if (w.watch is WatchLoanState.Idle && w.starts < maxStarts) {
            val requestId = "r${w.starts}"
            add(watch(w.copy(starts = w.starts + 1), WatchLoanEvent.StartRequested(requestId, null, 0)))
        }
        if (w.watch is WatchLoanState.Holding) add(watch(w, WatchLoanEvent.EndRequested(null, 0)))
        if (w.watch is WatchLoanState.Stopped) add(watch(w, WatchLoanEvent.StopDismissed))
        if ((w.phone is PhoneLoanState.Lending || w.phone is PhoneLoanState.Lent) && w.takeBacks < maxTakeBacks)
            add(phone(w.copy(takeBacks = w.takeBacks + 1), PhoneLoanEvent.TakeBackConfirmed(0)))
        // Timers
        (w.watch as? WatchLoanState.Requesting)?.let { add(watch(w, WatchLoanEvent.RequestTimedOut(it.requestId))) }
        if (w.phone is PhoneLoanState.Lending) add(phone(w, PhoneLoanEvent.LendingTimedOut))
        // The watch resends its hand back until the phone acks: only after the release, which comes first
        (w.watch as? WatchLoanState.Returning)?.let { returning ->
            val released = w.pending.none { it is Pending.WatchHandBack && it.epoch == returning.epoch }
            if (released && w.toPhone.none { it is Msg.HandBack }) add(send(w, toPhone = Msg.HandBack(returning.epoch)))
        }
        // Effects that run: each can succeed or fail
        w.pending.forEach { p ->
            val rest = w.copy(pending = w.pending - p)
            when (p) {
                is Pending.PhoneRelease  -> {
                    // The grant goes only while the saved state is still this loan's Lending (the coordinator checks it)
                    val stillLending = (w.phone as? PhoneLoanState.Lending)?.let { it.epoch == p.epoch && it.requestId == p.requestId } == true
                    add(if (stillLending) send(rest, toWatch = Msg.Grant(p.epoch, p.requestId)) else rest)
                    add(phone(rest, PhoneLoanEvent.ReleaseFailed(p.epoch, LoanRefusal.RELEASE_FAILED)))
                    add(phone(rest, PhoneLoanEvent.GrantFailed(p.epoch, LoanRefusal.GRANT_FAILED, 0)))
                }
                is Pending.PhoneTake     -> {
                    add(phone(rest, PhoneLoanEvent.PumpTaken(p.epoch)))
                    add(phone(rest, PhoneLoanEvent.PumpTakeFailed(p.epoch)))
                }
                is Pending.WatchTake     -> {
                    add(rest)
                    add(watch(rest, WatchLoanEvent.TakeFailed(p.epoch, 0)))
                    // The pump driver found another controller (the phone took it back)
                    if (w.phone.epoch > p.epoch) add(watch(rest, WatchLoanEvent.OtherController(0)))
                }
                is Pending.WatchHandBack -> {
                    add(send(rest, toPhone = Msg.HandBack(p.epoch)))
                    add(watch(rest, WatchLoanEvent.ReleaseFailed(p.epoch, LoanRefusal.PUMP_BUSY)))
                }
            }
        }
        // A holding watch sends records now and then
        // One batch on its way at a time is enough to reach every order
        (w.watch as? WatchLoanState.Holding)?.let { if (w.toPhone.none { m -> m is Msg.Records }) add(send(w, toPhone = Msg.Records(it.epoch))) }
        // The network: deliver, drop, deliver twice
        w.toPhone.distinct().forEach { m ->
            val rest = w.copy(toPhone = w.toPhone - m)
            addAll(deliverToPhone(rest, m))
            add(rest)
            if (w.duplicates < maxDuplicates) addAll(deliverToPhone(w.copy(duplicates = w.duplicates + 1), m))
        }
        w.toWatch.distinct().forEach { m ->
            val rest = w.copy(toWatch = w.toWatch - m)
            addAll(deliverToWatch(rest, m))
            add(rest)
            if (w.duplicates < maxDuplicates) addAll(deliverToWatch(w.copy(duplicates = w.duplicates + 1), m))
        }
    }

    private fun deliverToPhone(w: World, m: Msg): List<World> = when (m) {
        // The phone's own check can accept or refuse
        is Msg.Request       -> listOf(
            phone(w, PhoneLoanEvent.RequestReceived(m.requestId, null, 0)),
            phone(w, PhoneLoanEvent.RequestReceived(m.requestId, LoanRefusal.PUMP_BUSY, 0))
        )
        is Msg.GrantRejected -> listOf(phone(w, PhoneLoanEvent.GrantRejected(m.requestId, m.epoch, LoanRefusal.NOT_REQUESTING, 0)))
        is Msg.Holding       -> listOf(phone(w, PhoneLoanEvent.HoldingReceived(m.epoch, 0)))
        is Msg.Records       -> listOf(phone(w, PhoneLoanEvent.RecordsReceived(m.epoch, 0)))
        is Msg.HandBack      -> listOf(phone(w, PhoneLoanEvent.HandBackReceived(m.epoch, 0)))
        is Msg.Stopped       -> listOf(phone(w, PhoneLoanEvent.WatchStopped(m.epoch, LoanStopReason.REVOKED)))
        else                 -> listOf(w)
    }

    private fun deliverToWatch(w: World, m: Msg): List<World> = when (m) {
        is Msg.Refused     -> listOf(watch(w, WatchLoanEvent.RefusedReceived(m.requestId, LoanRefusal.PUMP_BUSY)))
        // The watch's own check of the grant can accept or reject it
        is Msg.Grant       -> listOf(
            watch(w, WatchLoanEvent.GrantReceived(m.epoch, m.requestId, null, 0)),
            watch(w, WatchLoanEvent.GrantReceived(m.epoch, m.requestId, LoanRefusal.CLOCK_OFF, 0))
        )
        is Msg.HandBackAck -> listOf(watch(w, WatchLoanEvent.HandBackAcked(m.epoch)))
        is Msg.Revoke      -> listOf(watch(w, WatchLoanEvent.RevokeReceived(m.epoch, 0)))
        else               -> listOf(w)
    }

    private fun phone(w: World, event: PhoneLoanEvent): World {
        val decision = PhoneLoanMachine.decide(w.phone, event)
        var next = w.copy(phone = decision.state)
        decision.effects.forEach { effect ->
            next = when (effect) {
                is PhoneLoanEffect.Release     -> next.copy(pending = next.pending + Pending.PhoneRelease(effect.epoch, effect.requestId))
                is PhoneLoanEffect.Take        -> next.copy(pending = next.pending + Pending.PhoneTake(effect.epoch))
                is PhoneLoanEffect.SendRefused -> send(next, toWatch = Msg.Refused(effect.requestId))
                is PhoneLoanEffect.AckHandBack -> send(next, toWatch = Msg.HandBackAck(effect.epoch))
                is PhoneLoanEffect.SendRevoke  -> send(next, toWatch = Msg.Revoke(effect.epoch))
                // Take Back drops what waits to go to the watch: a grant on its way must not arrive after it
                PhoneLoanEffect.CancelTransfers -> next.copy(toWatch = next.toWatch.filterNot { it is Msg.Grant })
                else                           -> next
            }
        }
        return next
    }

    private fun watch(w: World, event: WatchLoanEvent): World {
        val decision = WatchLoanMachine.decide(w.watch, event)
        var next = w.copy(watch = decision.state)
        decision.effects.forEach { effect ->
            next = when (effect) {
                is WatchLoanEffect.SendRequest        -> send(next, toPhone = Msg.Request(effect.requestId))
                is WatchLoanEffect.SendGrantRejected  -> send(next, toPhone = Msg.GrantRejected(effect.requestId, effect.epoch))
                is WatchLoanEffect.SendHolding        -> send(next, toPhone = Msg.Holding(effect.epoch))
                is WatchLoanEffect.Take               -> next.copy(pending = next.pending + Pending.WatchTake(effect.epoch))
                is WatchLoanEffect.ReleaseAndHandBack -> next.copy(pending = next.pending + Pending.WatchHandBack(effect.epoch))
                is WatchLoanEffect.SendStopped        -> send(next, toPhone = Msg.Stopped(effect.epoch))
                else                                  -> next
            }
        }
        return next
    }

    /** A message joins the others on its way. Over the limit it is lost, which the network may do anyway. */
    private fun send(w: World, toPhone: Msg? = null, toWatch: Msg? = null): World {
        var next = w
        if (toPhone != null && next.toPhone.size < maxInFlight) next = next.copy(toPhone = (next.toPhone + toPhone).sortedBy { it.toString() })
        if (toWatch != null && next.toWatch.size < maxInFlight) next = next.copy(toWatch = (next.toWatch + toWatch).sortedBy { it.toString() })
        return next
    }
}
