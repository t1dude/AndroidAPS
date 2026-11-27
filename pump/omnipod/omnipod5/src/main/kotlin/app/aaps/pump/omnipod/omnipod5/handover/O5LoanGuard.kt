package app.aaps.pump.omnipod.omnipod5.handover

import app.aaps.pump.omnipod.common.handover.OmnipodLoanGuard
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn

/** The Omnipod 5 pod's guard against another controller, a type of its own so it never mixes with the Dash one. */
@SingleIn(AppScope::class)
@Inject
class O5LoanGuard : OmnipodLoanGuard()
