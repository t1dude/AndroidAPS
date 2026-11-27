package app.aaps.ui.compose.loan

import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.aaps.core.interfaces.handover.LoanAudit
import app.aaps.core.interfaces.handover.LoanRefusal
import app.aaps.core.interfaces.handover.LoanWatchStatus
import app.aaps.core.interfaces.handover.PhoneLoan
import app.aaps.core.interfaces.handover.PhoneLoanState
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * AAPS on watch on the phone's overview: who has the pump, how the watch is doing, Start and Take Back.
 * Registers itself, like the overview's other view models.
 */
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
@ViewModelKey
@Stable
@Inject
class PhoneLoanViewModel(private val phoneLoan: PhoneLoan) : ViewModel() {

    val state: StateFlow<PhoneLoanState> = phoneLoan.state
    val watchStatus: StateFlow<LoanWatchStatus?> = phoneLoan.watchStatus
    val auditNotice: StateFlow<LoanAudit?> = phoneLoan.auditNotice

    /** The last refusal, for a while. */
    private val _refusal = MutableStateFlow<LoanRefusal?>(null)
    val refusal: StateFlow<LoanRefusal?> = _refusal.asStateFlow()

    /** Whether Start can be offered: the phone has a pump that can go to the watch. */
    private val _canStart = MutableStateFlow(false)
    val canStart: StateFlow<Boolean> = _canStart.asStateFlow()

    init {
        viewModelScope.launch {
            phoneLoan.refusals.collect {
                _refusal.value = it
                delay(REFUSAL_SHOWN_MS)
                if (_refusal.value == it) _refusal.value = null
            }
        }
        viewModelScope.launch {
            state.collect { _canStart.value = it is PhoneLoanState.Home && phoneLoan.startRefusal() != LoanRefusal.PUMP_NOT_SUPPORTED }
        }
    }

    fun start() = phoneLoan.startOnWatch()

    fun takeBack() = phoneLoan.takeBack()

    fun dismissAudit() = phoneLoan.dismissAuditNotice()

    private companion object {

        const val REFUSAL_SHOWN_MS = 15_000L
    }
}
