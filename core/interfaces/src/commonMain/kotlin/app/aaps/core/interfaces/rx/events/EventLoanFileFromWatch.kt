package app.aaps.core.interfaces.rx.events

/**
 * AAPS on watch: a file of the loan arrived from the watch whole, over a Wear channel on [channelPath] (a record
 * batch or the hand back, see `LoanFiles`). It is at [path] and is the receiver's to delete.
 */
class EventLoanFileFromWatch(val path: String, val channelPath: String) : Event()
