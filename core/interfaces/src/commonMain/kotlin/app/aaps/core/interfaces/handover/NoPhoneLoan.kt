package app.aaps.core.interfaces.handover

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * [PhoneLoan] where a loan can not happen: on iOS and the desktop (no Wear OS watch app), and in the engine on the
 * watch itself. The phone always has its pump, and Start is refused as not supported, so the overview offers none.
 */
class NoPhoneLoan : PhoneLoan {

    override val state: StateFlow<PhoneLoanState> = MutableStateFlow(PhoneLoanState.Home(0))
    override val watchStatus: StateFlow<LoanWatchStatus?> = MutableStateFlow(null)
    override val refusals: SharedFlow<LoanRefusal> = MutableSharedFlow()
    override val auditNotice: StateFlow<LoanAudit?> = MutableStateFlow(null)
    override suspend fun startRefusal(): LoanRefusal = LoanRefusal.PUMP_NOT_SUPPORTED
    override fun startOnWatch() = Unit
    override fun endOnWatch() = Unit
    override fun takeBack() = Unit
    override fun dismissAuditNotice() = Unit
}
