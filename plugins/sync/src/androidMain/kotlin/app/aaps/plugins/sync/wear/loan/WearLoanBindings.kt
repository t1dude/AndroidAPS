package app.aaps.plugins.sync.wear.loan

import android.content.Context
import app.aaps.core.interfaces.handover.LoanLink
import app.aaps.core.interfaces.handover.LoanSlot
import app.aaps.core.interfaces.logging.AAPSLogger
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.BindingContainer
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.SingleIn

/** The phone's end of the loan link. The watch makes its own, because it needs one before it has a graph. */
@ContributesTo(AppScope::class)
@BindingContainer
object WearLoanBindings {

    @Provides
    @SingleIn(AppScope::class)
    fun loanLink(context: Context, aapsLogger: AAPSLogger): LoanLink = WearLoanLink(context, LoanSlot.Sender.PHONE, aapsLogger)
}
