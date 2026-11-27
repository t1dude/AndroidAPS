package app.aaps.pump.medtrum.handover

import app.aaps.pump.medtrum.comm.enums.BasalType

/**
 * What travels with a patch session besides the driver's own values (AAPS on watch). Kept in the session as extra
 * entries, so it goes along both ways.
 *
 * - [basalStatus]: the basal the patch reported at the sender's last read, for the receiver's records. The phone
 *   and the watch cancel their temp basal before they release the patch, so no temp basal travels.
 */
data class HandoverExtras(val basalStatus: MedtrumBasalStatus? = null) {

    fun toValues(): Map<String, String> = buildMap {
        basalStatus?.let { put(BASAL_STATUS, it.encode()) }
    }

    companion object {

        const val PREFIX = "handover_"
        private const val BASAL_STATUS = PREFIX + "basal_status"

        /** An entry that can not be read is left out: a session from an older build has none at all. */
        fun from(values: Map<String, String>): HandoverExtras = HandoverExtras(basalStatus = values[BASAL_STATUS]?.let { MedtrumBasalStatus.decode(it) })
    }
}

/** The basal the patch reported in a status read, as `MedtrumPump.handleBasalStatusUpdate` takes it. */
data class MedtrumBasalStatus(val type: BasalType, val rate: Double, val sequence: Int, val patchId: Long, val startTime: Long, val readAt: Long) {

    fun encode(): String = listOf(type.name, rate, sequence, patchId, startTime, readAt).joinToString(",")

    companion object {

        fun decode(text: String): MedtrumBasalStatus? {
            val parts = text.split(',')
            if (parts.size != 6) return null
            return MedtrumBasalStatus(
                type = BasalType.entries.firstOrNull { it.name == parts[0] } ?: return null,
                rate = parts[1].toDoubleOrNull() ?: return null,
                sequence = parts[2].toIntOrNull() ?: return null,
                patchId = parts[3].toLongOrNull() ?: return null,
                startTime = parts[4].toLongOrNull() ?: return null,
                readAt = parts[5].toLongOrNull() ?: return null
            )
        }
    }
}
