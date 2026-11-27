package app.aaps.core.interfaces.handover

/**
 * Where a device keeps its loan state. Not the settings: their store saves in the background, and the loan
 * state must be on the disk before the device acts on it (a pump command, a message to the other device).
 */
interface LoanStateStore {

    sealed class Read {

        /** Never written: this device never took part in a loan. */
        data object Missing : Read()

        /** Written, but it can not be read. The device must not command the pump. */
        data object Unreadable : Read()
        data class Text(val text: String) : Read()
    }

    fun read(name: String): Read

    /** Writes [text] as [name]. Returns when it is on the disk: true, or false when it could not be written. */
    fun write(name: String, text: String): Boolean
}
