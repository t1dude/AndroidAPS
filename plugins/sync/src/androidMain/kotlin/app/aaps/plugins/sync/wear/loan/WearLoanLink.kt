package app.aaps.plugins.sync.wear.loan

import android.content.Context
import android.net.Uri
import app.aaps.core.interfaces.handover.LoanLink
import app.aaps.core.interfaces.handover.LoanSlot
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import com.google.android.gms.wearable.Asset
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

/**
 * [LoanLink] over the data items of the Wear Data Layer. Google Play services keeps a data item until the other
 * device has it, over Bluetooth or, out of its reach, over the network. A new text in a slot replaces the one before,
 * also when that one was never delivered.
 *
 * Used by the phone and by the watch: [me] says which of them this is.
 */
class WearLoanLink(
    private val context: Context,
    private val me: LoanSlot.Sender,
    private val aapsLogger: AAPSLogger
) : LoanLink {

    private val dataClient: DataClient by lazy { Wearable.getDataClient(context) }

    override val received: Flow<LoanLink.Item> = callbackFlow {
        val listener = DataClient.OnDataChangedListener { events ->
            // The events are gone after this call, so the items are frozen
            events.filter { it.type == DataEvent.TYPE_CHANGED }.forEach { trySend(it.dataItem.freeze()) }
        }
        dataClient.addListener(listener).await()
        launch {
            for (attempt in 1..READ_ATTEMPTS) {
                try {
                    val waiting = dataClient.dataItems.await()
                    try {
                        waiting.map { it.freeze() }.forEach { trySend(it) }
                    } finally {
                        waiting.release()
                    }
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    aapsLogger.error(LTag.WEAR, "Loan link: the waiting items could not be read, attempt $attempt", e)
                    delay(READ_RETRY_MS)
                }
            }
        }
        awaitClose { dataClient.removeListener(listener) }
    }
        .retryWhen { cause, attempt ->
            // A device without the Wear Data Layer (no Google Play services) can not listen: that must not stop the app
            aapsLogger.warn(LTag.WEAR, "Loan link: can not listen, attempt ${attempt + 1}: ${cause.message}")
            delay((LISTEN_RETRY_MS shl attempt.toInt().coerceAtMost(LISTEN_RETRY_DOUBLINGS)))
            true
        }
        .buffer(Channel.UNLIMITED)
        .mapNotNull { read(it) }
        .flowOn(Dispatchers.IO)

    /** The id of the last text read from each slot: a text that comes as an event and as a waiting item is given once. */
    private val lastRead = HashMap<String, String>()

    private suspend fun read(item: DataItem): LoanLink.Item? {
        val slot = LoanSlot.entries.firstOrNull { it.path == item.uri.path } ?: return null
        if (slot.sender == me) return null
        for (attempt in 1..READ_ATTEMPTS) {
            try {
                val map = DataMapItem.fromDataItem(item).dataMap
                val id = map.getString(KEY_ID) ?: return null
                val from = item.uri.toString()
                if (lastRead[from] == id) return null
                val bytes = map.getByteArray(KEY_TEXT) ?: map.getAsset(KEY_ASSET)?.let { asset ->
                    dataClient.getFdForAsset(asset).await().inputStream.use { it.readBytes() }
                } ?: return null
                val text = GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes().decodeToString() }
                lastRead[from] = id
                aapsLogger.debug(LTag.WEAR, "Loan link: $slot received, ${bytes.size} bytes")
                return LoanLink.Item(slot, text)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                aapsLogger.error(LTag.WEAR, "Loan link: $slot could not be read, attempt $attempt", e)
                delay(READ_RETRY_MS)
            }
        }
        return null
    }

    override suspend fun put(slot: LoanSlot, text: String): Boolean = withContext(Dispatchers.IO) {
        require(slot.sender == me) { "$me does not fill $slot" }
        try {
            val bytes = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(text.encodeToByteArray()) } }.toByteArray()
            val request = PutDataMapRequest.create(slot.path).apply {
                // An item with the same content as before is not sent
                dataMap.putString(KEY_ID, UUID.randomUUID().toString())
                if (bytes.size <= MAX_INLINE_BYTES) dataMap.putByteArray(KEY_TEXT, bytes) else dataMap.putAsset(KEY_ASSET, Asset.createFromBytes(bytes))
            }.asPutDataRequest().setUrgent()
            dataClient.putDataItem(request).await()
            aapsLogger.debug(LTag.WEAR, "Loan link: $slot stored for sending, ${bytes.size} bytes")
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            aapsLogger.error(LTag.WEAR, "Loan link: $slot could not be stored for sending", e)
            false
        }
    }

    override suspend fun clear(slot: LoanSlot) {
        try {
            dataClient.deleteDataItems(Uri.Builder().scheme("wear").path(slot.path).build()).await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            aapsLogger.error(LTag.WEAR, "Loan link: $slot could not be emptied", e)
        }
    }

    private val LoanSlot.path: String get() = "$PATH_PREFIX/${name.lowercase()}"

    companion object {

        /** Also in the manifests of the phone and the watch app, so an item starts the app when it does not run. */
        const val PATH_PREFIX = "/aaps_loan"

        private const val KEY_ID = "id"
        private const val KEY_TEXT = "text"
        private const val KEY_ASSET = "asset"

        /** A data item may hold 100 KB. More goes as an asset, which takes a moment longer. */
        private const val MAX_INLINE_BYTES = 50_000
        private const val READ_ATTEMPTS = 5
        private const val READ_RETRY_MS = 2_000L

        /** Half a minute at first, up to about an hour. */
        private const val LISTEN_RETRY_MS = 30_000L
        private const val LISTEN_RETRY_DOUBLINGS = 7
    }
}
