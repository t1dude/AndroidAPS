package app.aaps.wear.engine.loan

import android.content.Context
import app.aaps.core.data.model.BS
import app.aaps.core.data.model.ICfg
import app.aaps.core.interfaces.db.PersistenceLayer
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A batch says when it could not hold every record: the phone then reads the pump's history again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LoanRecordCollectorTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private val persistenceLayer: PersistenceLayer = mock()

    private fun boluses(count: Long) = runBlocking {
        whenever(persistenceLayer.getNextSyncElementBolus(any())).thenAnswer {
            val id = it.getArgument<Long>(0) + 1
            val bolus = BS(id = id, timestamp = id, amount = 0.1, type = BS.Type.SMB, iCfg = ICfg("test", 75, 5.0, 1.0))
            if (id <= count) bolus to bolus else null
        }
    }

    @Test
    fun aBatchWithEveryRecordSaysSo() = runBlocking<Unit> {
        boluses(3)

        val batch = LoanRecordCollector(context, persistenceLayer).next(null, "")

        assertThat(batch.boluses).hasSize(3)
        assertThat(batch.more).isFalse()
    }

    @Test
    fun aFullBatchSaysThatMoreRecordsCome() = runBlocking<Unit> {
        boluses(501)

        val batch = LoanRecordCollector(context, persistenceLayer).next(null, "")

        assertThat(batch.boluses).hasSize(500)
        assertThat(batch.more).isTrue()
    }
}
