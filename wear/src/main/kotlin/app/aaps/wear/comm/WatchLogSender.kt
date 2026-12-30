package app.aaps.wear.comm

import app.aaps.core.interfaces.maintenance.WatchLogs
import ch.qos.logback.classic.LoggerContext
import java.io.File
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.slf4j.LoggerFactory

/** The watch's side of [WatchLogs]: its newest log files as one zip. */
object WatchLogSender {

    private const val MAX_FILES = 10

    /** The folder of `logback.xml`. */
    fun logDirectory(): File? =
        (LoggerFactory.getILoggerFactory() as? LoggerContext)?.getProperty("EXT_FILES_DIR")?.let { File(it) }

    /** The number of files the phone asks for with [path], null when it is not a request for logs. */
    fun requestedFiles(path: String): Int? =
        if (path.startsWith("${WatchLogs.CHANNEL_PATH}/")) path.substringAfterLast('/').toIntOrNull()?.coerceIn(1, MAX_FILES) else null

    /** The file in use, then the older ones from new to old: [amount] files, and all that were written to after [since]. */
    fun newestLogs(directory: File, amount: Int, since: Long): List<File> =
        directory.listFiles { file -> file.name.startsWith("AndroidAPS") && (file.name.endsWith(".log") || file.name.endsWith(".zip")) }
            .orEmpty()
            .sortedWith(compareByDescending<File> { it.name.endsWith(".log") }.thenByDescending { it.name })
            .filterIndexed { index, file -> index < amount || file.lastModified() >= since }

    fun write(files: List<File>, out: OutputStream) = ZipOutputStream(out.buffered()).use { zip ->
        files.forEach { file ->
            zip.putNextEntry(ZipEntry(file.name))
            file.inputStream().use { it.copyTo(zip) }
            zip.closeEntry()
        }
    }
}
