package app.aaps.wear.engine.loan

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScrollIndicator
import androidx.wear.compose.material3.Text
import app.aaps.core.interfaces.handover.LoanRefusal
import app.aaps.core.interfaces.handover.LoanWatchStatus
import app.aaps.core.interfaces.handover.WatchLoanState
import app.aaps.wear.engine.R
import app.aaps.wear.engine.WatchEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/**
 * AAPS on watch, the watch's screen: Start while the phone has the pump, the status tiles and End while the watch has
 * it, and why it stopped. Works without the engine (Start needs none); the tiles come from the engine while it runs.
 */
class LoanWatchActivity : ComponentActivity() {

    private val askPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                val state by WatchLoan.state.collectAsState()
                val refusal by WatchLoan.refusal.collectAsState()
                val waiting by WatchLoan.waiting.collectAsState()
                var confirming by remember { mutableStateOf(false) }
                var status by remember { mutableStateOf<LoanWatchStatus?>(null) }
                var logResult by remember { mutableStateOf<Boolean?>(null) }
                val scope = rememberCoroutineScope()
                LaunchedEffect(state) {
                    confirming = false
                    while (state is WatchLoanState.Holding || state is WatchLoanState.Returning) {
                        status = WatchEngine.status()
                        delay(STATUS_REFRESH_MS)
                    }
                }
                val listState = rememberScalingLazyListState()
                Box(modifier = Modifier.fillMaxSize()) {
                    ScalingLazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 32.dp)
                    ) {
                        item { ListHeader { Text(stringResource(R.string.loan_title), textAlign = TextAlign.Center) } }
                        when (val current = state) {
                            is WatchLoanState.Idle       -> {
                                item { Centered(stringResource(R.string.loan_phone_in_control)) }
                                if (confirming) {
                                    item { Centered(stringResource(R.string.loan_start_facts)) }
                                    item { Wide(stringResource(R.string.loan_confirm)) { WatchLoan.requestStart() } }
                                    item { Wide(stringResource(R.string.loan_cancel)) { confirming = false } }
                                } else item { Wide(stringResource(R.string.loan_start)) { confirming = true } }
                            }

                            is WatchLoanState.Requesting -> item { Centered(stringResource(R.string.loan_starting)) }
                            is WatchLoanState.Holding    -> {
                                item { Centered(stringResource(R.string.loan_in_control)) }
                                status?.let { s -> tiles(s).forEach { (title, value) -> item { Tile(title, value) } } }
                                when {
                                    waiting    -> item { Centered(stringResource(R.string.loan_ending)) }
                                    confirming -> {
                                        item { Centered(stringResource(R.string.loan_end_confirm)) }
                                        item { Wide(stringResource(R.string.loan_confirm)) { WatchLoan.requestEnd() } }
                                        item { Wide(stringResource(R.string.loan_cancel)) { confirming = false } }
                                    }

                                    else       -> item { Wide(stringResource(R.string.loan_end)) { confirming = true } }
                                }
                            }

                            is WatchLoanState.Returning  -> item { Centered(stringResource(R.string.loan_ending)) }
                            is WatchLoanState.Stopped    -> {
                                item { Centered(stringResource(R.string.loan_stopped)) }
                                item { Centered(stringResource(LoanAlarms.stopText(current.reason))) }
                                item { Centered(stringResource(R.string.loan_no_pump_fallback)) }
                                item { Wide(stringResource(R.string.loan_dismiss)) { WatchLoan.dismissStopped() } }
                            }
                        }
                        refusal?.let { r -> item { Centered(stringResource(refusalText(r))) } }
                        if (!hasBluetoothPermission()) item {
                            Wide(stringResource(R.string.loan_allow_bluetooth)) {
                                askPermission.launch(arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT))
                            }
                        }
                        item {
                            Wide(stringResource(R.string.loan_send_log)) { scope.launch { logResult = WatchEngine.sendLog() } }
                        }
                        logResult?.let { item { Centered(stringResource(if (it) R.string.loan_log_sent else R.string.loan_log_not_sent)) } }
                    }
                    ScrollIndicator(state = listState, modifier = Modifier.align(Alignment.CenterEnd))
                }
            }
        }
    }

    /** Loop, sensor, pump and temp basal, each as a title and its value. */
    private fun tiles(status: LoanWatchStatus): List<Pair<String, String>> {
        val now = System.currentTimeMillis()
        val possible = ((now - status.startedAt) / FIVE_MINUTES).toInt().coerceAtLeast(1)
        val loop = status.lastLoopAt?.let { getString(R.string.loan_age_minutes, ((now - it) / 60_000L).toInt()) } ?: getString(R.string.loan_never)
        val pumpContact = status.pumpLastContact?.let { getString(R.string.loan_age_minutes, ((now - it) / 60_000L).toInt()) } ?: getString(R.string.loan_never)
        val reservoir = status.reservoir?.let { getString(R.string.loan_reservoir, getString(R.string.loan_units, it)) }
        val tempBasal = if (status.tempBasalRate == null || (status.tempBasalEnd ?: 0L) < now) getString(R.string.loan_no_temp_basal)
        else getString(R.string.loan_temp_basal_until, getString(R.string.loan_rate, status.tempBasalRate), DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(status.tempBasalEnd ?: now)))
        return listOf(
            getString(R.string.loan_tile_loop) to getString(R.string.loan_two_lines, loop, getString(R.string.loan_tile_count, status.loops, possible)),
            getString(R.string.loan_tile_sensor) to getString(R.string.loan_tile_count, status.readings, possible),
            getString(R.string.loan_tile_pump) to (reservoir?.let { getString(R.string.loan_two_lines, it, pumpContact) } ?: pumpContact),
            getString(R.string.loan_tile_temp_basal) to tempBasal
        )
    }

    private fun hasBluetoothPermission(): Boolean =
        listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            .all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

    private companion object {

        const val STATUS_REFRESH_MS = 15_000L
        const val FIVE_MINUTES = 5 * 60_000L
    }
}

fun refusalText(refusal: LoanRefusal): Int = when (refusal) {
    LoanRefusal.BUSY                     -> R.string.loan_refusal_busy
    LoanRefusal.PUMP_NOT_SUPPORTED       -> R.string.loan_refusal_pump_not_supported
    LoanRefusal.PUMP_NOT_RUNNING         -> R.string.loan_refusal_pump_not_running
    LoanRefusal.PUMP_BUSY                -> R.string.loan_refusal_pump_busy
    LoanRefusal.DELIVERY_UNCERTAIN       -> R.string.loan_refusal_delivery_uncertain
    LoanRefusal.LOOP_NOT_CLOSED          -> R.string.loan_refusal_loop_not_closed
    LoanRefusal.NO_PROFILE               -> R.string.loan_refusal_no_profile
    LoanRefusal.VERSION_MISMATCH         -> R.string.loan_refusal_version_mismatch
    LoanRefusal.CLOCK_OFF                -> R.string.loan_refusal_clock_off
    LoanRefusal.TIME_ZONE_DIFFERS        -> R.string.loan_refusal_time_zone_differs
    LoanRefusal.WATCH_BATTERY_LOW        -> R.string.loan_refusal_watch_battery_low
    LoanRefusal.WATCH_NO_GLUCOSE         -> R.string.loan_refusal_watch_no_glucose
    LoanRefusal.WATCH_NOTIFICATIONS_OFF  -> R.string.loan_refusal_watch_notifications_off
    LoanRefusal.WATCH_BATTERY_RESTRICTED -> R.string.loan_refusal_watch_battery_restricted
    LoanRefusal.NOT_REQUESTING           -> R.string.loan_refusal_not_requesting
    LoanRefusal.GRANT_EXPIRED            -> R.string.loan_refusal_grant_expired
    LoanRefusal.GRANT_UNREADABLE         -> R.string.loan_refusal_grant_unreadable
    LoanRefusal.NEVER_ARRIVED            -> R.string.loan_refusal_never_arrived
    LoanRefusal.RELEASE_FAILED           -> R.string.loan_refusal_release_failed
    LoanRefusal.GRANT_FAILED             -> R.string.loan_refusal_grant_failed
    LoanRefusal.PHONE_DID_NOT_ANSWER     -> R.string.loan_refusal_phone_did_not_answer
    LoanRefusal.PHONE_NOT_IN_REACH       -> R.string.loan_refusal_phone_not_in_reach
}

@Composable
private fun Centered(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
}

@Composable
private fun Tile(title: String, value: String) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(title, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
        Text(value, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun Wide(text: String, onClick: () -> Unit) {
    Button(onClick = onClick, modifier = Modifier.fillMaxWidth()) { Text(text) }
}
