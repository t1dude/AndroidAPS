package app.aaps.ui.compose.loan

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Watch
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.aaps.core.interfaces.InterfacesStrings
import app.aaps.core.interfaces.handover.LoanAudit
import app.aaps.core.interfaces.handover.LoanRefusal
import app.aaps.core.interfaces.handover.LoanWatchStatus
import app.aaps.core.interfaces.handover.PhoneLoanState
import app.aaps.core.keys.interfaces.TextRef
import app.aaps.core.objects.extensions.tickerFlow
import app.aaps.core.ui.CoreUiStrings
import app.aaps.core.ui.compose.AapsTheme
import app.aaps.core.ui.compose.LocalDateUtil
import app.aaps.core.ui.compose.dialogs.OkCancelDialog
import app.aaps.core.ui.compose.metroViewModel
import app.aaps.core.ui.compose.stringResource
import app.aaps.ui.UiStrings
import app.aaps.ui.compose.overview.OverviewBannerCard

/**
 * AAPS on watch on the phone's overview. While the phone has the pump: Start (only for a pump that can go to the
 * watch). While the watch has it: "The watch is in control", how the watch is doing, and Take back pump, which is
 * always there, because the watch may be gone. After a Take Back: the audit, if it booked insulin.
 */
@Composable
fun PhoneLoanBanner(viewModel: PhoneLoanViewModel = metroViewModel(), modifier: Modifier = Modifier) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val status by viewModel.watchStatus.collectAsStateWithLifecycle()
    val audit by viewModel.auditNotice.collectAsStateWithLifecycle()
    val refusal by viewModel.refusal.collectAsStateWithLifecycle()
    val canStart by viewModel.canStart.collectAsStateWithLifecycle()
    var confirmTakeBack by remember { mutableStateOf(false) }
    var confirmStart by remember { mutableStateOf(false) }
    val dateUtil = LocalDateUtil.current
    var now by remember { mutableLongStateOf(dateUtil.now()) }
    LaunchedEffect(Unit) { tickerFlow(30_000L).collect { now = dateUtil.now() } }

    val refusalLine = refusal?.let { stringResource(UiStrings.loan_refused, stringResource(refusalText(it))) }
    when (val current = state) {
        is PhoneLoanState.Home       -> if (canStart || refusalLine != null) OverviewBannerCard(
            icon = Icons.Filled.Watch,
            color = AapsTheme.generalColors.statusNormal,
            title = stringResource(UiStrings.loan_title),
            lines = listOfNotNull(stringResource(UiStrings.loan_phone_in_control), refusalLine),
            modifier = modifier,
            actions = if (canStart) {
                { OutlinedButton(onClick = { confirmStart = true }) { Text(stringResource(UiStrings.loan_start)) } }
            } else null
        )

        is PhoneLoanState.Lending    -> OverviewBannerCard(
            icon = Icons.Filled.Watch,
            color = AapsTheme.generalColors.statusWarning,
            title = stringResource(UiStrings.loan_title),
            lines = listOfNotNull(stringResource(UiStrings.loan_starting), refusalLine),
            modifier = modifier,
            actions = { FilledTonalButton(onClick = { confirmTakeBack = true }) { Text(stringResource(UiStrings.loan_take_back)) } }
        )

        is PhoneLoanState.Lent       -> OverviewBannerCard(
            icon = Icons.Filled.Watch,
            color = AapsTheme.generalColors.statusNormal,
            title = stringResource(UiStrings.loan_watch_in_control),
            lines = statusLines(status, current.since, now),
            modifier = modifier,
            actions = { FilledTonalButton(onClick = { confirmTakeBack = true }) { Text(stringResource(UiStrings.loan_take_back)) } }
        )

        is PhoneLoanState.TakingBack -> OverviewBannerCard(
            icon = Icons.Filled.Watch,
            color = AapsTheme.generalColors.statusWarning,
            title = stringResource(UiStrings.loan_title),
            lines = listOf(stringResource(UiStrings.loan_taking_back)),
            modifier = modifier,
            // Again, as a second tap on Take Back: the pump could not be reached the first time
            actions = { OutlinedButton(onClick = viewModel::takeBack) { Text(stringResource(UiStrings.loan_take_back)) } }
        )
    }
    audit?.let { notice -> AuditCard(notice, onDismiss = viewModel::dismissAudit, modifier = modifier) }

    if (confirmStart)
        OkCancelDialog(
            title = stringResource(UiStrings.loan_start),
            message = stringResource(UiStrings.loan_start_confirm),
            onConfirm = {
                confirmStart = false
                viewModel.start()
            },
            onDismiss = { confirmStart = false }
        )
    if (confirmTakeBack)
        OkCancelDialog(
            title = stringResource(UiStrings.loan_take_back),
            message = stringResource(if (state is PhoneLoanState.Lending) UiStrings.loan_take_back_confirm_start else UiStrings.loan_take_back_confirm),
            onConfirm = {
                confirmTakeBack = false
                viewModel.takeBack()
            },
            onDismiss = { confirmTakeBack = false }
        )
}

@Composable
private fun statusLines(status: LoanWatchStatus?, since: Long, now: Long): List<String> {
    if (status == null) return listOf(stringResource(UiStrings.loan_no_update_yet, minutesAgo(since, now)))
    return listOfNotNull(
        status.lastLoopAt?.let { stringResource(UiStrings.loan_last_loop, minutesAgo(it, now)) } ?: stringResource(UiStrings.loan_no_loop_yet),
        status.iob?.let { stringResource(UiStrings.loan_iob, stringResource(InterfacesStrings.format_insulin_units, it)) },
        stringResource(UiStrings.loan_last_update, minutesAgo(status.at, now))
    )
}

@Composable
private fun AuditCard(audit: LoanAudit, onDismiss: () -> Unit, modifier: Modifier) {
    val line = when {
        audit.problem == LoanAudit.Problem.COUNTER_WENT_DOWN -> stringResource(UiStrings.loan_audit_counter_down)
        audit.booked > 0.0                                   -> stringResource(UiStrings.loan_audit_booked, stringResource(InterfacesStrings.format_insulin_units, audit.booked))
        else                                                 -> return
    }
    OverviewBannerCard(
        icon = Icons.Filled.Watch,
        color = AapsTheme.generalColors.statusWarning,
        title = stringResource(UiStrings.loan_audit_title),
        lines = listOf(line),
        modifier = modifier,
        actions = { OutlinedButton(onClick = onDismiss) { Text(stringResource(CoreUiStrings.dismiss)) } }
    )
}

private fun minutesAgo(at: Long, now: Long): Int = ((now - at) / 60_000L).toInt().coerceAtLeast(0)

private fun refusalText(refusal: LoanRefusal): TextRef = when (refusal) {
    LoanRefusal.BUSY                     -> UiStrings.loan_refusal_busy
    LoanRefusal.PUMP_NOT_SUPPORTED       -> UiStrings.loan_refusal_pump_not_supported
    LoanRefusal.PUMP_NOT_RUNNING         -> UiStrings.loan_refusal_pump_not_running
    LoanRefusal.PUMP_BUSY                -> UiStrings.loan_refusal_pump_busy
    LoanRefusal.DELIVERY_UNCERTAIN       -> UiStrings.loan_refusal_delivery_uncertain
    LoanRefusal.LOOP_NOT_CLOSED          -> UiStrings.loan_refusal_loop_not_closed
    LoanRefusal.NO_PROFILE               -> UiStrings.loan_refusal_no_profile
    LoanRefusal.VERSION_MISMATCH         -> UiStrings.loan_refusal_version_mismatch
    LoanRefusal.CLOCK_OFF                -> UiStrings.loan_refusal_clock_off
    LoanRefusal.TIME_ZONE_DIFFERS        -> UiStrings.loan_refusal_time_zone_differs
    LoanRefusal.WATCH_BATTERY_LOW        -> UiStrings.loan_refusal_watch_battery_low
    LoanRefusal.WATCH_NO_GLUCOSE         -> UiStrings.loan_refusal_watch_no_glucose
    LoanRefusal.WATCH_NOTIFICATIONS_OFF  -> UiStrings.loan_refusal_watch_notifications_off
    LoanRefusal.WATCH_BATTERY_RESTRICTED -> UiStrings.loan_refusal_watch_battery_restricted
    LoanRefusal.NOT_REQUESTING,
    LoanRefusal.GRANT_EXPIRED,
    LoanRefusal.GRANT_UNREADABLE,
    LoanRefusal.NEVER_ARRIVED            -> UiStrings.loan_refusal_did_not_arrive
    LoanRefusal.RELEASE_FAILED,
    LoanRefusal.GRANT_FAILED             -> UiStrings.loan_refusal_release_failed
    LoanRefusal.PHONE_DID_NOT_ANSWER,
    LoanRefusal.PHONE_NOT_IN_REACH       -> UiStrings.loan_refusal_no_answer
}
