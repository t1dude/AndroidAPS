package app.aaps.implementation.handover

import app.aaps.core.interfaces.handover.LoanStateStore
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn

/**
 * AAPS on watch needs the Wear OS watch app and its phone link, which the desktop app does not have. No loan can start here, so there is
 * never a loan state: the phone always has its pump. A write is refused, so nothing can pretend to lend.
 */
@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
@Inject
class NoLoanStateStore : LoanStateStore {

    override fun read(name: String): LoanStateStore.Read = LoanStateStore.Read.Missing

    override fun write(name: String, text: String): Boolean = false
}
