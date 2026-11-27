package app.aaps.wear.handover

import android.content.Context
import android.content.Intent
import androidx.work.WorkerFactory
import app.aaps.core.data.model.GV
import app.aaps.core.interfaces.di.MetroMemberInjector
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.rx.events.EventWearToMobile
import app.aaps.core.interfaces.rx.events.EventWearToMobileFile
import app.aaps.core.interfaces.rx.weardata.EventData
import app.aaps.wear.BuildConfig
import app.aaps.wear.engine.CompanionLink
import app.aaps.wear.engine.EngineBuildInfo
import app.aaps.wear.engine.EngineWorkerFactory
import app.aaps.wear.engine.R
import app.aaps.wear.engine.WatchEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * The full watch app's hook to the AAPS engine (`:wear:engine`, AAPS on watch). The other flavours have no engine
 * and get the stand-in from src/noEngine, which answers "no engine" to everything.
 *
 * While the engine runs it is the watch's "phone": the watch's actions (bolus, carbs, temp targets, ...) go to it
 * instead of the phone ([routesToEngine]), its answers and data come to the watch's screens as the phone's would
 * ([CompanionLink.deliverToCompanion]), and the phone's own data is not shown then ([dropsPhoneData]).
 */
object WatchEngineHook {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** When the watch's own G7 last gave a reading: a start needs a fresh one. */
    @Volatile private var lastOwnReadingAt: Long? = null

    /** At app start. Builds no engine unless the watch holds the pump. */
    fun install(context: Context, memberInjector: MetroMemberInjector, rxBus: RxBus) {
        val buildInfo = EngineBuildInfo(
            versionName = BuildConfig.VERSION_NAME,
            buildVersion = BuildConfig.BUILDVERSION,
            applicationId = BuildConfig.APPLICATION_ID,
            buildType = BuildConfig.BUILD_TYPE,
            debug = BuildConfig.DEBUG
        )
        val companion = object : CompanionLink {
            override fun sendToPhone(data: EventData) = rxBus.send(EventWearToMobile(data))

            override suspend fun sendFileToPhone(file: File, channelPath: String): Boolean {
                val done = CompletableDeferred<Boolean>()
                rxBus.send(EventWearToMobileFile(file.absolutePath, channelPath, done))
                // The data layer service sends it; without that service running nothing completes it
                return withTimeoutOrNull(FILE_SEND_WAIT_MS) { done.await() } ?: false
            }

            override fun deliverToCompanion(data: EventData) = rxBus.send(data)
        }
        WatchEngine.install(context, memberInjector, buildInfo, companion) { lastOwnReadingAt }
        // The phone's loan messages
        LOAN_MESSAGES.forEach { type -> scope.launch { rxBus.toFlow(type).collect { WatchEngine.onMessageFromPhone(it) } } }
    }

    fun injectMembers(target: Any): Boolean = WatchEngine.injectMembers(target)

    /** Builds the engine's workers; WorkManager builds its own internal ones itself. */
    fun workerFactory(): WorkerFactory = EngineWorkerFactory()

    /** The handover snapshot from the phone: a grant, which the loan checks. */
    fun onSnapshot(file: File) = WatchEngine.onSnapshot(file)

    /** New readings from the watch's own G7, for the engine while it runs. */
    fun onGlucose(readings: List<GV>) {
        readings.maxOfOrNull { it.timestamp }?.let { lastOwnReadingAt = maxOf(it, lastOwnReadingAt ?: 0L) }
        WatchEngine.onGlucose(readings)
    }

    /**
     * True when [data], which the watch's screens send to the phone, goes to the engine instead: every `Action...`
     * while the engine runs. The engine answers it with the phone's own handler.
     */
    fun routesToEngine(data: EventData): Boolean {
        if (!WatchEngine.isRunning() || !data.javaClass.simpleName.startsWith("Action")) return false
        WatchEngine.onAction(data)
        return true
    }

    /**
     * True when [data] from the phone is not shown while the engine runs: the engine gives the watch's screens its
     * own. The loan's messages and the G7 set up still come from the phone.
     */
    fun dropsPhoneData(data: EventData): Boolean =
        WatchEngine.isRunning() && KEPT_FROM_PHONE.none { data.javaClass.simpleName.startsWith(it) }

    /** The full watch app always has the loan's screen: Start is on it. */
    fun isEngineActive(): Boolean = true

    fun menuLabel(context: Context): String = context.getString(R.string.loan_title)

    fun screenIntent(context: Context): Intent? = WatchEngine.screenIntent(context)

    private val LOAN_MESSAGES = listOf(
        EventData.LoanRefused::class, EventData.LoanStartAsk::class, EventData.LoanRecordsAck::class, EventData.LoanHandBackAck::class,
        EventData.LoanRevoke::class, EventData.LoanPong::class, EventData.LoanPhoneReading::class
    )

    private val KEPT_FROM_PHONE = listOf("Loan", "G7Watch")

    /** A little longer than the data layer service waits for the send itself. */
    private const val FILE_SEND_WAIT_MS = 3 * 60 * 1000L
}
