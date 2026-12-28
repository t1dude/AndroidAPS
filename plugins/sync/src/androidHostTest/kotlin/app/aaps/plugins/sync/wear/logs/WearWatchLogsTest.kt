package app.aaps.plugins.sync.wear.logs

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class WearWatchLogsTest {

    @TempDir lateinit var folder: File

    private fun zip(): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use {
            it.putNextEntry(ZipEntry("AndroidAPS.log"))
            it.write(ByteArray(20_000) { i -> (i * 31).toByte() })
        }
    }.toByteArray()

    @Test
    fun `complete logs take the place of the ones before`() {
        val target = File(folder, "WatchLogs.zip").apply { writeText("old") }

        assertThat(WearWatchLogs.receive(zip().inputStream(), target)).isTrue()

        assertThat(target.readBytes()).isEqualTo(zip())
        assertThat(folder.list()).asList().containsExactly("WatchLogs.zip")
    }

    @Test
    fun `logs that were cut off leave the ones before`() {
        val target = File(folder, "WatchLogs.zip").apply { writeText("old") }

        assertThat(WearWatchLogs.receive(zip().copyOf(500).inputStream(), target)).isFalse()
        assertThat(WearWatchLogs.receive(ByteArray(0).inputStream(), target)).isFalse()

        assertThat(target.readText()).isEqualTo("old")
        assertThat(folder.list()).asList().containsExactly("WatchLogs.zip")
    }
}
