package app.aaps.core.interfaces.handover

import app.aaps.core.data.model.BCR
import app.aaps.core.data.model.BS
import app.aaps.core.data.model.CA
import app.aaps.core.data.model.EB
import app.aaps.core.data.model.EPS
import app.aaps.core.data.model.GV
import app.aaps.core.data.model.PS
import app.aaps.core.data.model.RM
import app.aaps.core.data.model.TB
import app.aaps.core.data.model.TE
import app.aaps.core.data.model.TT
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The large parts of a loan, as text for a [LoanSlot]:
 *
 * - [LoanGrant], phone to watch: all the watch needs to run the pump and the loop.
 * - [LoanRecordBatch], watch to phone: what the watch did since the last batch the phone stored.
 * - [LoanHandBack], watch to phone: the pump session, and the records the phone did not store yet.
 */
object LoanData {

    /** How long a grant is good for. The watch refuses an older one. */
    const val GRANT_LIFETIME_MS = 60_000L

    /** The clocks of phone and watch may differ by this much at the start. */
    const val MAX_CLOCK_OFFSET_MS = 60_000L

    /**
     * How much history goes with the grant: 7 full days and the day before, which is what Dynamic ISF needs to
     * calculate its daily doses.
     */
    const val HISTORY_DAYS = 9

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun encode(grant: LoanGrant): String = json.encodeToString(LoanGrant.serializer(), grant)
    fun decodeGrant(text: String): LoanGrant? = runCatching { json.decodeFromString(LoanGrant.serializer(), text) }.getOrNull()
    fun encode(batch: LoanRecordBatch): String = json.encodeToString(LoanRecordBatch.serializer(), batch)
    fun decodeBatch(text: String): LoanRecordBatch? = runCatching { json.decodeFromString(LoanRecordBatch.serializer(), text) }.getOrNull()
    fun encode(handBack: LoanHandBack): String = json.encodeToString(LoanHandBack.serializer(), handBack)
    fun decodeHandBack(text: String): LoanHandBack? = runCatching { json.decodeFromString(LoanHandBack.serializer(), text) }.getOrNull()
}

/**
 * The grant: the phone lends its pump for loan [epoch]. It holds the keys of the pump, so it is never logged
 * ([toString] leaves them out), and the phone removes it from the link as soon as the watch answered.
 */
@Serializable
data class LoanGrant(
    val epoch: Long,
    val requestId: String,
    val expiresAt: Long,
    val phoneTime: Long,
    val timeZone: String,
    val driver: PumpHandover.Driver,
    /** The pump session, in the driver's own text form (see [PumpHandover.release]). */
    val session: String,
    /** The phone's settings, only those a settings export has. */
    val settings: Map<String, String>,
    val engineeringMode: Boolean,
    val pumpIdentity: PumpIdentity?,
    /** The running scene as the phone stored it, empty when none runs. */
    val activeScene: String,
    /** The history of the last [LoanData.HISTORY_DAYS] days, with the phone's ids. */
    val history: LoanRecordBatch
) {

    /** The pump the phone takes records from: the watch must write its records for the same pump. */
    @Serializable
    data class PumpIdentity(val type: String, val serial: String, val since: Long)

    override fun toString(): String = "LoanGrant(epoch=$epoch, driver=$driver, settings=${settings.size}, history=${history.size})"
}

/**
 * One record, with its id on the watch. [original] is true for a record the grant brought: the phone has a row
 * with the same id (the watch keeps the phone's ids). Otherwise the watch made it, and the phone keeps which of
 * its rows it became.
 */
@Serializable
data class LoanRecord<T>(val watchId: Long, val original: Boolean, val record: T)

/**
 * The records the watch made or changed since the last batch the phone acked, and how the watch is doing.
 * [sequence] grows with each batch; the phone acks the highest it stored.
 */
@Serializable
data class LoanRecordBatch(
    val epoch: Long,
    val sequence: Long,
    val createdAt: Long,
    val status: LoanWatchStatus? = null,
    /** The running scene as the watch stored it, empty when none runs. Null: the sender does not say. */
    val activeScene: String? = null,
    val boluses: List<LoanRecord<BS>> = emptyList(),
    val carbs: List<LoanRecord<CA>> = emptyList(),
    val temporaryBasals: List<LoanRecord<TB>> = emptyList(),
    val extendedBoluses: List<LoanRecord<EB>> = emptyList(),
    val temporaryTargets: List<LoanRecord<TT>> = emptyList(),
    val profileSwitches: List<LoanRecord<PS>> = emptyList(),
    val effectiveProfileSwitches: List<LoanRecord<EPS>> = emptyList(),
    val runningModes: List<LoanRecord<RM>> = emptyList(),
    val therapyEvents: List<LoanRecord<TE>> = emptyList(),
    val glucoseValues: List<LoanRecord<GV>> = emptyList(),
    val bolusCalculatorResults: List<LoanRecord<BCR>> = emptyList(),
    /** True when a table had more records than fit in this batch. They come in the next one. */
    val more: Boolean = false
) {

    val isEmpty: Boolean
        get() = boluses.isEmpty() && carbs.isEmpty() && temporaryBasals.isEmpty() && extendedBoluses.isEmpty() && temporaryTargets.isEmpty() &&
            profileSwitches.isEmpty() && effectiveProfileSwitches.isEmpty() && runningModes.isEmpty() && therapyEvents.isEmpty() &&
            glucoseValues.isEmpty() && bolusCalculatorResults.isEmpty()

    val size: Int
        get() = boluses.size + carbs.size + temporaryBasals.size + extendedBoluses.size + temporaryTargets.size + profileSwitches.size +
            effectiveProfileSwitches.size + runningModes.size + therapyEvents.size + glucoseValues.size + bolusCalculatorResults.size
}

/** How the watch is doing, for the phone's overview during a loan. Null values are not known. */
@Serializable
data class LoanWatchStatus(
    val at: Long,
    val startedAt: Long,
    val lastLoopAt: Long? = null,
    /** True when the last loop ran to the end (with or without a change on the pump). */
    val lastLoopOk: Boolean? = null,
    val loops: Int = 0,
    val readings: Int = 0,
    val iob: Double? = null,
    val cob: Double? = null,
    val glucose: Double? = null,
    val glucoseAt: Long? = null,
    val reservoir: Double? = null,
    val pumpLastContact: Long? = null,
    val battery: Int? = null,
    val tempBasalRate: Double? = null,
    val tempBasalEnd: Long? = null,
    /** Set when the watch stopped holding the pump. */
    val stopReason: LoanStopReason? = null
)

/** The hand back: the pump session, and the records the phone has not acked yet. */
@Serializable
data class LoanHandBack(val epoch: Long, val session: String, val records: LoanRecordBatch) {

    override fun toString(): String = "LoanHandBack(epoch=$epoch, records=${records.size})"
}
