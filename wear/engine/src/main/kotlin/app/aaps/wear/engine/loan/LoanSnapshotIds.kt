package app.aaps.wear.engine.loan

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import java.io.File

/**
 * The highest id of each table in the grant's database. The snapshot keeps the phone's ids, so a row up to it is
 * a row the phone has too; a row above it the watch made. Read from the database file before the engine opens it.
 */
object LoanSnapshotIds {

    /** The tables whose records go back to the phone, by their table name in the database. */
    val TABLES = listOf(
        "boluses", "carbs", "temporaryBasals", "extendedBoluses", "temporaryTargets", "profileSwitches", "effectiveProfileSwitches",
        "runningModes", "therapyEvents", "glucoseValues", "bolusCalculatorResults"
    )

    private const val STATE_FILE = "aaps_loan_snapshot_ids"
    private const val TAG = "AAPS-Engine"

    /** Reads the ids from [database] and keeps them. False when the database could not be read. */
    fun store(context: Context, database: File): Boolean = try {
        val ids = SQLiteDatabase.openDatabase(database.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            TABLES.associateWith { table ->
                db.rawQuery("SELECT MAX(id) FROM $table", null).use { cursor -> if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else 0L }
            }
        }
        context.getSharedPreferences(STATE_FILE, Context.MODE_PRIVATE).edit().clear().apply {
            ids.forEach { (table, id) -> putLong(table, id) }
        }.commit()
    } catch (e: Exception) {
        Log.e(TAG, "AAPS on watch: the highest ids of the grant's database could not be read", e)
        false
    }

    fun read(context: Context): Map<String, Long> {
        val prefs = context.getSharedPreferences(STATE_FILE, Context.MODE_PRIVATE)
        return TABLES.associateWith { prefs.getLong(it, 0L) }
    }
}
