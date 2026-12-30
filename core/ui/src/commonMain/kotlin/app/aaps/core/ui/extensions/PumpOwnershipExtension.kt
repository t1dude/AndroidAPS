package app.aaps.core.ui.extensions

import app.aaps.core.interfaces.handover.PumpOwnership
import app.aaps.core.keys.interfaces.TextRef
import app.aaps.core.ui.CoreUiStrings

/** Why this device does not command the pump, for the user. */
fun PumpOwnership.noPumpText(): TextRef = if (pumpComesBack) CoreUiStrings.loop_pump_comes_back else CoreUiStrings.loop_pump_on_other_device
