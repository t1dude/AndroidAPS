package app.aaps.wear.engine.loan

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OwnReadingWaitTest {

    @Test
    fun `a reading that is there already needs no wait`() = runTest {
        assertThat(OwnReadingWait { true }.isMissed(1)).isFalse()
        assertThat(currentTime).isEqualTo(0)
    }

    @Test
    fun `the wait ends when the own reading comes`() = runTest {
        assertThat(OwnReadingWait { currentTime >= 12_000 }.isMissed(1)).isFalse()
        assertThat(currentTime).isEqualTo(15_000)
    }

    @Test
    fun `after a minute the reading is missed`() = runTest {
        assertThat(OwnReadingWait { false }.isMissed(1)).isTrue()
        assertThat(currentTime).isEqualTo(60_000)
    }
}
