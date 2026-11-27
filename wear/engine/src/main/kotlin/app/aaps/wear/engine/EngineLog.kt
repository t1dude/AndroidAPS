package app.aaps.wear.engine

import android.content.Context
import app.aaps.core.interfaces.handover.HandoverSnapshot
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import java.io.File

/**
 * The engine's own log on the watch (AAPS on watch): what the loan, the loop and the pump do, one line each. The
 * watch's system log is too short to hold a day, and can not be read on the watch, so this one is kept in a file
 * and goes to the phone's AAPS handover folder at the end of a loan and on request (see [sendToPhone]).
 */
@SingleIn(AppScope::class)
@Inject
class EngineLog(
    private val context: Context,
    private val aapsLogger: AAPSLogger,
    private val companion: CompanionLink
) {

    fun note(text: String) {
        aapsLogger.info(LTag.CORE, "Engine: $text")
        EngineTestLog.append(context, text)
    }

    /** The newest lines, for a screen. */
    fun lastLines(count: Int): List<String> = EngineTestLog.lastLines(context, count)

    /** The whole log with its summary on top, as a file over a Wear channel. True when it was sent. */
    suspend fun sendToPhone(): Boolean {
        val file = File(context.cacheDir, LOG_FOR_PHONE_FILE)
        if (!EngineTestLog.writeForPhone(context, file)) return false
        val sent = companion.sendFileToPhone(file, HandoverSnapshot.TEST_LOG_CHANNEL_PATH)
        file.delete()
        return sent
    }

    private companion object {

        const val LOG_FOR_PHONE_FILE = "handover/engine_log_for_phone.txt"
    }
}
