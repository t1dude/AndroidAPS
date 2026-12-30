package app.aaps.wear.handover

import android.content.Context
import android.content.Intent
import androidx.work.WorkerFactory
import app.aaps.core.data.model.GV
import app.aaps.core.interfaces.di.MetroMemberInjector
import app.aaps.core.interfaces.handover.WatchLoanState
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.rx.events.EventWearToMobile
import app.aaps.core.interfaces.rx.weardata.EventData
import app.aaps.wear.BuildConfig
import app.aaps.wear.engine.CompanionLink
import app.aaps.wear.engine.EngineBuildInfo
import app.aaps.wear.engine.EngineWorkerFactory
import app.aaps.wear.engine.R
import app.aaps.wear.engine.WatchEngine
import app.aaps.wear.engine.loan.WatchLoan
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The full watch app's hook to the AAPS engine (`:wear:engine`, AAPS on watch). The other flavours have no engine
 * and get the stand-in from src/noEngine, which answers "no engine" to everything.
 *
 * While the engine runs it is the watch's "phone": the messages of the watch's screens (bolus, carbs, temp targets,
 * ...) go to it ([routesToEngine]), its answers and data come to the watch's screens as the phone's would
 * ([CompanionLink.deliverToCompanion]), and the phone's own data is not shown then ([dropsPhoneData]).
 */
object WatchEngineHook {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** When the watch's own link to the sensor last gave a reading: a start needs a fresh one. */
    @Volatile private var lastOwnReading: Long? = null

    /** At app start. Builds no engine unless the watch has the pump. */
    fun install(context: Context, memberInjector: MetroMemberInjector, rxBus: RxBus, aapsLogger: AAPSLogger, isBatteryRestricted: () -> Boolean) {
        val buildInfo = EngineBuildInfo(
            versionName = BuildConfig.VERSION_NAME,
            commit = BuildConfig.HEAD,
            buildVersion = BuildConfig.BUILDVERSION,
            applicationId = BuildConfig.APPLICATION_ID,
            buildType = BuildConfig.BUILD_TYPE,
            debug = BuildConfig.DEBUG
        )
        val companion = object : CompanionLink {
            override fun sendToPhone(data: EventData) = rxBus.send(EventWearToMobile(data))
            override fun deliverToCompanion(data: EventData) = rxBus.send(data)
        }
        val checks = object : WatchLoan.Checks {
            override val lastOwnReadingAt: Long? get() = lastOwnReading
            override val batteryRestricted: Boolean get() = isBatteryRestricted()
        }
        WatchEngine.install(context, memberInjector, buildInfo, companion, checks, aapsLogger)
        LOAN_MESSAGES.forEach { type -> scope.launch { rxBus.toFlow(type).collect { WatchEngine.onMessageFromPhone(it) } } }
    }

    fun injectMembers(target: Any): Boolean = WatchEngine.injectMembers(target)

    /** Builds the engine's workers; WorkManager builds its own internal ones itself. */
    fun workerFactory(): WorkerFactory? = EngineWorkerFactory()

    /** A reading of the watch's own link to the sensor, for the engine while it runs. */
    fun onGlucose(reading: GV) {
        lastOwnReading = maxOf(reading.timestamp, lastOwnReading ?: 0L)
        WatchEngine.onGlucose(listOf(reading))
    }

    /** True while the watch has the pump and loops. */
    fun isEngineRunning(): Boolean = WatchEngine.isRunning()

    /** What the watch face shows about the loop of this watch. A stopped loan is late at once: then nobody loops. */
    fun looping(now: Long): WatchLooping = when (val state = WatchLoan.state.value) {
        is WatchLoanState.Holding    -> WatchLooping.of(WatchEngine.lastGoodLoopAt(), state.since, now)
        is WatchLoanState.Returning  -> WatchLooping.of(WatchEngine.lastGoodLoopAt(), state.since, now)
        is WatchLoanState.Stopped    -> WatchLooping.LATE
        is WatchLoanState.Idle,
        is WatchLoanState.Requesting -> WatchLooping.OFF
    }

    /**
     * True when [data], which the watch app sends to the phone, goes to the engine instead. That is everything while
     * the engine runs, except what is only the phone's business. The answer to an alarm and the heart rate and steps
     * go to both: the alarm may be the phone's or the engine's, and automations on the watch use the other two.
     */
    fun routesToEngine(data: EventData): Boolean {
        if (!WatchEngine.isRunning()) return false
        val name = data.javaClass.simpleName
        if (PHONE_ONLY.any { name.startsWith(it) }) return false
        WatchEngine.onAction(data)
        return name !in TO_BOTH
    }

    /**
     * True when [data] from the phone is not shown while the engine runs: the engine gives the watch's screens its
     * own, alarms too. The loan, the set up of the sensor and the custom watch face still come from the phone.
     */
    fun dropsPhoneData(data: EventData): Boolean {
        val name = data.javaClass.simpleName
        return WatchEngine.isRunning() && KEPT_FROM_PHONE.none { it in name }
    }

    /** The full watch app always has the loan's screen: Start is on it. */
    val hasEngine: Boolean = true

    fun menuLabel(context: Context): String? = context.getString(R.string.loan_title)

    fun screenIntent(context: Context): Intent? = WatchEngine.screenIntent(context)

    /** The messages that do not come over the loan's own link. */
    private val LOAN_MESSAGES = listOf(
        EventData.LoanRefused::class, EventData.LoanStartAsk::class, EventData.LoanEndAsk::class, EventData.LoanPong::class,
        EventData.LoanPhoneReading::class, EventData.LoanCommand::class
    )

    private val PHONE_ONLY = listOf("Loan", "CgmWatch", "WatchFacePush", "WearException", "OpenSettings")
    private val TO_BOTH = setOf("SnoozeAlert", "DismissAlert", "MuteAlert", "ActionHeartRate", "ActionStepsRate")
    private val KEPT_FROM_PHONE = listOf("Loan", "CgmWatch", "CustomWatchface")
}
