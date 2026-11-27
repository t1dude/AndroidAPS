package app.aaps.pump.omnipod.dash.handover

import app.aaps.pump.omnipod.common.handover.OmnipodLoanGuard

/** The Dash pod's guard against another controller, a type of its own so it never mixes with the Omnipod 5 one. */
class DashLoanGuard : OmnipodLoanGuard()
