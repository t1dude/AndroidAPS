package app.aaps.plugins.sync.nsclientV3.clientcontrol

import app.aaps.core.interfaces.alerts.Alerts
import app.aaps.core.interfaces.clientcontrol.ActionProgress
import app.aaps.core.interfaces.clientcontrol.FailureReason
import app.aaps.core.interfaces.bolus.MasterActionExecutor
import app.aaps.core.interfaces.alerts.EatReminder
import app.aaps.core.interfaces.handover.PhoneLoan
import app.aaps.core.interfaces.handover.PhoneLoanState
import app.aaps.core.interfaces.handover.PumpOwnership
import app.aaps.core.interfaces.pump.BolusProgressData
import app.aaps.core.interfaces.queue.CommandQueue
import app.aaps.core.interfaces.rx.events.EventMobileToWear
import app.aaps.core.interfaces.rx.weardata.EventData
import app.aaps.core.interfaces.scenes.SceneAutomationApi
import app.aaps.core.nssdk.localmodel.clientcontrol.ClientControlMessage
import app.aaps.shared.tests.TestBaseWithProfile
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mock
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever

/** A command of the phone while the watch has the pump: [WatchCommandLink] on the phone, [WatchCommandRunner] on the watch. */
@OptIn(ExperimentalCoroutinesApi::class)
class WatchCommandTest : TestBaseWithProfile() {

    @Mock lateinit var executor: MasterActionExecutor
    @Mock lateinit var sceneApi: SceneAutomationApi
    @Mock lateinit var eatReminder: EatReminder
    @Mock lateinit var commandQueue: CommandQueue
    @Mock lateinit var alerts: Alerts
    @Mock lateinit var bolusProgressData: BolusProgressData
    @Mock lateinit var phoneLoan: PhoneLoan

    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val loanState = MutableStateFlow<PhoneLoanState>(PhoneLoanState.Lent(EPOCH, 0))
    private val sent = mutableListOf<EventData.LoanCommand>()
    private var watchMayCommand = true
    private lateinit var link: WatchCommandLink
    private lateinit var runner: WatchCommandRunner

    @BeforeEach
    fun prepare() {
        whenever(phoneLoan.state).thenReturn(loanState)
        whenever(bolusProgressData.state).thenReturn(MutableStateFlow(null))
        val phoneOwnership = mock<PumpOwnership> { on { mayCommandPump } doReturn false }
        val watchOwnership = mock<PumpOwnership>()
        whenever(watchOwnership.mayCommandPump).thenAnswer { watchMayCommand }
        link = WatchCommandLink(rxBus, phoneOwnership, { phoneLoan }, alerts, bolusProgressData, dateUtil, aapsLogger, scope)
        runner = WatchCommandRunner(executor, sceneApi, eatReminder, commandQueue, watchOwnership, bolusProgressData, baseText, dateUtil, aapsLogger, scope)
        scope.launch { rxBus.toFlow(EventMobileToWear::class).collect { event -> (event.payload as? EventData.LoanCommand)?.let { sent += it } } }
    }

    @AfterEach
    fun stop() = scope.cancel()

    private fun connectWatch() = scope.launch {
        rxBus.toFlow(EventMobileToWear::class).collect { event ->
            (event.payload as? EventData.LoanCommand)?.let { command -> runner.onCommand(command) { rxBus.send(it) } }
        }
    }

    private suspend fun deliver(result: MasterActionExecutor.ConfirmResult) =
        whenever(executor.confirm(any(), any(), anyOrNull(), any(), any(), anyOrNull(), anyOrNull())).thenReturn(result)

    @Test
    fun `a bolus confirmed on the phone is given by the watch, once`() = runTest {
        connectWatch()
        deliver(MasterActionExecutor.ConfirmResult.Delivered)
        var executing = false

        val result = link.run(ClientControlMessage.BolusCommit(42L), pumpDirect = false) { executing = true }
        runner.onCommand(sent.single()) { }

        assertThat(result).isEqualTo(ActionProgress.Applied)
        verify(executor, times(1)).confirm(eq(42L), any(), anyOrNull(), any(), any(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `without an answer the phone does not say the bolus failed, and does not send it again`() = runTest {
        val result = async { link.run(ClientControlMessage.BolusCommit(42L), pumpDirect = false) { } }
        runCurrent()
        advanceTimeBy(WatchCommandLink.TTL_MS + WatchCommandLink.MARGIN_MS + 1)

        assertThat(result.await()).isEqualTo(ActionProgress.Unconfirmed(FailureReason.NoReply))
        assertThat(sent).hasSize(1)
    }

    @Test
    fun `the watch does not run a command that comes too late`() = runTest {
        val command = EventData.LoanCommand(header(), 1L, dateUtil.now() - 1, """{"type":"unused"}""")
        connectWatch()
        val late = async { link.run(ClientControlMessage.BolusCommit(42L), pumpDirect = false) { } }
        runCurrent()
        late.cancel()
        runner.onCommand(sent.single().copy(commandId = 2L, validUntil = command.validUntil)) { }

        // Only the first one, which was in time
        verify(executor, times(1)).confirm(any(), any(), anyOrNull(), any(), any(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `a watch that gave the pump back does not run commands`() = runTest {
        watchMayCommand = false
        connectWatch()

        val result = link.run(ClientControlMessage.BolusCommit(42L), pumpDirect = false) { }

        assertThat(result).isEqualTo(ActionProgress.Rejected(FailureReason.NotReachable))
        verifyBlocking(executor, never()) { confirm(any(), any(), anyOrNull(), any(), any(), anyOrNull(), anyOrNull()) }
    }

    @Test
    fun `while the pump changes hands no command is sent`() = runTest {
        loanState.value = PhoneLoanState.Lending(EPOCH, "watch:1", 0)

        val result = link.run(ClientControlMessage.BolusCommit(42L), pumpDirect = false) { }

        assertThat(result).isEqualTo(ActionProgress.Rejected(FailureReason.NotReachable))
        assertThat(sent).isEmpty()
    }

    @Test
    fun `a stop of the bolus reaches the pump of the watch`() {
        connectWatch()

        link.stopBolus()

        verify(commandQueue).cancelAllBoluses(null)
    }

    private fun header() = EventData.LoanHeader(1, EPOCH, "message", 0)

    private companion object {

        const val EPOCH = 5L
    }
}
