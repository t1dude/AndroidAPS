package app.aaps.implementation.handover

import android.content.Context
import app.aaps.core.interfaces.handover.LoanStateStore
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import java.io.File
import java.io.FileOutputStream

/**
 * The loan state in a small file of the app's own (`files/handover/<name>.json`). A write goes to a new file,
 * is forced to the disk, and then replaces the old one, so a crash leaves either the old state or the new
 * one, never half of one.
 *
 * Also used by the watch app without a graph (see `WatchLoan`): the watch's state must be readable before its
 * engine is built.
 */
@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
@Inject
class FileLoanStateStore(private val context: Context) : LoanStateStore {

    /** Null only where the app has no files folder (a test without a real context): then nothing is kept. */
    private val dir: File? by lazy { runCatching { File(context.filesDir, DIRECTORY) }.getOrNull() }

    @Synchronized
    override fun read(name: String): LoanStateStore.Read {
        val dir = dir ?: return LoanStateStore.Read.Missing
        val file = File(dir, "$name.json")
        if (!file.exists()) return LoanStateStore.Read.Missing
        return try {
            val text = file.readText()
            if (text.isBlank()) LoanStateStore.Read.Unreadable else LoanStateStore.Read.Text(text)
        } catch (_: Exception) {
            LoanStateStore.Read.Unreadable
        }
    }

    @Synchronized
    override fun write(name: String, text: String): Boolean = try {
        val dir = dir ?: error("no files folder")
        dir.mkdirs()
        val target = File(dir, "$name.json")
        val temporary = File(dir, "$name.json.new")
        FileOutputStream(temporary).use { out ->
            out.write(text.toByteArray())
            out.flush()
            out.fd.sync()
        }
        temporary.renameTo(target)
    } catch (_: Exception) {
        false
    }

    companion object {

        const val DIRECTORY = "handover"
    }
}
