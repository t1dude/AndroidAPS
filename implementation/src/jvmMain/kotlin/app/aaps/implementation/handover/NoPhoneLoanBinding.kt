package app.aaps.implementation.handover

import app.aaps.core.interfaces.handover.NoPhoneLoan
import app.aaps.core.interfaces.handover.PhoneLoan
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.BindingContainer
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.SingleIn

/** No Wear OS watch app here, so no loan: the overview never offers AAPS on watch. See [NoPhoneLoan]. */
@ContributesTo(AppScope::class)
@BindingContainer
object NoPhoneLoanBinding {

    @Provides
    @SingleIn(AppScope::class)
    fun providePhoneLoan(): PhoneLoan = NoPhoneLoan()
}
