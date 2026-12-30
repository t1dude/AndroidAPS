package app.aaps.wear.engine.loan

import kotlinx.coroutines.delay

/**
 * After a failed connection: reads the pump again a minute later, and so on, for [PumpContact.RETRY_MS] at most, so the
 * watch does not wait for the next loop. It only reads. A command that failed is never sent again: [onBack] lets the loop
 * calculate anew, with what the pump did in the meantime.
 */
internal class PumpRetry(
    private val contact: PumpContact,
    private val now: () -> Long,
    private val lastContact: () -> Long,
    private val holdsPump: () -> Boolean,
    private val readPump: suspend () -> Unit,
    private val onBack: suspend () -> Unit
) {

    suspend fun run() {
        val failedAt = now()
        while (contact.shouldRetry(now(), lastContact())) {
            delay(WAIT_MS)
            if (!holdsPump()) return
            // The loop or the user can have reached it while this waited
            if (lastContact() <= failedAt) readPump()
            if (!holdsPump()) return
            if (lastContact() > failedAt) return onBack()
        }
    }

    companion object {

        const val WAIT_MS = 60_000L
    }
}
