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
 * The files of a loan that are too big for a message. They go over a Wear channel: the receiver uses a file
 * only when the channel closed normally, so a half received file is never used.
 *
 * - The grant: the handover snapshot (see [HandoverSnapshot]) with the loan's keys in its manifest
 *   ([KEY_EPOCH], [KEY_REQUEST_ID], [KEY_EXPIRES_AT], [KEY_PHONE_TIME], [KEY_TIME_ZONE], [KEY_DRIVER]).
 * - A record batch ([LoanRecordBatch]), watch to phone, while the phone is in reach.
 * - The hand back ([LoanHandBack]), watch to phone, with the pump session and the records not acked yet.
 */
object LoanFiles {

    /** The grant goes on the snapshot's own channel ([HandoverSnapshot.CHANNEL_PATH]). */
    const val GRANT_CHANNEL_PATH = HandoverSnapshot.CHANNEL_PATH
    const val RECORDS_CHANNEL_PATH = "/aaps_loan_records"
    const val HAND_BACK_CHANNEL_PATH = "/aaps_loan_hand_back"

    const val KEY_EPOCH = "loan_epoch"
    const val KEY_REQUEST_ID = "loan_request_id"
    const val KEY_EXPIRES_AT = "loan_expires_at"
    const val KEY_PHONE_TIME = "loan_phone_time"
    const val KEY_TIME_ZONE = "loan_time_zone"
    const val KEY_DRIVER = "loan_driver"

    /** The highest id of each table in the snapshot: records of the watch up to it are the phone's own rows. */
    const val KEY_MAX_ID_PREFIX = "loan_max_id_"

    /** How long a grant is good for. The watch refuses an older one. */
    const val GRANT_LIFETIME_MS = 60_000L

    /** The clocks of phone and watch may differ by this much at the start. */
    const val MAX_CLOCK_OFFSET_MS = 60_000L

    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun encode(batch: LoanRecordBatch): String = json.encodeToString(LoanRecordBatch.serializer(), batch)
    fun decodeBatch(text: String): LoanRecordBatch? = runCatching { json.decodeFromString(LoanRecordBatch.serializer(), text) }.getOrNull()
    fun encode(handBack: LoanHandBack): String = json.encodeToString(LoanHandBack.serializer(), handBack)
    fun decodeHandBack(text: String): LoanHandBack? = runCatching { json.decodeFromString(LoanHandBack.serializer(), text) }.getOrNull()
}

/**
 * One record of the watch, with its id on the watch. [original] is true for a record the snapshot brought: the
 * phone has a row with the same id (the snapshot keeps the phone's ids). Otherwise the watch made it, and the
 * phone keeps which of its rows it became.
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
    val bolusCalculatorResults: List<LoanRecord<BCR>> = emptyList()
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
    val tempBasalEnd: Long? = null
)

/** The hand back: the pump session, and the records the phone has not acked yet. */
@Serializable
data class LoanHandBack(val epoch: Long, val session: String, val records: LoanRecordBatch)
