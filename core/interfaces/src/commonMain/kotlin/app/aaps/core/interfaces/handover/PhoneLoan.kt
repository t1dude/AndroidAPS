package app.aaps.core.interfaces.handover

import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/** AAPS on watch, the phone's side, for its screens. */
interface PhoneLoan {

    /** The saved loan state. [PhoneLoanState.Home] when the phone has the pump. */
    val state: StateFlow<PhoneLoanState>

    /** How the watch is doing, from its last record batch. Null outside a loan or before the first batch. */
    val watchStatus: StateFlow<LoanWatchStatus?>

    /** Why a start or a hand off did not happen, for a message on the phone. */
    val refusals: SharedFlow<LoanRefusal>

    /** The result of the audit at the last Take Back, null when there was none or it found nothing to book. */
    val auditNotice: StateFlow<LoanAudit?>

    /** Why Start would be refused on the phone's side now, null when it may start. */
    suspend fun startRefusal(): LoanRefusal?

    /** Start AAPS on watch, tapped on the phone: asks the watch, which runs its own checks and asks for the pump. */
    fun startOnWatch()

    /** End AAPS on watch, tapped on the phone: asks the watch to give the pump back. A refusal comes in [refusals]. */
    fun endOnWatch()

    /** Take back pump, after the user confirmed it. */
    fun takeBack()

    fun dismissAuditNotice()
}

/**
 * The audit at Take Back: what the pump says it gave, against the records the phone has. [booked] is the
 * insulin booked as a bolus for the difference (IOB errs high), 0 when nothing was booked.
 */
data class LoanAudit(val at: Long, val delivered: Double, val expected: Double, val booked: Double, val problem: Problem? = null) {

    enum class Problem {

        /** The pump reported less than before. Nothing was booked. */
        COUNTER_WENT_DOWN,

        /** The pump did not report what it gave. Nothing was booked. */
        NO_COUNTER
    }

    companion object {

        /** A pod gives insulin in pulses of this much. */
        const val PULSE = 0.05

        /** Differences up to this, above one pulse, are rounding and timing, not missing records. */
        const val TOLERANCE = 0.15

        /**
         * The insulin to book for the difference: [given] is what the pump says it gave since the release, [expected]
         * what the records say. More given than the records hold, by over one pulse and [TOLERANCE], is booked, so IOB
         * errs high. Less given is no reason to book anything.
         */
        fun excess(given: Double, expected: Double): Double {
            val difference = given - expected
            return if (difference > PULSE + TOLERANCE) difference else 0.0
        }
    }
}
