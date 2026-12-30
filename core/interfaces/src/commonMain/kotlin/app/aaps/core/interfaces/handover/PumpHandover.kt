package app.aaps.core.interfaces.handover

import app.aaps.core.interfaces.plugin.ActivePlugin
import kotlinx.coroutines.flow.StateFlow

/**
 * A pump driver that can be lent to the watch (AAPS on watch): Medtrum, Omnipod Dash, Omnipod 5. The active
 * pump plugin implements it; a pump that does not, can not be lent.
 *
 * Only one device may talk to the pump. [release] stops this device talking to it (its link to the pump
 * refuses every connection from then on), [take] makes it talk to it again.
 */
interface PumpHandover {

    /** Names the driver, so the watch runs the same one. See [Driver]. */
    val handoverDriver: Driver

    /** Why the pump can not be released now (a bolus runs, an unconfirmed command), null when it can. */
    fun releaseRefusal(): LoanRefusal?

    /**
     * What the other device would miss to reach the pump, null when nothing. Only the start on the watch asks this: the
     * way back to the phone must never stop on it.
     */
    fun lendRefusal(): LoanRefusal? = null

    /**
     * Stops this device talking to the pump and returns the pump session in the driver's own text form, for
     * the other device. Null when it failed: then this device still has the pump.
     */
    suspend fun release(): String?

    /**
     * Takes the pump. With a [session] from the other device (the grant, or the hand back), the driver writes it
     * and goes on from where the other device was. With null it takes back its own session from its last
     * [release] (Take Back): the other device moved the session on, and the driver expects that once.
     * False when the session could not be taken.
     *
     * [recordsComplete]: this device already stored every record the other device made. A driver that reads the pump's
     * history to get those records may then go on from the other device's position.
     */
    suspend fun take(session: String?, recordsComplete: Boolean = false): Boolean

    /** True while this device released the pump and does not talk to it. */
    val isReleased: Boolean

    /**
     * The insulin the pump says it gave since it started, in units, for the audit at Take Back. Null when the
     * pump does not say (then the audit only uses the records).
     */
    fun deliveredInsulin(): Double?

    /**
     * When this driver found that another device used the pump while this one held it. Null when not since the
     * last [take]. While set, the driver refuses every command that adds insulin.
     */
    val otherControllerAt: StateFlow<Long?>

    enum class Driver {

        MEDTRUM,
        OMNIPOD_DASH,
        OMNIPOD_5
    }
}

/** The active pump, when it can go to the other device. `ActivePlugin.activePump` itself is only a wrapper of the driver. */
val ActivePlugin.handoverPump: PumpHandover? get() = activePump.selectedActivePump() as? PumpHandover
