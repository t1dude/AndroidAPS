package app.aaps.wear.engine.loan

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PumpRetryTest {

    private val start = 1_000_000L
    private val contact = PumpContact(startedAt = 0)
    private var lastContact = 0L
    private var holds = true
    private var reads = 0
    private var back = 0

    private fun TestScope.now() = start + currentTime

    /** Each read takes the queue's two minutes, and the pump answers the read [answersAt], if any. */
    private fun TestScope.sut(answersAt: Int? = null) = PumpRetry(
        contact = contact, now = { now() }, lastContact = { lastContact }, holdsPump = { holds },
        readPump = {
            reads++
            if (reads == answersAt) lastContact = now() else delay(120_000)
        },
        onBack = { back++ }
    )

    @Test
    fun `the pump is read again until it answers, then the loop is told once`() = runTest {
        contact.onConnecting(now())
        sut(answersAt = 3).run()

        assertThat(reads).isEqualTo(3)
        assertThat(back).isEqualTo(1)
        assertThat(currentTime).isEqualTo(3 * 60_000 + 2 * 120_000)
    }

    @Test
    fun `the tries end after half an hour`() = runTest {
        contact.onConnecting(now())
        sut().run()

        assertThat(reads).isEqualTo(10)
        assertThat(back).isEqualTo(0)
        assertThat(contact.shouldRetry(now(), lastContact)).isFalse()
    }

    @Test
    fun `without a failed connection nothing is read`() = runTest {
        contact.onConnecting(now())
        contact.onLink()
        sut().run()

        assertThat(reads).isEqualTo(0)
    }

    @Test
    fun `a watch that gave the pump back does not touch it`() = runTest {
        contact.onConnecting(now())
        holds = false
        sut().run()

        assertThat(reads).isEqualTo(0)
        assertThat(back).isEqualTo(0)
    }
}
