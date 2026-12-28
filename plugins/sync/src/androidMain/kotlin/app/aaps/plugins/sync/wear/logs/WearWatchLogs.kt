package app.aaps.plugins.sync.wear.logs

import android.content.Context
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.maintenance.WatchLogs
import app.aaps.plugins.sync.wear.wearintegration.DataLayerListenerServiceMobile
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [WatchLogs] over a channel of the Wear Data Layer. The phone opens it, the watch app writes its logs into it and
 * closes it. Unlike a data item, nothing of the logs stays behind in Google Play services.
 */
@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
@Inject
class WearWatchLogs(
    private val context: Context,
    private val aapsLogger: AAPSLogger
) : WatchLogs {

    private val oneAtATime = Mutex()

    override suspend fun fetch(target: String, amount: Int): WatchLogs.Result = withContext(Dispatchers.IO) {
        val node = watchInReach() ?: return@withContext WatchLogs.Result.NO_WATCH
        try {
            val channels = Wearable.getChannelClient(context)
            val channel = withTimeoutOrNull(OPEN_TIMEOUT_MS) { channels.openChannel(node, "${WatchLogs.CHANNEL_PATH}/$amount").await() }
                ?: return@withContext WatchLogs.Result.FAILED
            val complete = oneAtATime.withLock { receiveInTime(channels, channel, File(target)) }
            aapsLogger.info(LTag.WEAR, "Logs of the watch: complete=$complete, ${File(target).length()} bytes")
            if (complete) WatchLogs.Result.RECEIVED else WatchLogs.Result.FAILED
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            aapsLogger.error(LTag.WEAR, "The logs of the watch did not come", e)
            WatchLogs.Result.FAILED
        }
    }

    private suspend fun watchInReach(): String? = try {
        withTimeoutOrNull(OPEN_TIMEOUT_MS) {
            val nodes = Wearable.getCapabilityClient(context)
                .getCapability(DataLayerListenerServiceMobile.WEAR_CAPABILITY, CapabilityClient.FILTER_REACHABLE).await().nodes
            (nodes.firstOrNull { it.isNearby } ?: nodes.firstOrNull())?.id
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        aapsLogger.debug(LTag.WEAR, "No watch to ask for logs: ${e.message}")
        null
    }

    /** A read from the channel can not be cancelled, so `limit` closes the channel, when it takes too long or is cancelled: then the read ends. */
    private suspend fun receiveInTime(channels: ChannelClient, channel: ChannelClient.Channel, target: File): Boolean = coroutineScope {
        val received = AtomicLong()
        val limit = launch {
            try {
                delay(FIRST_BYTE_TIMEOUT_MS)
                if (received.get() > 0) delay(TOTAL_TIMEOUT_MS)
                aapsLogger.warn(LTag.WEAR, "The logs of the watch took too long, ${received.get()} bytes came")
            } finally {
                channels.close(channel)
            }
        }
        try {
            channels.getInputStream(channel).await().use { receive(it, target, received) }
        } finally {
            limit.cancel()
        }
    }

    companion object {

        private const val OPEN_TIMEOUT_MS = 10_000L

        /** A watch app without this feature never answers. */
        private const val FIRST_BYTE_TIMEOUT_MS = 20_000L
        private const val TOTAL_TIMEOUT_MS = 180_000L

        /** Stores [input] in [target]. False, and [target] stays as it was, when it is not a complete zip. */
        internal fun receive(input: InputStream, target: File, received: AtomicLong = AtomicLong()): Boolean {
            val part = File(target.path + ".part")
            try {
                part.outputStream().use { out ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        out.write(buffer, 0, count)
                        received.addAndGet(count.toLong())
                    }
                }
                val complete = try {
                    ZipFile(part).use { it.size() > 0 }
                } catch (_: IOException) {
                    false
                }
                return complete && part.renameTo(target)
            } finally {
                part.delete()
            }
        }
    }
}
