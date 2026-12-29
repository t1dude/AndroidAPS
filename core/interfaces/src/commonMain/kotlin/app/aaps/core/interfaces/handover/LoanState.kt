package app.aaps.core.interfaces.handover

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * AAPS on watch ("a loan"): the phone lends the running pump and the loop to the watch, and gets them back.
 *
 * Each loan has a number, the epoch. It only grows. Only phone [PhoneLoanState.Home] and watch
 * [WatchLoanState.Holding] may command the pump. In every other state nobody commands it: the pump runs its
 * last temp basal (30 minutes at most from the watch) and then the scheduled basal.
 *
 * Both devices save their state before they act on it (see [PhoneLoanMachine], [WatchLoanMachine]).
 */
@Serializable
sealed class PhoneLoanState {

    abstract val epoch: Long

    /** The phone has the pump and loops. */
    @Serializable
    @SerialName("home")
    data class Home(override val epoch: Long) : PhoneLoanState()

    /** The phone released the pump for loan [epoch] and sent the grant. The watch did not confirm yet. */
    @Serializable
    @SerialName("lending")
    data class Lending(override val epoch: Long, val requestId: String, val since: Long) : PhoneLoanState()

    /** The watch has the pump. */
    @Serializable
    @SerialName("lent")
    data class Lent(override val epoch: Long, val since: Long) : PhoneLoanState()

    /**
     * The phone takes the pump back. [audit] is true when the watch did not hand back its records (Take Back):
     * the insulin the pump gave is then checked against the records the phone has.
     */
    @Serializable
    @SerialName("takingBack")
    data class TakingBack(override val epoch: Long, val since: Long, val sessionFromWatch: Boolean, val audit: Boolean) : PhoneLoanState()

    val mayCommandPump: Boolean get() = this is Home
}

@Serializable
sealed class WatchLoanState {

    /** The highest epoch this watch knows of. */
    abstract val knownEpoch: Long

    /** The watch is a companion of the phone. */
    @Serializable
    @SerialName("idle")
    data class Idle(override val knownEpoch: Long) : WatchLoanState()

    /** The watch asked the phone for the pump and waits for the grant. */
    @Serializable
    @SerialName("requesting")
    data class Requesting(val requestId: String, override val knownEpoch: Long, val since: Long) : WatchLoanState()

    /** The watch has the pump and loops. */
    @Serializable
    @SerialName("holding")
    data class Holding(val epoch: Long, val since: Long) : WatchLoanState() {

        override val knownEpoch: Long get() = epoch
    }

    /** The watch released the pump and sends it back to the phone, until the phone acks. */
    @Serializable
    @SerialName("returning")
    data class Returning(val epoch: Long, val since: Long) : WatchLoanState() {

        override val knownEpoch: Long get() = epoch
    }

    /** The watch had the pump and stopped: it never commands the pump again in this loan. */
    @Serializable
    @SerialName("stopped")
    data class Stopped(val epoch: Long, val reason: LoanStopReason, val since: Long) : WatchLoanState() {

        override val knownEpoch: Long get() = epoch
    }

    val mayCommandPump: Boolean get() = this is Holding
}

/** Why a start was refused, or a grant rejected. Each has its text in the UI. */
@Serializable
enum class LoanRefusal {

    /** Another loan step runs. */
    BUSY,

    /** The phone has no pump that can be lent (Medtrum, Omnipod Dash and Omnipod 5 can). */
    PUMP_NOT_SUPPORTED,

    /** The pump is not running: in setup, faulted, suspended or not set up. */
    PUMP_NOT_RUNNING,

    /** The phone does not have the certificate that its Omnipod 5 pod was paired with. */
    PUMP_CERTIFICATE_MISSING,

    /** A bolus runs, or pump commands wait in the queue. */
    PUMP_BUSY,

    /** The phone can not tell if the last command reached the pump. */
    DELIVERY_UNCERTAIN,

    /** The loop runs in a mode the watch does not run (closed loop and LGS only). */
    LOOP_NOT_CLOSED,

    /** No profile is in force. */
    NO_PROFILE,

    /** The phone and the watch run different builds. */
    VERSION_MISMATCH,

    /** The clocks of the phone and the watch differ by more than a minute. */
    CLOCK_OFF,

    /** The phone and the watch are in different time zones. */
    TIME_ZONE_DIFFERS,

    /** The watch battery is below the start limit. */
    WATCH_BATTERY_LOW,

    /** The watch has no fresh reading of its own from the sensor. */
    WATCH_NO_GLUCOSE,

    /** The watch app may not show notifications, so its alarms would not show. */
    WATCH_NOTIFICATIONS_OFF,

    /** The watch app may be put to sleep in the background. */
    WATCH_BATTERY_RESTRICTED,

    /** The watch did not ask for this grant, or not any more. */
    NOT_REQUESTING,

    /** The grant came too late. */
    GRANT_EXPIRED,

    /** The grant could not be read, or parts of it were missing. */
    GRANT_UNREADABLE,

    /** The grant never reached the watch. */
    NEVER_ARRIVED,

    /** The phone could not stop talking to the pump. */
    RELEASE_FAILED,

    /** The phone could not write or send the grant. */
    GRANT_FAILED,

    /** The phone did not answer. */
    PHONE_DID_NOT_ANSWER,

    /** The phone can not be reached (End needs the phone). */
    PHONE_NOT_IN_REACH
}

/** Why the watch stopped holding the pump. */
@Serializable
enum class LoanStopReason {

    /** The phone took the pump back. */
    REVOKED,

    /** Another device used the pump while this watch had it. */
    OTHER_CONTROLLER,

    /** The watch app was not running for too long, so it does not carry on. */
    RESUME_TOO_LATE,

    /** The watch could not take the pump session from the grant. */
    TAKE_FAILED,

    /** The saved state could not be read. */
    STATE_UNREADABLE,

    /** Not a stop: the watch gave the pump back, and the phone did not take it yet. Sent only, so the phone alerts. */
    HAND_BACK_LATE
}

/** The loan protocol of this build, in every loan message. A device drops a message of another protocol. */
const val LOAN_PROTOCOL = 1

/** The loan states as text, for [LoanStateStore]. A text that can not be read gives null. */
object LoanStateCodec {

    const val PHONE = "phone_loan"
    const val WATCH = "watch_loan"

    private val json = Json { ignoreUnknownKeys = true }

    fun encode(state: PhoneLoanState): String = json.encodeToString(PhoneLoanState.serializer(), state)
    fun encode(state: WatchLoanState): String = json.encodeToString(WatchLoanState.serializer(), state)
    fun decodePhone(text: String): PhoneLoanState? = runCatching { json.decodeFromString(PhoneLoanState.serializer(), text) }.getOrNull()
    fun decodeWatch(text: String): WatchLoanState? = runCatching { json.decodeFromString(WatchLoanState.serializer(), text) }.getOrNull()
}
