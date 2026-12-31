package app.aaps.implementation.handover

import app.aaps.core.interfaces.handover.LoanStateCodec
import app.aaps.core.interfaces.handover.LoanStateStore
import app.aaps.core.interfaces.handover.PhoneLoanState
import app.aaps.core.interfaces.handover.PumpOwnership
import app.aaps.core.interfaces.queue.Command
import app.aaps.implementation.queue.commands.CommandCancelTempBasal
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import dev.zacsweers.metro.binding
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch

/**
 * The phone's gate and its saved loan state (see [PumpOwnership]). The state is read from [LoanStateStore]
 * once, at the start, and kept in memory; [save] writes it to the disk first.
 *
 * Never written: the phone never lent its pump, it is [PhoneLoanState.Home]. Written and unreadable: the
 * phone does not know who has the pump, so it commands nothing ([current] is null) until the user takes the
 * pump back.
 */
@OptIn(ExperimentalAtomicApi::class)
@ContributesBinding(AppScope::class, binding = binding<PumpOwnership>())
@SingleIn(AppScope::class)
@Inject
class PhonePumpOwnership(private val store: LoanStateStore) : PumpOwnership {

    private val _state = MutableStateFlow(load())

    /** The saved state, null when it could not be read. */
    val stateFlow: StateFlow<PhoneLoanState?> = _state.asStateFlow()

    val current: PhoneLoanState? get() = _state.value

    override val mayCommandPump: Boolean get() = _state.value?.mayCommandPump == true

    override val pumpComesBack: Boolean get() = _state.value is PhoneLoanState.TakingBack

    /** When the phone last heard the watch or got a new reading, null before the first time. */
    @Volatile private var lastSignAt: Long? = null

    /** The watch or the sensor was heard at [now], so the user is near. */
    fun heardUser(now: Long) {
        lastSignAt = now
    }

    override fun isLeftBehind(now: Long): Boolean =
        current is PhoneLoanState.Lent && lastSignAt?.let { now - it >= LEFT_BEHIND_MS } == true

    private val handOffPasses = AtomicInt(0)

    /** Writes [state] to the disk, then makes it the current one. False when it could not be written: nothing changed. */
    fun save(state: PhoneLoanState): Boolean {
        if (!store.write(LoanStateCodec.PHONE, LoanStateCodec.encode(state))) return false
        _state.value = state
        return true
    }

    override fun allows(command: Command): Boolean {
        if (mayCommandPump) return true
        if (handOffPasses.load() <= 0) return false
        return command.commandType == Command.CommandType.READSTATUS || command is CommandCancelTempBasal
    }

    override suspend fun <T> handOff(block: suspend () -> T): T {
        handOffPasses.incrementAndFetch()
        try {
            return block()
        } finally {
            handOffPasses.decrementAndFetch()
        }
    }

    private fun load(): PhoneLoanState? = when (val read = store.read(LoanStateCodec.PHONE)) {
        LoanStateStore.Read.Missing    -> PhoneLoanState.Home(0)
        LoanStateStore.Read.Unreadable -> null
        is LoanStateStore.Read.Text    -> LoanStateCodec.decodePhone(read.text)
    }

    companion object {

        /** Two readings of the sensor were missed, and a minute more. Less than the shortest missed readings alarm. */
        const val LEFT_BEHIND_MS = 11 * 60_000L
    }
}
