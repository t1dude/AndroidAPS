package app.aaps.plugins.sync.wear.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import app.aaps.core.interfaces.InterfacesStrings
import app.aaps.core.interfaces.handover.LoanAudit
import app.aaps.core.interfaces.handover.LoanRefusal
import app.aaps.core.interfaces.handover.LoanWatchStatus
import app.aaps.core.interfaces.handover.PhoneLoanState
import app.aaps.core.keys.interfaces.TextRef
import app.aaps.core.ui.CoreUiStrings
import app.aaps.core.ui.compose.AapsSpacing
import app.aaps.core.ui.compose.dialogs.OkCancelDialog
import app.aaps.core.ui.compose.stringResource
import app.aaps.plugins.sync.SyncStrings

/** AAPS on watch, for the card on the Wear screen. */
data class WatchLoanUiState(
    val state: PhoneLoanState = PhoneLoanState.Home(0),
    /** The saved state could not be read: the phone does not know who has the pump. */
    val unknown: Boolean = false,
    val canStart: Boolean = false,
    /** Start or End was tapped and the watch did not answer yet. */
    val waiting: Boolean = false,
    val refusal: LoanRefusal? = null,
    val status: LoanWatchStatus? = null,
    val audit: LoanAudit? = null,
    val now: Long = 0
)

private enum class LoanQuestion { START, END, TAKE_BACK }

/**
 * AAPS on watch: who has the pump, how the watch is doing, Start, End, and Take back pump for a watch that is off
 * or lost. Not shown for a pump that can not go to the watch.
 */
@Composable
internal fun WatchLoanCard(
    loan: WatchLoanUiState,
    onStart: () -> Unit,
    onEnd: () -> Unit,
    onTakeBack: () -> Unit,
    onDismissAudit: () -> Unit,
    modifier: Modifier = Modifier
) {
    val atHome = loan.state is PhoneLoanState.Home && !loan.unknown
    val auditLine = loan.audit?.let { auditText(it) }
    if (atHome && !loan.canStart && auditLine == null) return

    var question by remember { mutableStateOf<LoanQuestion?>(null) }

    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(AapsSpacing.large),
            verticalArrangement = Arrangement.spacedBy(AapsSpacing.medium)
        ) {
            Text(text = stringResource(SyncStrings.loan_title), style = MaterialTheme.typography.titleMedium)
            stateLines(loan).forEach { Text(text = it, style = MaterialTheme.typography.bodyMedium) }
            if (loan.waiting) Text(text = stringResource(SyncStrings.loan_waiting), style = MaterialTheme.typography.bodyMedium)
            loan.refusal?.let {
                Text(
                    text = stringResource(if (atHome) SyncStrings.loan_not_started else SyncStrings.loan_not_ended, stringResource(refusalText(it))),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
            }
            if (atHome && loan.canStart)
                Button(onClick = { question = LoanQuestion.START }, enabled = !loan.waiting, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(SyncStrings.loan_start))
                }
            if (loan.state is PhoneLoanState.Lent)
                Button(onClick = { question = LoanQuestion.END }, enabled = !loan.waiting, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(SyncStrings.loan_end))
                }
            if (!atHome)
                OutlinedButton(onClick = { question = LoanQuestion.TAKE_BACK }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(SyncStrings.loan_take_back))
                }
            auditLine?.let {
                Text(text = it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                OutlinedButton(onClick = onDismissAudit) { Text(stringResource(CoreUiStrings.dismiss)) }
            }
        }
    }

    question?.let { asked ->
        OkCancelDialog(
            title = stringResource(
                when (asked) {
                    LoanQuestion.START     -> SyncStrings.loan_start
                    LoanQuestion.END       -> SyncStrings.loan_end
                    LoanQuestion.TAKE_BACK -> SyncStrings.loan_take_back
                }
            ),
            message = stringResource(
                when (asked) {
                    LoanQuestion.START     -> SyncStrings.loan_start_confirm
                    LoanQuestion.END       -> SyncStrings.loan_end_confirm
                    LoanQuestion.TAKE_BACK -> SyncStrings.loan_take_back_confirm
                }
            ),
            onConfirm = {
                question = null
                when (asked) {
                    LoanQuestion.START     -> onStart()
                    LoanQuestion.END       -> onEnd()
                    LoanQuestion.TAKE_BACK -> onTakeBack()
                }
            },
            onDismiss = { question = null }
        )
    }
}

@Composable
private fun stateLines(loan: WatchLoanUiState): List<String> {
    if (loan.unknown) return listOf(stringResource(SyncStrings.loan_unknown))
    return when (val state = loan.state) {
        is PhoneLoanState.Home       -> listOf(stringResource(SyncStrings.loan_phone_in_control))
        is PhoneLoanState.Lending    -> listOf(stringResource(SyncStrings.loan_starting))
        is PhoneLoanState.TakingBack -> listOf(stringResource(SyncStrings.loan_taking_back))
        is PhoneLoanState.Lent       -> listOf(stringResource(SyncStrings.loan_watch_in_control)) + statusLines(loan.status, state.since, loan.now)
    }
}

@Composable
private fun statusLines(status: LoanWatchStatus?, since: Long, now: Long): List<String> {
    if (status == null) return listOf(stringResource(SyncStrings.loan_no_update_yet, minutesAgo(since, now)))
    return listOfNotNull(
        status.lastLoopAt?.let { stringResource(SyncStrings.loan_last_loop, minutesAgo(it, now)) } ?: stringResource(SyncStrings.loan_no_loop_yet),
        status.battery?.let { stringResource(SyncStrings.loan_watch_battery, it) },
        stringResource(SyncStrings.loan_last_update, minutesAgo(status.at, now))
    )
}

@Composable
private fun auditText(audit: LoanAudit): String? = when {
    audit.booked > 0.0                                   ->
        stringResource(SyncStrings.loan_audit_booked, stringResource(InterfacesStrings.format_insulin_units, audit.booked))

    audit.problem == LoanAudit.Problem.COUNTER_WENT_DOWN -> stringResource(SyncStrings.loan_audit_counter_down)
    audit.problem == LoanAudit.Problem.NO_COUNTER        -> stringResource(SyncStrings.loan_audit_no_counter)
    else                                                 -> null
}

private fun minutesAgo(at: Long, now: Long): Int = ((now - at) / 60_000L).toInt().coerceAtLeast(0)

private fun refusalText(refusal: LoanRefusal): TextRef = when (refusal) {
    LoanRefusal.BUSY                     -> SyncStrings.loan_refusal_busy
    LoanRefusal.PUMP_NOT_SUPPORTED       -> SyncStrings.loan_refusal_pump_not_supported
    LoanRefusal.PUMP_NOT_RUNNING         -> SyncStrings.loan_refusal_pump_not_running
    LoanRefusal.PUMP_CERTIFICATE_MISSING -> SyncStrings.loan_refusal_pump_certificate_missing
    LoanRefusal.PUMP_BUSY                -> SyncStrings.loan_refusal_pump_busy
    LoanRefusal.DELIVERY_UNCERTAIN       -> SyncStrings.loan_refusal_delivery_uncertain
    LoanRefusal.LOOP_NOT_CLOSED          -> SyncStrings.loan_refusal_loop_not_closed
    LoanRefusal.NO_PROFILE               -> SyncStrings.loan_refusal_no_profile
    LoanRefusal.VERSION_MISMATCH         -> SyncStrings.loan_refusal_version_mismatch
    LoanRefusal.CLOCK_OFF                -> SyncStrings.loan_refusal_clock_off
    LoanRefusal.TIME_ZONE_DIFFERS        -> SyncStrings.loan_refusal_time_zone_differs
    LoanRefusal.WATCH_BATTERY_LOW        -> SyncStrings.loan_refusal_watch_battery_low
    LoanRefusal.WATCH_NO_GLUCOSE         -> SyncStrings.loan_refusal_watch_no_glucose
    LoanRefusal.WATCH_NOTIFICATIONS_OFF  -> SyncStrings.loan_refusal_watch_notifications_off
    LoanRefusal.WATCH_BATTERY_RESTRICTED -> SyncStrings.loan_refusal_watch_battery_restricted
    LoanRefusal.NOT_REQUESTING,
    LoanRefusal.GRANT_EXPIRED,
    LoanRefusal.GRANT_UNREADABLE,
    LoanRefusal.NEVER_ARRIVED            -> SyncStrings.loan_refusal_did_not_arrive
    LoanRefusal.RELEASE_FAILED,
    LoanRefusal.GRANT_FAILED             -> SyncStrings.loan_refusal_release_failed
    LoanRefusal.PHONE_DID_NOT_ANSWER,
    LoanRefusal.PHONE_NOT_IN_REACH       -> SyncStrings.loan_refusal_no_answer
}
