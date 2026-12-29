package app.aaps.wear.handover

/** Whether this watch does the looping (AAPS on watch), for the symbol on the watch face. */
enum class WatchLooping {

    /** The phone has the pump: no symbol. */
    OFF,

    /** The watch has the pump and loops. */
    LOOPING,

    /** The watch should loop, but has not for [LATE_MS], or it stopped. */
    LATE;

    companion object {

        const val LATE_MS = 15 * 60_000L

        /** For a watch that has the pump since [holdingSince] and last looped well at [lastLoopAt], 0 if not yet. */
        fun of(lastLoopAt: Long, holdingSince: Long, now: Long): WatchLooping =
            if (now - maxOf(lastLoopAt, holdingSince) >= LATE_MS) LATE else LOOPING
    }
}
