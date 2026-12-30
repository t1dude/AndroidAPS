package app.aaps.wear.engine.loan

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class PumpContactTest {

    private val sut = PumpContact(startedAt = 0)
    private fun min(minutes: Int) = minutes * 60_000L

    @Test
    fun `loops that need no change do not mean the pump is lost`() {
        listOf(5, 10, 15, 20).forEach { assertThat(sut.isLost(min(it), lastContact = 0)).isFalse() }
    }

    @Test
    fun `without any contact the pump is lost after 25 minutes`() {
        assertThat(sut.isLost(min(25), lastContact = 0)).isTrue()
    }

    @Test
    fun `an engine that just started has time to reach the pump`() {
        val sut = PumpContact(startedAt = min(100))
        assertThat(sut.isLost(min(101), lastContact = 0)).isFalse()
        assertThat(sut.isLost(min(125), lastContact = 0)).isTrue()
    }

    @Test
    fun `5 minutes of tries without contact mean the pump is lost, counted from the first try`() {
        sut.onConnecting(min(10))
        assertThat(sut.isLost(min(12), lastContact = 0)).isFalse()
        sut.onConnecting(min(14))
        assertThat(sut.isLost(min(15), lastContact = 0)).isTrue()
    }

    @Test
    fun `a link or new data ends the tries`() {
        sut.onConnecting(min(10))
        sut.onLink()
        assertThat(sut.isLost(min(16), lastContact = 0)).isFalse()

        sut.onConnecting(min(17))
        assertThat(sut.isLost(min(23), lastContact = min(18))).isFalse()
    }

    @Test
    fun `a pump with a link that does not do what the loop asks is lost too`() {
        sut.onCommandFailed(min(10))
        sut.onLink()
        assertThat(sut.isLost(min(11), lastContact = min(1))).isFalse()
        assertThat(sut.isLost(min(15), lastContact = min(1))).isTrue()
        assertThat(sut.isLost(min(16), lastContact = min(16))).isFalse()
    }
}
