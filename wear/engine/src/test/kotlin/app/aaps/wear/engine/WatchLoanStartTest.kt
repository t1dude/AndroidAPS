package app.aaps.wear.engine

import app.aaps.core.interfaces.handover.LoanRefusal
import app.aaps.wear.engine.loan.WatchLoan
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class WatchLoanStartTest {

    private val now = 1_000_000_000L

    private fun refusal(battery: Int = 80, notificationsOn: Boolean = true, batteryRestricted: Boolean = false, lastOwnReadingAt: Long? = now - 60_000L) =
        WatchLoan.startRefusal(battery, notificationsOn, batteryRestricted, lastOwnReadingAt, now)

    @Test
    fun `a watch that is ready may start`() {
        assertThat(refusal()).isNull()
    }

    @Test
    fun `a watch that may put the app to sleep may not start`() {
        assertThat(refusal(batteryRestricted = true)).isEqualTo(LoanRefusal.WATCH_BATTERY_RESTRICTED)
    }

    @Test
    fun `each other missing need stops the start`() {
        assertThat(refusal(battery = 29)).isEqualTo(LoanRefusal.WATCH_BATTERY_LOW)
        assertThat(refusal(notificationsOn = false)).isEqualTo(LoanRefusal.WATCH_NOTIFICATIONS_OFF)
        assertThat(refusal(lastOwnReadingAt = null)).isEqualTo(LoanRefusal.WATCH_NO_GLUCOSE)
        assertThat(refusal(lastOwnReadingAt = now - 7 * 60_000L)).isEqualTo(LoanRefusal.WATCH_NO_GLUCOSE)
    }
}
