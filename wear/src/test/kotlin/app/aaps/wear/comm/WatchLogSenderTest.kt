package app.aaps.wear.comm

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream

class WatchLogSenderTest {

    @TempDir lateinit var folder: File

    @Test
    fun `only a request for logs is answered, with a limit`() {
        assertThat(WatchLogSender.requestedFiles("/aaps_logs/2")).isEqualTo(2)
        assertThat(WatchLogSender.requestedFiles("/aaps_logs/500")).isEqualTo(10)
        assertThat(WatchLogSender.requestedFiles("/aaps_logs/x")).isNull()
        assertThat(WatchLogSender.requestedFiles("/other/2")).isNull()
    }

    @Test
    fun `the file in use and the newest old ones go to the phone`() {
        listOf("AndroidAPS.log", "AndroidAPS._2026-12-27_10-00-00_.0.zip", "AndroidAPS._2026-12-28_10-00-00_.0.zip", "other.txt")
            .forEach { File(folder, it).writeText("text of $it") }

        val files = WatchLogSender.newestLogs(folder, 2)
        assertThat(files.map { it.name }).containsExactly("AndroidAPS.log", "AndroidAPS._2026-12-28_10-00-00_.0.zip").inOrder()

        val out = ByteArrayOutputStream()
        WatchLogSender.write(files, out)
        val sent = ZipInputStream(out.toByteArray().inputStream()).use { zip ->
            generateSequence { zip.nextEntry }.associate { it.name to zip.readBytes().decodeToString() }
        }
        assertThat(sent).containsExactlyEntriesIn(files.associate { it.name to it.readText() })
    }

    @Test
    fun `a folder that is not there gives no files`() {
        assertThat(WatchLogSender.newestLogs(File(folder, "none"), 2)).isEmpty()
    }
}
