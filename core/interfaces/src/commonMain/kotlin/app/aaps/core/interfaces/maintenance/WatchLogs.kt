package app.aaps.core.interfaces.maintenance

/** The log files of the watch app, for the log export of the phone. */
interface WatchLogs {

    enum class Result {

        /** The logs of the watch are in the file. */
        RECEIVED,

        /** No watch with AAPS is in reach. */
        NO_WATCH,

        /** The watch is in reach, but its logs did not come. */
        FAILED
    }

    /**
     * Asks the watch for its newest [amount] log files, and all of the last [ALWAYS_SENT_MS], and stores them as one zip in the file [target]. Takes up to a
     * few minutes. A file that was there stays when no complete new one came.
     */
    suspend fun fetch(target: String, amount: Int): Result

    companion object {

        /** All logs of the last 24 hours are sent, however few files the user set. */
        const val ALWAYS_SENT_MS = 24 * 60 * 60 * 1000L

        /** The path of the channel the phone opens to the watch. The number of files follows it. Also in the manifest of the watch app. */
        const val CHANNEL_PATH = "/aaps_logs"
    }
}
