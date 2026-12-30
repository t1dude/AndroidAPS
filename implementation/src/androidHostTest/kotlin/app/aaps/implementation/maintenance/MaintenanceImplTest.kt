package app.aaps.implementation.maintenance

import app.aaps.core.interfaces.logging.LoggerUtils
import app.aaps.core.interfaces.maintenance.FileListProvider
import app.aaps.core.interfaces.maintenance.WatchLogs
import app.aaps.core.interfaces.sync.NsClient
import app.aaps.implementation.maintenance.cloud.CloudStorageManager
import app.aaps.shared.tests.TestBaseWithProfile
import com.google.common.truth.Truth.assertThat
import java.io.File
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mock
import org.mockito.kotlin.whenever

class MaintenanceImplTest : TestBaseWithProfile() {

    @Mock lateinit var nsClient: NsClient
    @Mock lateinit var loggerUtils: LoggerUtils
    @Mock lateinit var fileListProvider: FileListProvider
    @Mock lateinit var cloudStorageManager: CloudStorageManager

    @Mock lateinit var watchLogs: WatchLogs
    @TempDir lateinit var folder: File

    private lateinit var sut: MaintenanceImpl

    @BeforeEach
    fun mock() {
        sut = MaintenanceImpl(context, rh, preferences, nsClient, aapsLogger, config, dateUtil, fileListProvider, loggerUtils, cloudStorageManager, watchLogs)
        whenever(loggerUtils.suffix).thenReturn(".log.zip")
        whenever(loggerUtils.logDirectory).thenReturn("src/androidHostTest/assets/logger")
    }

    @Test fun logFilesTest() {
        var logs = sut.getLogFiles(2)
        assertThat(logs.map { it.name }).containsExactly(
            "AndroidAPS.log",
            "AndroidAPS.2018-01-03_01-01-00.1.zip",
        ).inOrder()
        logs = sut.getLogFiles(10)
        assertThat(logs).hasSize(4)
    }

    @Test fun `all logs of the last 24 hours are sent, also above the number the user set`() {
        whenever(loggerUtils.logDirectory).thenReturn(folder.path)
        val hour = 60 * 60 * 1000L
        listOf("AndroidAPS.log" to 0L, "AndroidAPS.2.zip" to 5L, "AndroidAPS.1.zip" to 23L, "AndroidAPS.0.zip" to 25L)
            .forEach { (name, hours) -> File(folder, name).apply { writeText("x") }.setLastModified(dateUtil.now() - hours * hour) }

        assertThat(sut.logsToSend(1).map { it.name }).containsExactly("AndroidAPS.log", "AndroidAPS.2.zip", "AndroidAPS.1.zip")
        assertThat(sut.logsToSend(4)).hasSize(4)
    }

    @Test fun `the logs of the watch are not counted as the phone's, and go when logs are deleted`() {
        whenever(loggerUtils.logDirectory).thenReturn(folder.path)
        File(folder, "AndroidAPS.log").writeText("phone")
        val watch = File(folder, "WatchLogs.zip").apply { writeText("watch") }

        assertThat(sut.getLogFiles(10).map { it.name }).containsExactly("AndroidAPS.log")

        sut.deleteLogs(5)
        assertThat(watch.exists()).isFalse()
        assertThat(File(folder, "AndroidAPS.log").exists()).isTrue()
    }

    @Test fun `the mail says when the logs of the watch are missing or old`() {
        whenever(loggerUtils.logDirectory).thenReturn(folder.path)
        assertThat(sut.watchLogText(WatchLogs.Result.NO_WATCH)).isEqualTo("none (no watch in reach)")

        File(folder, "WatchLogs.zip").writeText("watch")
        assertThat(sut.watchLogText(WatchLogs.Result.FAILED)).startsWith("older logs of ")
        assertThat(sut.watchLogText(WatchLogs.Result.RECEIVED)).isEqualTo("included")
    }
}
