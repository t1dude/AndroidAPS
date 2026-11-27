package app.aaps.wear.engine.loan

import android.content.Context
import app.aaps.core.data.model.HasIDs
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.handover.LoanRecord
import app.aaps.core.interfaces.handover.LoanRecordBatch
import app.aaps.core.interfaces.handover.LoanWatchStatus
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * AAPS on watch: what the watch made or changed since the last batch the phone acked, the way NSClient finds what
 * to upload. Each table is walked by id from a cursor. A row of the snapshot (id up to the highest the snapshot
 * had, see [LoanSnapshotIds]) that the watch changed comes up as its history copy, with the current row: that is
 * a [LoanRecord.original] for the phone.
 *
 * A batch holds everything from the acked cursors on, so a batch that got lost is simply in the next one. The
 * phone stores each record once.
 */
@SingleIn(AppScope::class)
@Inject
class LoanRecordCollector(
    private val context: Context,
    private val persistenceLayer: PersistenceLayer
) {

    private val json = Json { ignoreUnknownKeys = true }
    private val state by lazy { context.getSharedPreferences(STATE_FILE, Context.MODE_PRIVATE) }

    /** The cursors of each batch sent and not acked yet, by sequence. */
    private val pending = HashMap<Long, Map<String, Long>>()

    /** Starts the collection of loan [epoch] from the snapshot's highest ids. */
    fun startLoan(epoch: Long) {
        state.edit()
            .putLong(KEY_EPOCH, epoch)
            .putLong(KEY_SEQUENCE, 0L)
            .putString(KEY_ACKED, json.encodeToString(MAP, LoanSnapshotIds.read(context)))
            .commit()
        pending.clear()
    }

    /** The next batch. [status] goes with it. Empty records still make a batch: it carries the status. */
    suspend fun next(status: LoanWatchStatus?): LoanRecordBatch {
        val epoch = state.getLong(KEY_EPOCH, 0L)
        val acked = acked()
        val maxIds = LoanSnapshotIds.read(context)
        val cursors = acked.toMutableMap()
        val batch = LoanRecordBatch(
            epoch = epoch,
            sequence = state.getLong(KEY_SEQUENCE, 0L) + 1,
            createdAt = System.currentTimeMillis(),
            status = status,
            boluses = walk("boluses", cursors, maxIds) { persistenceLayer.getNextSyncElementBolus(it) },
            carbs = walk("carbs", cursors, maxIds) { persistenceLayer.getNextSyncElementCarbs(it) },
            temporaryBasals = walk("temporaryBasals", cursors, maxIds) { persistenceLayer.getNextSyncElementTemporaryBasal(it) },
            extendedBoluses = walk("extendedBoluses", cursors, maxIds) { persistenceLayer.getNextSyncElementExtendedBolus(it) },
            temporaryTargets = walk("temporaryTargets", cursors, maxIds) { persistenceLayer.getNextSyncElementTemporaryTarget(it) },
            profileSwitches = walk("profileSwitches", cursors, maxIds) { persistenceLayer.getNextSyncElementProfileSwitch(it) },
            effectiveProfileSwitches = walk("effectiveProfileSwitches", cursors, maxIds) { persistenceLayer.getNextSyncElementEffectiveProfileSwitch(it) },
            runningModes = walk("runningModes", cursors, maxIds) { persistenceLayer.getNextSyncElementRunningMode(it) },
            therapyEvents = walk("therapyEvents", cursors, maxIds) { persistenceLayer.getNextSyncElementTherapyEvent(it) },
            glucoseValues = walk("glucoseValues", cursors, maxIds) { persistenceLayer.getNextSyncElementGlucoseValue(it) },
            bolusCalculatorResults = walk("bolusCalculatorResults", cursors, maxIds) { persistenceLayer.getNextSyncElementBolusCalculatorResult(it) }
        )
        state.edit().putLong(KEY_SEQUENCE, batch.sequence).commit()
        pending[batch.sequence] = cursors
        return batch
    }

    /** The phone stored the batches up to [sequence]: the next batch starts after them. */
    fun acked(sequence: Long) {
        val cursors = pending[sequence] ?: return
        state.edit().putString(KEY_ACKED, json.encodeToString(MAP, cursors)).commit()
        pending.keys.removeAll { it <= sequence }
    }

    private fun acked(): Map<String, Long> =
        state.getString(KEY_ACKED, null)?.let { runCatching { json.decodeFromString(MAP, it) }.getOrNull() } ?: LoanSnapshotIds.read(context)

    private suspend fun <T : HasIDs> walk(
        table: String,
        cursors: MutableMap<String, Long>,
        maxIds: Map<String, Long>,
        next: suspend (Long) -> Pair<T, T>?
    ): List<LoanRecord<T>> {
        val maxId = maxIds[table] ?: 0L
        var cursor = cursors[table] ?: maxId
        // The newest version of each row once: a row changed twice comes up twice
        val records = LinkedHashMap<Long, LoanRecord<T>>()
        var count = 0
        while (count < MAX_PER_TABLE) {
            val (current, element) = next(cursor) ?: break
            cursor = element.id
            records[current.id] = LoanRecord(current.id, original = current.id <= maxId, record = current)
            count++
        }
        cursors[table] = cursor
        return records.values.toList()
    }

    companion object {

        private const val STATE_FILE = "aaps_loan_records"
        private const val KEY_EPOCH = "epoch"
        private const val KEY_SEQUENCE = "sequence"
        private const val KEY_ACKED = "acked"

        /** Rows per table in one batch; the rest go in the next. */
        private const val MAX_PER_TABLE = 500
        private val MAP = MapSerializer(String.serializer(), Long.serializer())
    }
}
