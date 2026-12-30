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

        val files = WatchLogSender.newestLogs(folder, 2, since = Long.MAX_VALUE)
        assertThat(files.map { it.name }).containsExactly("AndroidAPS.log", "AndroidAPS._2026-12-28_10-00-00_.0.zip").inOrder()

        val out = ByteArrayOutputStream()
        WatchLogSender.write(files, out)
        val sent = ZipInputStream(out.toByteArray().inputStream()).use { zip ->
            generateSequence { zip.nextEntry }.associate { it.name to zip.readBytes().decodeToString() }
        }
        assertThat(sent).containsExactlyEntriesIn(files.associate { it.name to it.readText() })
    }

    @Test
    fun `all files of the last day go to the phone, also above the amount`() {
        listOf("AndroidAPS.log" to 9_000L, "AndroidAPS._2026-12-29_.1.zip" to 7_000L, "AndroidAPS._2026-12-29_.0.zip" to 5_000L, "AndroidAPS._2026-12-28_.0.zip" to 1_000L)
            .forEach { (name, at) -> File(folder, name).apply { writeText("x") }.setLastModified(at) }

        assertThat(WatchLogSender.newestLogs(folder, 1, since = 5_000L).map { it.name })
            .containsExactly("AndroidAPS.log", "AndroidAPS._2026-12-29_.1.zip", "AndroidAPS._2026-12-29_.0.zip").inOrder()
    }

    @Test
    fun `a folder that is not there gives no files`() {
        assertThat(WatchLogSender.newestLogs(File(folder, "none"), 2, since = 0)).isEmpty()
    }
}
