package app.aaps.core.interfaces.handover

import app.aaps.core.data.model.CA
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class LoanDataTest {

    private val batch = LoanRecordBatch(
        epoch = 3, sequence = 7, createdAt = 1_000L, activeScene = "",
        status = LoanWatchStatus(at = 1_000L, startedAt = 500L, battery = 80),
        carbs = listOf(LoanRecord(watchId = 12, original = false, record = CA(id = 12, timestamp = 900L, duration = 0, amount = 20.0)))
    )

    private val grant = LoanGrant(
        epoch = 3, requestId = "watch:request", expiresAt = 2_000L, phoneTime = 1_000L, timeZone = "UTC", driver = PumpHandover.Driver.OMNIPOD_DASH,
        session = "secret-session", settings = mapOf("key" to "secret-setting"), engineeringMode = false, pumpIdentity = null, activeScene = "", history = batch
    )

    @Test
    fun aGrantComesBackAsItWas() = assertEquals(grant, LoanData.decodeGrant(LoanData.encode(grant)))

    @Test
    fun aHandBackComesBackAsItWas() {
        val handBack = LoanHandBack(3, "secret-session", batch)

        assertEquals(handBack, LoanData.decodeHandBack(LoanData.encode(handBack)))
    }

    @Test
    fun theKeysOfThePumpAreNotInTheText() {
        assertFalse(grant.toString().contains("secret"))
        assertFalse(LoanHandBack(3, "secret-session", batch).toString().contains("secret"))
    }

    @Test
    fun aBrokenTextIsNotRead() {
        assertNull(LoanData.decodeGrant("{\"epoch\":3"))
        assertNull(LoanData.decodeBatch(""))
        assertNull(LoanData.decodeHandBack("{}"))
    }
}
