package app.aaps.pump.omnipod.omnipod5.handover

import app.aaps.core.interfaces.handover.LoanRefusal
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.pump.omnipod.omnipod5.bledriver.comm.pair.O5RegistrationData
import app.aaps.pump.omnipod.omnipod5.bledriver.pod.security.O5RegistrationCipher
import app.aaps.pump.omnipod.omnipod5.bledriver.pod.security.SecureO5RegistrationStorage
import app.aaps.pump.omnipod.omnipod5.bledriver.pod.state.O5PodStateManager
import app.aaps.pump.omnipod.omnipod5.keys.O5StringNonPreferenceKey
import app.aaps.shared.tests.AAPSLoggerTest
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify

/** The certificate of the pod on its way between the phone and the watch. */
class O5HandoverTest {

    /** One device. The certificates in memory are shared by all in a test, so [clearMemory] goes between two devices. */
    private class Device {

        var stored: String? = null
        var saves = 0
        private val preferences: Preferences = mock {
            on { getIfExists(eq(O5StringNonPreferenceKey.RegistrationData)) } doAnswer { stored }
            on { put(eq(O5StringNonPreferenceKey.RegistrationData), any<String>()) } doAnswer { saves += 1; stored = it.getArgument(1) }
        }
        private val cipher = object : O5RegistrationCipher {
            override fun encrypt(plaintext: ByteArray): String = "enc:" + plaintext.decodeToString()
            override fun decrypt(encoded: String): ByteArray = encoded.removePrefix("enc:").encodeToByteArray()
        }
        val storage = SecureO5RegistrationStorage(AAPSLoggerTest(), preferences, cipher)
        val podState: O5PodStateManager = mock {
            on { isActivationCompleted } doReturn true
            on { controllerId } doReturn POD_CONTROLLER
            on { exportForHandover() } doReturn "pod state"
            on { importFromHandover(any()) } doReturn true
        }
        val handover = O5Handover(AAPSLoggerTest(), podState, mock(), storage, mock(), O5LoanGuard())

        fun import(data: O5RegistrationData) {
            storage.persistEntry(data, O5RegistrationData.O5RegistrationSource.IMPORTED)
            O5RegistrationData.install(data, O5RegistrationData.O5RegistrationSource.IMPORTED)
        }
    }

    private val phone = Device()
    private val watch = Device()

    private fun data(controllerId: Long, publicKeyHex: String = "0a0b") = O5RegistrationData(controllerId, "0102", publicKeyHex, "AQID", "BAUG")

    @BeforeEach
    @AfterEach
    fun clearMemory() = O5RegistrationData.allValues.forEach { O5RegistrationData.remove(it.controllerId) }

    @Test
    fun `without the pod's certificate the phone does not lend the pod`() {
        phone.import(data(OTHER_CONTROLLER))
        assertThat(phone.handover.lendRefusal()).isEqualTo(LoanRefusal.PUMP_CERTIFICATE_MISSING)

        phone.import(data(POD_CONTROLLER))
        assertThat(phone.handover.lendRefusal()).isNull()
    }

    @Test
    fun `a watch without the certificate gets the one of the pod only, and keeps it over a restart`() {
        phone.import(data(OTHER_CONTROLLER))
        phone.import(data(POD_CONTROLLER))
        val session = phone.handover.release()
        clearMemory()

        assertThat(watch.handover.take(session)).isTrue()
        assertThat(O5RegistrationData.get(POD_CONTROLLER)).isEqualTo(data(POD_CONTROLLER))
        assertThat(O5RegistrationData.contains(OTHER_CONTROLLER)).isFalse()

        clearMemory()
        watch.storage.loadAndInstallAll()
        assertThat(O5RegistrationData.get(POD_CONTROLLER)).isEqualTo(data(POD_CONTROLLER))
    }

    @Test
    fun `a certificate that is here already is not saved again, and the others stay`() {
        phone.import(data(OTHER_CONTROLLER))
        phone.import(data(POD_CONTROLLER))
        val session = phone.handover.release()
        val before = phone.stored
        val saves = phone.saves

        assertThat(phone.handover.take(session)).isTrue()

        assertThat(phone.saves).isEqualTo(saves)
        assertThat(phone.stored).isEqualTo(before)
        assertThat(O5RegistrationData.contains(OTHER_CONTROLLER)).isTrue()
    }

    @Test
    fun `an old certificate with the same controller is replaced by the one of the pod`() {
        phone.import(data(POD_CONTROLLER, publicKeyHex = "ffee"))
        val session = phone.handover.release()
        clearMemory()
        watch.import(data(POD_CONTROLLER))

        assertThat(watch.handover.take(session)).isTrue()

        assertThat(O5RegistrationData.get(POD_CONTROLLER)?.publicKeyHex).isEqualTo("ffee")
    }

    @Test
    fun `a pod whose certificate did not come along is not taken`() {
        val session = phone.handover.release()

        assertThat(watch.handover.take(session)).isFalse()
        verify(watch.podState, never()).importFromHandover(any())
    }

    @Test
    fun `take back works without a certificate`() {
        assertThat(phone.handover.take(null)).isTrue()
    }

    private companion object {

        const val POD_CONTROLLER = 0x11223344L
        const val OTHER_CONTROLLER = 0x55667788L
    }
}
