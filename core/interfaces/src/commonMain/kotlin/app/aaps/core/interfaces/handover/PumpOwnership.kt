package app.aaps.core.interfaces.handover

import app.aaps.core.interfaces.queue.Command
import kotlinx.coroutines.flow.StateFlow

/**
 * The gate: may this device command the pump now? On the phone that is the saved phone loan state
 * ([PhoneLoanState.Home]), on the watch the saved watch loan state ([WatchLoanState.Holding]). When the
 * state can not be read, the answer is no.
 *
 * The command queue asks [allows] for every command, the loop and the keep alive ask [mayCommandPump]. So
 * every way to the pump is closed while the other device has it: the loop, a bolus from any screen, the
 * watch's remote bolus, SMS, automation, Nightscout remote commands.
 */
interface PumpOwnership {

    /** True while this device may command the pump. */
    val mayCommandPump: Boolean

    /** [mayCommandPump] for the UI. */
    val mayCommandPumpFlow: StateFlow<Boolean>

    /**
     * True when [command] may go to the pump. While the pump changes hands the loan itself runs a few commands
     * ([handOff]): only a temp basal cancel and a status read pass then.
     */
    fun allows(command: Command): Boolean

    /** Runs [block] with the hand off pass open (see [allows]). Only for the loan's own steps. */
    suspend fun <T> handOff(block: suspend () -> T): T
}
