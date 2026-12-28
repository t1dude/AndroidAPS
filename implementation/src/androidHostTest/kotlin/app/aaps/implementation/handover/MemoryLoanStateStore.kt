package app.aaps.implementation.handover

import app.aaps.core.interfaces.handover.LoanStateStore
import java.util.concurrent.ConcurrentHashMap

/** A [LoanStateStore] in memory. Give the same one to a second object to test a restart of the app. */
internal class MemoryLoanStateStore : LoanStateStore {

    val texts = ConcurrentHashMap<String, String>()
    @Volatile var writable = true

    override fun read(name: String): LoanStateStore.Read = texts[name]?.let { LoanStateStore.Read.Text(it) } ?: LoanStateStore.Read.Missing

    override fun write(name: String, text: String): Boolean {
        if (writable) texts[name] = text
        return writable
    }
}
