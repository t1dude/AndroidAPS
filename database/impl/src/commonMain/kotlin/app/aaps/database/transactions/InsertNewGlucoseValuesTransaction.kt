package app.aaps.database.transactions

import app.aaps.database.entities.GlucoseValue

/**
 * Inserts the readings the database does not have yet. A sensor sends its last hours again with times a few seconds
 * off, and the phone and the watch give the same reading slightly different times. So a reading closer than
 * [SAME_READING_MS] to a stored one is the same reading and is left out, also when the user deleted the stored one.
 *
 * The check and the insert are one transaction: two devices or sources that bring the same reading at the same
 * moment can not both store it.
 */
class InsertNewGlucoseValuesTransaction(
    private val glucoseValues: List<GlucoseValue>
) : Transaction<List<GlucoseValue>>() {

    /** Returns the readings that were new. */
    override suspend fun run(): List<GlucoseValue> =
        glucoseValues.filter { reading ->
            val known = database.glucoseValueDao.findAnyBetween(reading.timestamp - SAME_READING_MS, reading.timestamp + SAME_READING_MS)
            if (known == null) database.glucoseValueDao.insertNewEntry(reading)
            known == null
        }

    companion object {

        const val SAME_READING_MS = 60_000L
    }
}
