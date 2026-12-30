package app.aaps.wear.interaction.actions

import app.aaps.wear.R
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/** The spinner must not say "master" on a watch whose phone does the action itself. */
internal class WaitingTextTest {

    @Test
    fun `the watch app of a client says that it contacts the master`() {
        listOf("aapsclient", "aapsclient2", "aapsclient3").forEach {
            assertThat(waitingTextRes(it, watchLoops = false)).isEqualTo(R.string.contacting_master)
        }
    }

    @Test
    fun `the watch app of AAPS and Pumpcontrol says that it waits for the phone`() {
        listOf("full", "pumpcontrol").forEach {
            assertThat(waitingTextRes(it, watchLoops = false)).isEqualTo(R.string.waiting_for_phone)
        }
    }

    @Test
    fun `a watch that has the pump does not speak of the phone`() {
        assertThat(waitingTextRes("full", watchLoops = true)).isEqualTo(R.string.watch_working)
        assertThat(unknownTextRes(watchLoops = true)).isEqualTo(R.string.watch_state_unknown)
        assertThat(unknownTextRes(watchLoops = false)).isEqualTo(R.string.contacting_master_unknown)
    }
}
