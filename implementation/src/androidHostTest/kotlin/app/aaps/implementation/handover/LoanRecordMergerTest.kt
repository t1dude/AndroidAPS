package app.aaps.implementation.handover

import app.aaps.core.data.model.ActiveSceneState
import app.aaps.core.data.model.BS
import app.aaps.core.data.model.CA
import app.aaps.core.data.model.IDs
import app.aaps.core.data.model.TT
import app.aaps.core.data.pump.defs.PumpType
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.handover.LoanRecord
import app.aaps.core.interfaces.handover.LoanRecordBatch
import app.aaps.shared.tests.TestBaseWithProfile
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mock
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class LoanRecordMergerTest : TestBaseWithProfile() {

    @Mock lateinit var persistenceLayer: PersistenceLayer

    private val store = MemoryLoanStateStore()
    private lateinit var merger: LoanRecordMerger

    @BeforeEach
    fun prepare() {
        merger = LoanRecordMerger(persistenceLayer, store, aapsLogger)
    }

    private fun batch(sequence: Long = 1, carbs: List<LoanRecord<CA>> = emptyList(), boluses: List<LoanRecord<BS>> = emptyList(), targets: List<LoanRecord<TT>> = emptyList()) =
        LoanRecordBatch(epoch = 1, sequence = sequence, createdAt = 0, carbs = carbs, boluses = boluses, temporaryTargets = targets)

    private fun carbs(amount: Double, isValid: Boolean = true) = CA(id = 12, timestamp = 1_000L, duration = 0, amount = amount, isValid = isValid)

    private suspend fun storeCarbsAs(phoneId: Long) =
        whenever(persistenceLayer.insertOrUpdateCarbs(any(), any(), any(), anyOrNull())).thenAnswer { invocation ->
            PersistenceLayer.TransactionResult<CA>().apply { inserted += invocation.getArgument<CA>(0).copy(id = phoneId) }
        }

    @Test
    fun `a record of the watch is a new row, and its change goes to the same row`() = runTest {
        storeCarbsAs(phoneId = 700)

        assertThat(merger.merge(batch(1, carbs = listOf(LoanRecord(12, original = false, carbs(20.0)))))).isTrue()
        assertThat(merger.merge(batch(2, carbs = listOf(LoanRecord(12, original = false, carbs(20.0, isValid = false)))))).isTrue()

        val stored = argumentCaptor<CA>()
        verify(persistenceLayer, times(2)).insertOrUpdateCarbs(stored.capture(), any(), any(), anyOrNull())
        assertThat(stored.firstValue.id).isEqualTo(0)
        assertThat(stored.secondValue.id).isEqualTo(700)
        assertThat(stored.secondValue.isValid).isFalse()
    }

    @Test
    fun `the row of a record is known after a restart of the app`() = runTest {
        storeCarbsAs(phoneId = 700)
        merger.merge(batch(1, carbs = listOf(LoanRecord(12, original = false, carbs(20.0)))))

        LoanRecordMerger(persistenceLayer, store, aapsLogger).merge(batch(2, carbs = listOf(LoanRecord(12, original = false, carbs(25.0)))))

        val stored = argumentCaptor<CA>()
        verify(persistenceLayer, times(2)).insertOrUpdateCarbs(stored.capture(), any(), any(), anyOrNull())
        assertThat(stored.secondValue.id).isEqualTo(700)
    }

    @Test
    fun `a record the grant brought keeps its id`() = runTest {
        storeCarbsAs(phoneId = 12)

        merger.merge(batch(carbs = listOf(LoanRecord(12, original = true, carbs(5.0)))))

        val stored = argumentCaptor<CA>()
        verify(persistenceLayer).insertOrUpdateCarbs(stored.capture(), any(), any(), anyOrNull())
        assertThat(stored.firstValue.id).isEqualTo(12)
    }

    @Test
    fun `a bolus of the pump is stored by its pump id, as a new row`() = runTest {
        val bolus = BS(id = 4, version = 1, timestamp = 1_000L, amount = 1.2, type = BS.Type.NORMAL, iCfg = someICfg, ids = IDs(pumpType = PumpType.GENERIC_AAPS.id, pumpSerial = "TEST", pumpId = 99))

        merger.merge(batch(boluses = listOf(LoanRecord(4, original = false, bolus))))

        verify(persistenceLayer).syncPumpBolus(bolus.copy(id = 0, version = 0), BS.Type.NORMAL)
        verify(persistenceLayer, never()).insertOrUpdateBolus(any(), any(), any(), anyOrNull())
    }

    @Test
    fun `a batch that could not be stored whole is asked for again, without storing a record twice`() = runTest {
        storeCarbsAs(phoneId = 700)
        val target = TT(id = 5, timestamp = 1_000L, reason = TT.Reason.CUSTOM, highTarget = 120.0, lowTarget = 120.0, duration = 60_000L)
        val whole = batch(carbs = listOf(LoanRecord(12, original = false, carbs(20.0))), targets = listOf(LoanRecord(5, original = false, target)))
        whenever(persistenceLayer.insertAndCancelCurrentTemporaryTarget(any(), any(), any(), anyOrNull(), any()))
            .thenThrow(IllegalStateException("disk full"))
            .thenReturn(PersistenceLayer.TransactionResult<TT>().apply { inserted += target.copy(id = 800) })

        assertThat(merger.merge(whole)).isFalse()
        assertThat(merger.merge(whole)).isTrue()

        val stored = argumentCaptor<CA>()
        verify(persistenceLayer, times(2)).insertOrUpdateCarbs(stored.capture(), any(), any(), anyOrNull())
        assertThat(stored.secondValue.id).isEqualTo(700)
    }

    @Test
    fun `the records of a scene get the ids of the phone`() = runTest {
        val target = TT(id = 5, timestamp = 1_000L, reason = TT.Reason.CUSTOM, highTarget = 120.0, lowTarget = 120.0, duration = 60_000L)
        merger.startLoan(1, batch(targets = listOf(LoanRecord(3, original = true, target.copy(id = 3)))))
        whenever(persistenceLayer.insertAndCancelCurrentTemporaryTarget(any(), any(), any(), anyOrNull(), eq(emptyList())))
            .thenReturn(PersistenceLayer.TransactionResult<TT>().apply { inserted += target.copy(id = 800) })
        merger.merge(batch(targets = listOf(LoanRecord(5, original = false, target))))

        assertThat(merger.phoneRecords(1, ActiveSceneState.ScopedRecords(ttId = 5)).ttId).isEqualTo(800)
        assertThat(merger.phoneRecords(1, ActiveSceneState.ScopedRecords(ttId = 3)).ttId).isEqualTo(3)
        assertThat(merger.phoneRecords(1, ActiveSceneState.ScopedRecords(ttId = 6)).ttId).isNull()
    }
}
