package app.aaps.wear.engine.loan

import kotlinx.coroutines.delay

/** Waits for the watch's own reading of the time of a phone reading. Ends as soon as it is there, so the watch can sleep again. */
internal class OwnReadingWait(private val hasReading: suspend (at: Long) -> Boolean) {

    /** True when the watch has no reading of [at] after [WAIT_MS]. */
    suspend fun isMissed(at: Long): Boolean {
        repeat((WAIT_MS / CHECK_MS).toInt()) {
            if (hasReading(at)) return false
            delay(CHECK_MS)
        }
        return !hasReading(at)
    }

    companion object {

        const val WAIT_MS = 60_000L
        const val CHECK_MS = 5_000L
    }
}
