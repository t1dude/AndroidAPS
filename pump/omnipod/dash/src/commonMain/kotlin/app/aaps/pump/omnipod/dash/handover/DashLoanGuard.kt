package app.aaps.pump.omnipod.dash.handover

import app.aaps.pump.omnipod.common.handover.OmnipodLoanGuard
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn

/** The Dash pod's guard against another controller, a type of its own so it never mixes with the Omnipod 5 one. */
@SingleIn(AppScope::class)
@Inject
class DashLoanGuard : OmnipodLoanGuard()
