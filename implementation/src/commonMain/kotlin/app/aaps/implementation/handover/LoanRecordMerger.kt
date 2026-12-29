package app.aaps.implementation.handover

import app.aaps.core.data.model.ActiveSceneState
import app.aaps.core.data.model.BCR
import app.aaps.core.data.model.BS
import app.aaps.core.data.model.CA
import app.aaps.core.data.model.EPS
import app.aaps.core.data.model.HasIDs
import app.aaps.core.data.model.PS
import app.aaps.core.data.model.RM
import app.aaps.core.data.model.TE
import app.aaps.core.data.model.TT
import app.aaps.core.data.ue.Action
import app.aaps.core.data.ue.Sources
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.handover.LoanRecord
import app.aaps.core.interfaces.handover.LoanRecordBatch
import app.aaps.core.interfaces.handover.LoanStateStore
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * AAPS on watch: stores the watch's records on the phone, one batch at a time, so nothing is stored twice.
 *
 * - Pump records (with a pump id: boluses, temp basals, extended boluses) go in as the phone's own pump driver
 *   would write them, keyed by the pump id. The same record from the pump history (Medtrum reads the patch
 *   history again) or from a second batch is the same row.
 * - A record the grant brought ([LoanRecord.original]) has the same id on both devices: the phone's row is
 *   changed (a temp target or profile switch the watch ended early).
 * - A record the watch made is stored as a new row; the phone keeps which row it became, by the watch's id,
 *   so a later change of it on the watch changes that row.
 * - Glucose readings go in only where the phone has none: it may have the same one from its own G7, a few seconds off.
 *
 * The watch counts the changes of its own row ([HasIDs.version]). A new row of the phone must start at 0, or the
 * database refuses it: a bolus is changed once on the watch, when the pump confirms it.
 *
 * Everything goes through the phone's normal transactions, so Nightscout gets the new rows from the phone.
 */
@SingleIn(AppScope::class)
@Inject
class LoanRecordMerger(
    private val persistenceLayer: PersistenceLayer,
    private val store: LoanStateStore,
    private val aapsLogger: AAPSLogger
) {

    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }

    /** The start of loan [epoch]: keeps which records of the phone the watch gets, by their highest id. */
    suspend fun startLoan(epoch: Long, history: LoanRecordBatch) = mutex.withLock {
        val map = mapOf(
            maxKey("tt") to (history.temporaryTargets.maxOfOrNull { it.watchId } ?: 0L),
            maxKey("ps") to (history.profileSwitches.maxOfOrNull { it.watchId } ?: 0L),
            maxKey("rm") to (history.runningModes.maxOfOrNull { it.watchId } ?: 0L),
            maxKey("te") to (history.therapyEvents.maxOfOrNull { it.watchId } ?: 0L)
        )
        store.write(mapName(epoch), json.encodeToString(MAP_SERIALIZER, map))
        Unit
    }

    /**
     * [records] of a scene that ran on the watch in loan [epoch], with the phone's ids in place of the watch's.
     * A record the phone does not have is left out.
     */
    suspend fun phoneRecords(epoch: Long, records: ActiveSceneState.ScopedRecords): ActiveSceneState.ScopedRecords = mutex.withLock {
        val map = loadMap(mapName(epoch))
        fun phoneId(type: String, watchId: Long?): Long? =
            watchId?.let { id -> map[key(type, id)] ?: id.takeIf { it <= (map[maxKey(type)] ?: 0L) } }
        records.copy(ttId = phoneId("tt", records.ttId), psId = phoneId("ps", records.psId), rmId = phoneId("rm", records.rmId), teId = phoneId("te", records.teId))
    }

    /**
     * Stores [batch], each record on its own, so one that can not be stored does not hold back the others. Returns false
     * when there was one: the watch then sends the batch again.
     */
    suspend fun merge(batch: LoanRecordBatch): Boolean = mutex.withLock {
        val name = mapName(batch.epoch)
        val map = loadMap(name).toMutableMap()
        var ok = true
        suspend fun <T> List<T>.storeEach(type: String, store: suspend (T) -> Unit) = forEach { record ->
            try {
                store(record)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                aapsLogger.error(LTag.DATABASE, "AAPS on watch: a record ($type) of batch ${batch.sequence} could not be stored", e)
                ok = false
            }
        }
        batch.boluses.storeEach("bolus") { bolus(it, map) }
        batch.carbs.storeEach("carbs") { carbs(it, map) }
        batch.temporaryBasals.storeEach("temp basal") { tb ->
            if (tb.record.ids.isPumpHistory()) persistenceLayer.syncPumpTemporaryBasal(tb.record.copy(id = 0, version = 0), tb.record.type)
        }
        batch.extendedBoluses.storeEach("extended bolus") { eb ->
            if (eb.record.ids.isPumpHistory()) persistenceLayer.syncPumpExtendedBolus(eb.record.copy(id = 0, version = 0))
        }
        batch.temporaryTargets.storeEach("temp target") { temporaryTarget(it, map) }
        batch.profileSwitches.storeEach("profile switch") { profileSwitch(it, map) }
        batch.effectiveProfileSwitches.storeEach("effective profile switch") { eps ->
            val id = targetId("eps", eps, map)
            persistenceLayer.insertOrUpdateEffectiveProfileSwitch(eps.record.copy(id = id, version = 0)).remember("eps", eps, map)
        }
        batch.runningModes.storeEach("running mode") { runningMode(it, map) }
        batch.therapyEvents.storeEach("therapy event") { therapyEvent(it, map) }
        batch.bolusCalculatorResults.storeEach("bolus calculator result") { bcr ->
            val id = targetId("bcr", bcr, map)
            persistenceLayer.insertOrUpdateBolusCalculatorResult(bcr.record.copy(id = id, version = 0)).remember("bcr", bcr, map)
        }
        val readings = batch.glucoseValues.filterNot { it.original }.map { it.record.copy(id = 0, version = 0) }
        if (readings.isNotEmpty()) listOf(readings).storeEach("glucose") { persistenceLayer.insertNewGlucoseValues(Sources.Wear, it) }
        // What was stored is remembered, also after a failure, so the batch sent again does not store it twice
        store.write(name, json.encodeToString(MAP_SERIALIZER, map))
        if (ok) aapsLogger.info(LTag.DATABASE, "AAPS on watch: batch ${batch.sequence} of loan ${batch.epoch} stored, ${batch.size} records")
        ok
    }

    private suspend fun bolus(record: LoanRecord<BS>, map: MutableMap<String, Long>) {
        if (record.record.ids.isPumpHistory()) {
            persistenceLayer.syncPumpBolus(record.record.copy(id = 0, version = 0), record.record.type)
            return
        }
        val id = targetId("bs", record, map)
        persistenceLayer.insertOrUpdateBolus(record.record.copy(id = id, version = 0), Action.BOLUS, Sources.Wear).remember("bs", record, map)
    }

    private suspend fun carbs(record: LoanRecord<CA>, map: MutableMap<String, Long>) {
        val id = targetId("ca", record, map)
        persistenceLayer.insertOrUpdateCarbs(record.record.copy(id = id, version = 0), Action.CARBS, Sources.Wear).remember("ca", record, map)
    }

    private suspend fun profileSwitch(record: LoanRecord<PS>, map: MutableMap<String, Long>) {
        val id = targetId("ps", record, map)
        persistenceLayer.insertOrUpdateProfileSwitch(record.record.copy(id = id, version = 0), Action.PROFILE_SWITCH, Sources.Wear, null, emptyList()).remember("ps", record, map)
    }

    private suspend fun runningMode(record: LoanRecord<RM>, map: MutableMap<String, Long>) {
        val id = targetId("rm", record, map)
        persistenceLayer.insertOrUpdateRunningMode(record.record.copy(id = id, version = 0), Action.LOOP_CHANGE, Sources.Wear, null, emptyList()).remember("rm", record, map)
    }

    private suspend fun therapyEvent(record: LoanRecord<TE>, map: MutableMap<String, Long>) {
        val id = targetId("te", record, map)
        persistenceLayer.insertOrUpdateTherapyEvent(record.record.copy(id = id, version = 0)).remember("te", record, map)
    }

    /**
     * A temp target has no update of its own on the phone. A new one goes in as a temp target set now does (it
     * ends the one running). One that is known already can only have ended early, or been deleted.
     */
    private suspend fun temporaryTarget(record: LoanRecord<TT>, map: MutableMap<String, Long>) {
        val tt = record.record
        val known = if (record.original) record.watchId else map[key("tt", record.watchId)]
        when {
            known == null && tt.isValid -> persistenceLayer.insertAndCancelCurrentTemporaryTarget(tt.copy(id = 0, version = 0), Action.TT, Sources.Wear, null, emptyList()).remember("tt", record, map)
            known == null               -> Unit
            !tt.isValid                 -> persistenceLayer.invalidateTemporaryTarget(known, Action.CANCEL_TT, Sources.Wear, null, emptyList())
            tt.hasEnd                   -> {
                val active = persistenceLayer.getTemporaryTargetActiveAt(tt.end - 1)
                if (active?.id == known && active.end > tt.end) persistenceLayer.cancelCurrentTemporaryTargetIfAny(tt.end, Action.CANCEL_TT, Sources.Wear, null, emptyList())
            }
        }
    }

    /** The phone's row for [record]: the same id for a record the grant brought, else the one it became, 0 for new. */
    private fun <T> targetId(type: String, record: LoanRecord<T>, map: Map<String, Long>): Long =
        if (record.original) record.watchId else map[key(type, record.watchId)] ?: 0L

    private fun <T, R> PersistenceLayer.TransactionResult<R>.remember(type: String, record: LoanRecord<T>, map: MutableMap<String, Long>) {
        if (record.original) return
        val phoneId = (inserted.firstOrNull() ?: updated.firstOrNull())?.let { idOf(it) } ?: return
        map[key(type, record.watchId)] = phoneId
    }

    private fun idOf(record: Any?): Long? = when (record) {
        is BS  -> record.id
        is CA  -> record.id
        is PS  -> record.id
        is RM  -> record.id
        is TE  -> record.id
        is TT  -> record.id
        is BCR -> record.id
        is EPS -> record.id
        else   -> null
    }

    private fun key(type: String, watchId: Long) = "$type:$watchId"

    private fun maxKey(type: String) = "max:$type"

    private fun mapName(epoch: Long) = "loan_merge_$epoch"

    private fun loadMap(name: String): Map<String, Long> = when (val read = store.read(name)) {
        is LoanStateStore.Read.Text -> runCatching { json.decodeFromString(MAP_SERIALIZER, read.text) }.getOrElse { emptyMap() }
        else                        -> emptyMap()
    }

    companion object {

        private val MAP_SERIALIZER = MapSerializer(String.serializer(), Long.serializer())
    }
}
