package app.aaps.wear.engine.loan

/**
 * Can the watch reach the pump? A loop that needs no change does not connect to the pump, so an old last contact alone
 * says nothing. The pump counts as lost when:
 * - the watch tried for [TRYING_MS] and got no contact; or
 * - there was no contact at all for [QUIET_MS]. The keep alive reads the pump when the last contact is 15 minutes old,
 *   and it looks every 5 minutes, so a contact can be 20 minutes old with a pump that is fine.
 */
internal class PumpContact(private val startedAt: Long) {

    private var noLinkSince: Long? = null
    private var commandFailedSince: Long? = null

    /** The queue waits for the link to the pump. */
    @Synchronized
    fun onConnecting(now: Long) {
        if (noLinkSince == null) noLinkSince = now
    }

    /** The queue ran its commands over the link. */
    @Synchronized
    fun onLink() {
        noLinkSince = null
    }

    /** The loop asked for a change at [at], and the pump did not make it. */
    @Synchronized
    fun onCommandFailed(at: Long) {
        if (commandFailedSince == null) commandFailedSince = at
    }

    /** @param lastContact when the pump last sent its data */
    @Synchronized
    fun isLost(now: Long, lastContact: Long): Boolean {
        noLinkSince = noLinkSince?.takeIf { it > lastContact }
        commandFailedSince = commandFailedSince?.takeIf { it > lastContact }
        val tryingSince = listOfNotNull(noLinkSince, commandFailedSince).minOrNull()
        return now - maxOf(lastContact, startedAt) >= QUIET_MS || (tryingSince != null && now - tryingSince >= TRYING_MS)
    }

    /** The last connection failed, and the tries began less than [RETRY_MS] ago. After that only the loop tries: it saves the battery. */
    @Synchronized
    fun shouldRetry(now: Long, lastContact: Long): Boolean {
        noLinkSince = noLinkSince?.takeIf { it > lastContact }
        return noLinkSince?.let { now - it < RETRY_MS } == true
    }

    companion object {

        const val TRYING_MS = 5 * 60_000L
        const val QUIET_MS = 25 * 60_000L
        const val RETRY_MS = 30 * 60_000L
    }
}
