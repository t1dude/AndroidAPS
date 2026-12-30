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
 * to upload. Each table is walked by id from a cursor. A row of the grant's history (id up to the highest it had) that the watch changed comes up as its history copy, with the current row: that is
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

    /** Starts the collection of loan [epoch] after the [history] the grant brought, which keeps the phone's ids. */
    fun startLoan(epoch: Long, history: LoanRecordBatch) {
        val maxIds = json.encodeToString(MAP, maxIds(history))
        state.edit()
            .putLong(KEY_EPOCH, epoch)
            .putLong(KEY_SEQUENCE, 0L)
            .putString(KEY_ACKED, maxIds)
            .putString(KEY_MAX_IDS, maxIds)
            .commit()
        pending.clear()
    }

    /** The next batch. [status] goes with it. Empty records still make a batch: it carries the status. */
    suspend fun next(status: LoanWatchStatus?, activeScene: String): LoanRecordBatch {
        val epoch = state.getLong(KEY_EPOCH, 0L)
        val acked = readMap(KEY_ACKED)
        val maxIds = readMap(KEY_MAX_IDS)
        val cursors = acked.toMutableMap()
        val full = mutableSetOf<String>()
        val batch = LoanRecordBatch(
            epoch = epoch,
            sequence = state.getLong(KEY_SEQUENCE, 0L) + 1,
            createdAt = System.currentTimeMillis(),
            status = status,
            activeScene = activeScene,
            boluses = walk("boluses", cursors, maxIds, full) { persistenceLayer.getNextSyncElementBolus(it) },
            carbs = walk("carbs", cursors, maxIds, full) { persistenceLayer.getNextSyncElementCarbs(it) },
            temporaryBasals = walk("temporaryBasals", cursors, maxIds, full) { persistenceLayer.getNextSyncElementTemporaryBasal(it) },
            extendedBoluses = walk("extendedBoluses", cursors, maxIds, full) { persistenceLayer.getNextSyncElementExtendedBolus(it) },
            temporaryTargets = walk("temporaryTargets", cursors, maxIds, full) { persistenceLayer.getNextSyncElementTemporaryTarget(it) },
            profileSwitches = walk("profileSwitches", cursors, maxIds, full) { persistenceLayer.getNextSyncElementProfileSwitch(it) },
            effectiveProfileSwitches = walk("effectiveProfileSwitches", cursors, maxIds, full) { persistenceLayer.getNextSyncElementEffectiveProfileSwitch(it) },
            runningModes = walk("runningModes", cursors, maxIds, full) { persistenceLayer.getNextSyncElementRunningMode(it) },
            therapyEvents = walk("therapyEvents", cursors, maxIds, full) { persistenceLayer.getNextSyncElementTherapyEvent(it) },
            glucoseValues = walk("glucoseValues", cursors, maxIds, full) { persistenceLayer.getNextSyncElementGlucoseValue(it) },
            bolusCalculatorResults = walk("bolusCalculatorResults", cursors, maxIds, full) { persistenceLayer.getNextSyncElementBolusCalculatorResult(it) }
        ).let { it.copy(more = full.isNotEmpty()) }
        state.edit().putLong(KEY_SEQUENCE, batch.sequence).commit()
        synchronized(this) { pending[batch.sequence] = cursors }
        return batch
    }

    /** The phone stored the batches up to [sequence]: the next batch starts after them. True when that was the last one. */
    @Synchronized
    fun acked(sequence: Long): Boolean {
        val cursors = pending[sequence] ?: return false
        state.edit().putString(KEY_ACKED, json.encodeToString(MAP, cursors)).commit()
        pending.keys.removeAll { it <= sequence }
        return sequence == state.getLong(KEY_SEQUENCE, 0L)
    }

    private fun readMap(key: String): Map<String, Long> =
        state.getString(key, null)?.let { runCatching { json.decodeFromString(MAP, it) }.getOrNull() }.orEmpty()

    private fun maxIds(history: LoanRecordBatch): Map<String, Long> = mapOf(
        "boluses" to history.boluses, "carbs" to history.carbs, "temporaryBasals" to history.temporaryBasals, "extendedBoluses" to history.extendedBoluses,
        "temporaryTargets" to history.temporaryTargets, "profileSwitches" to history.profileSwitches,
        "effectiveProfileSwitches" to history.effectiveProfileSwitches, "runningModes" to history.runningModes, "therapyEvents" to history.therapyEvents,
        "glucoseValues" to history.glucoseValues, "bolusCalculatorResults" to history.bolusCalculatorResults
    ).mapValues { (_, records) -> records.maxOfOrNull { it.watchId } ?: 0L }

    private suspend fun <T : HasIDs> walk(
        table: String,
        cursors: MutableMap<String, Long>,
        maxIds: Map<String, Long>,
        full: MutableSet<String>,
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
        if (count == MAX_PER_TABLE) full += table
        cursors[table] = cursor
        return records.values.toList()
    }

    companion object {

        private const val STATE_FILE = "aaps_loan_records"
        private const val KEY_EPOCH = "epoch"
        private const val KEY_SEQUENCE = "sequence"
        private const val KEY_ACKED = "acked"
        private const val KEY_MAX_IDS = "max_ids"

        /** Rows per table in one batch; the rest go in the next. */
        private const val MAX_PER_TABLE = 500
        private val MAP = MapSerializer(String.serializer(), Long.serializer())
    }
}
