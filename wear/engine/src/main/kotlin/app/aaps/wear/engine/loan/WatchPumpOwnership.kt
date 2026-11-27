package app.aaps.wear.engine.loan

import app.aaps.core.interfaces.handover.PumpHandover
import app.aaps.core.interfaces.handover.PumpOwnership
import app.aaps.core.interfaces.plugin.ActivePlugin
import app.aaps.core.interfaces.queue.Command
import app.aaps.implementation.queue.commands.CommandCancelTempBasal
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import java.util.concurrent.atomic.AtomicInteger

/**
 * The watch's gate (see [PumpOwnership]): the engine may command the pump only while the watch holds it
 * ([WatchLoan.state] is `Holding`), and not at all once its pump driver found another controller. That check is
 * here, in the gate, so the next command after the driver found it is already refused: the loan's own stop follows
 * a moment later.
 */
@SingleIn(AppScope::class)
@Inject
class WatchPumpOwnership(private val activePlugin: ActivePlugin) : PumpOwnership {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val handOffPasses = AtomicInteger(0)

    override val mayCommandPump: Boolean
        get() = WatchLoan.mayCommandPump && (activePlugin.activePump as? PumpHandover)?.otherControllerAt?.value == null

    override val mayCommandPumpFlow: StateFlow<Boolean> =
        WatchLoan.state.map { mayCommandPump }.stateIn(scope, SharingStarted.Eagerly, mayCommandPump)

    override fun allows(command: Command): Boolean {
        if (mayCommandPump) return true
        if (handOffPasses.get() <= 0) return false
        return command.commandType == Command.CommandType.READSTATUS || command is CommandCancelTempBasal
    }

    override suspend fun <T> handOff(block: suspend () -> T): T {
        handOffPasses.incrementAndGet()
        try {
            return block()
        } finally {
            handOffPasses.decrementAndGet()
        }
    }
}
