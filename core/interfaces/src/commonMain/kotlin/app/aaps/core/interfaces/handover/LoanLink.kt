package app.aaps.core.interfaces.handover

import kotlinx.coroutines.flow.Flow

/**
 * The link of a loan between the phone and the watch that does not lose anything. Each [LoanSlot] holds one text,
 * the newest one. It is kept until the other device got it, also over a lost connection or a restart of either
 * device, so nobody has to send it again.
 *
 * What is only good at the moment it is sent (a phone command, a ping) does not go here, but as a plain message.
 */
interface LoanLink {

    /** What the other device put in its slots: first what is there already, then each new text. */
    val received: Flow<Item>

    /** Puts [text] in [slot], in place of what was there. False when it could not be stored for sending. */
    suspend fun put(slot: LoanSlot, text: String): Boolean

    /** Empties [slot] on both devices. Only the device that fills a slot empties it. */
    suspend fun clear(slot: LoanSlot)

    data class Item(val slot: LoanSlot, val text: String) {

        override fun toString(): String = "Item($slot, ${text.length} characters)"
    }
}

/** The slots of [LoanLink]. Each one has one sender. */
enum class LoanSlot(val sender: Sender) {

    GRANT(Sender.PHONE),
    REVOKE(Sender.PHONE),
    RECORDS_ACK(Sender.PHONE),
    HAND_BACK_ACK(Sender.PHONE),

    HOLDING(Sender.WATCH),
    GRANT_REJECTED(Sender.WATCH),
    RECORDS(Sender.WATCH),
    HAND_BACK(Sender.WATCH),
    STOPPED(Sender.WATCH);

    enum class Sender { PHONE, WATCH }
}
