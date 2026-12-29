package app.aaps.wear.complications.circle

import app.aaps.core.interfaces.rx.weardata.LoopStatusData.LoopMode
import app.aaps.wear.handover.WatchLooping
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class WatchLoopRendererTest {

    private val start = 1_000_000_000L

    @Test
    fun `the watch is late 15 minutes after its last loop`() {
        val lastLoop = start + 60_000L

        assertThat(WatchLooping.of(lastLoop, start, now = lastLoop + WatchLooping.LATE_MS - 1)).isEqualTo(WatchLooping.LOOPING)
        assertThat(WatchLooping.of(lastLoop, start, now = lastLoop + WatchLooping.LATE_MS)).isEqualTo(WatchLooping.LATE)
    }

    @Test
    fun `before the first loop the time counts from the start of the loan`() {
        assertThat(WatchLooping.of(0L, start, now = start + 60_000L)).isEqualTo(WatchLooping.LOOPING)
        assertThat(WatchLooping.of(0L, start, now = start + WatchLooping.LATE_MS)).isEqualTo(WatchLooping.LATE)
    }

    @Test
    fun `no symbol while the phone loops`() {
        assertThat(WatchLoopRenderer.color(WatchLooping.OFF, LoopMode.CLOSED)).isNull()
    }

    @Test
    fun `the symbol has the colour of the arrow, and is amber in every mode when late`() {
        assertThat(WatchLoopRenderer.color(WatchLooping.LOOPING, LoopMode.CLOSED)).isEqualTo(LoopMode.CLOSED.arrow()?.color)
        assertThat(WatchLoopRenderer.color(WatchLooping.LOOPING, LoopMode.LGS)).isEqualTo(LoopMode.LGS.arrow()?.color)
        assertThat(WatchLoopRenderer.color(WatchLooping.LOOPING, LoopMode.UNKNOWN)).isEqualTo(GlucoseCircleRenderer.MUTED)
        LoopMode.entries.forEach { assertThat(WatchLoopRenderer.color(WatchLooping.LATE, it)).isEqualTo(WatchLoopRenderer.LATE_COLOR) }
    }
}
