package app.aaps.pump.omnipod.common.handover

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.concurrent.Volatile

/**
 * AAPS on watch, Omnipod (Dash and Omnipod 5): finds another controller of the pod.
 *
 * Each session with the pod counts up a sequence number (EAP-AKA SQN). Two devices with the same pod each count
 * their own. When a device comes with a number the pod has seen already, the pod asks it to resynchronize. A
 * device that takes the pod back with its own older session ([expectResynchronization]) expects that once. Any
 * other resynchronization means another device used the pod since: [otherControllerAt]. The watch then stops
 * (it refuses every command, see `WatchPumpOwnership`), the phone alerts and checks the insulin the pod gave.
 */
open class OmnipodLoanGuard {

    @Volatile private var expectResynchronization = false

    private val _otherControllerAt = MutableStateFlow<Long?>(null)
    val otherControllerAt: StateFlow<Long?> = _otherControllerAt.asStateFlow()

    /** At a take: the first session may ask for a resynchronization, and nothing was found yet. */
    fun onTake() {
        expectResynchronization = true
        _otherControllerAt.value = null
    }

    /** The pod asked for a resynchronization. */
    fun onResynchronization(now: Long) {
        if (expectResynchronization) expectResynchronization = false
        else _otherControllerAt.value = now
    }

    /** A session without a resynchronization: the next one is no longer expected. */
    fun onSessionEstablished() {
        expectResynchronization = false
    }
}
