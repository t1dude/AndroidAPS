package app.aaps.wear.engine

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Process
import androidx.work.WorkManager
import app.aaps.core.data.model.GV
import app.aaps.core.interfaces.di.MetroMemberInjector
import app.aaps.core.interfaces.handover.LoanData
import app.aaps.core.interfaces.handover.LoanGrant
import app.aaps.core.interfaces.handover.LoanRecordBatch
import app.aaps.core.interfaces.handover.LoanRefusal
import app.aaps.core.interfaces.handover.LoanSlot
import app.aaps.core.interfaces.handover.LoanWatchStatus
import app.aaps.core.interfaces.handover.PumpHandover
import app.aaps.core.interfaces.handover.WatchLoanState
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.rx.weardata.EventData
import app.aaps.core.objects.di.CoreObjectsGraph
import app.aaps.core.objects.workflow.MetroWorkerCreator
import app.aaps.database.di.DatabaseConfig
import app.aaps.plugins.sync.wear.loan.WearLoanLink
import app.aaps.wear.engine.di.EngineBindings
import app.aaps.wear.engine.di.EngineGraph
import app.aaps.wear.engine.loan.EngineLoanHost
import app.aaps.wear.engine.loan.LoanWatchActivity
import app.aaps.wear.engine.loan.WatchLoan
import dev.zacsweers.metro.MembersInjector
import dev.zacsweers.metro.createGraphFactory
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The engine's entry point for the rest of the watch app (the companion), and the engine side of a loan
 * ([WatchLoan.Engine], AAPS on watch).
 *
 * The engine's graph is built only while the watch holds the pump or gives it back: after a grant, or after a
 * restart in that state. Otherwise nothing of the engine runs (Tim's lesson from Watch-APS: an engine kept alive
 * without a pump drains the battery). What the companion asks before that is answered from [WatchLoan], without
 * building anything.
 */
object WatchEngine : WatchLoan.Engine {

    private lateinit var context: Context
    private lateinit var memberInjector: MetroMemberInjector
    private lateinit var buildInfo: EngineBuildInfo
    private lateinit var companion: CompanionLink

    private lateinit var log: AAPSLogger
    @Volatile private var graph: EngineGraph? = null

    /** Called once by the companion at app start. Builds nothing unless the watch holds the pump. */
    fun install(context: Context, memberInjector: MetroMemberInjector, buildInfo: EngineBuildInfo, companion: CompanionLink, checks: WatchLoan.Checks, log: AAPSLogger) {
        this.context = context.applicationContext
        this.memberInjector = memberInjector
        this.buildInfo = buildInfo
        this.companion = companion
        this.log = log
        WatchLoan.install(this.context, buildInfo.versionName, companion::sendToPhone, WearLoanLink(this.context, LoanSlot.Sender.WATCH, log), this, checks, log)
        // The watch took a grant, and the app stopped or restarted before the engine started from it
        val held = WatchLoan.state.value as? WatchLoanState.Holding
        val grant = pendingGrant()?.takeIf { it.epoch == held?.epoch }
        dropGrant()
        when {
            grant != null         -> startEngine(grant)
            WatchLoan.needsEngine -> resumeEngine()
            else                  -> {
                WorkManager.getInstance(this.context).cancelAllWork()
                EngineKeepAlive.cancel(this.context)
            }
        }
    }

    /** True while the engine runs: the companion then sends the watch's actions to it, not to the phone. */
    fun isRunning(): Boolean = started

    /** When the engine last looped well in this loan, 0 if not yet. Also right while the engine does not run. */
    fun lastGoodLoopAt(): Long = EngineLoanHost.lastGoodLoopAt(context)

    /** The engine's screen, for the companion's menu. */
    fun screenIntent(context: Context): Intent = Intent(context, LoanWatchActivity::class.java)

    /** A message from the phone that is the loan's business. False when it is not. */
    fun onMessageFromPhone(data: EventData): Boolean = WatchLoan.onMessage(data)

    /** An action of the watch's own screens (`EventData.Action...`) while the engine runs: the engine answers it. */
    fun onAction(data: EventData) {
        graph?.takeIf { started }?.engineLoanHost?.onAction(data)
    }

    /**
     * New readings from the watch's own G7 (companion). Kept only while the engine runs. The sensor sends its last
     * hours again at each connection: a reading the engine has already is left out, and only a newer one makes the
     * keep alive and the watch faces run.
     */
    fun onGlucose(readings: List<GV>) {
        if (!started) return
        val graph = graph ?: return
        graph.appScope.launch {
            readingMutex.withLock {
                val new = readings.filter { stored.add(it.timestamp) }
                while (stored.size > MAX_STORED) stored.remove(stored.first())
                if (new.isEmpty()) return@withLock
                graph.watchG7Source.store(new)
                val newest = new.maxOf { it.timestamp }
                if (newest <= newestReading) return@withLock
                newestReading = newest
                graph.engineLoanHost.onReading()
                graph.engineKeepAlive.onReading()
            }
        }
    }

    private val readingMutex = Mutex()
    private val stored = LinkedHashSet<Long>()
    private var newestReading = 0L

    /** The alarm of the keep alive: no CGM reading for a while (see [EngineKeepAlive]). */
    fun onKeepAliveAlarm() {
        if (!started) return
        graph?.engineKeepAlive?.onAlarm()
    }

    /** How the watch is doing, for its screen. Null while the engine does not run. */
    suspend fun status(): LoanWatchStatus? = graph?.takeIf { started }?.engineLoanHost?.status()

    // WatchLoan.Engine

    override fun keepGrant(text: String): Boolean = try {
        val file = pendingGrantFile()
        file.parentFile?.mkdirs()
        file.writeText(text)
        true
    } catch (e: IOException) {
        log.error(LTag.PUMP, "AAPS on watch: the grant could not be kept", e)
        false
    }

    override fun dropGrant() {
        pendingGrantFile().delete()
    }

    override fun startFromGrant(epoch: Long) {
        if (graph != null) {
            restartApp("a grant arrived while the engine ran")
            return
        }
        val grant = pendingGrant()
        dropGrant()
        if (grant != null) startEngine(grant) else WatchLoan.onTakeFailed(epoch)
    }

    override fun releaseAndHandBack(epoch: Long) {
        val graph = graph?.takeIf { started }
        if (graph == null) {
            WatchLoan.onReleaseFailed(epoch, LoanRefusal.RELEASE_FAILED)
            return
        }
        graph.engineLoanHost.releaseAndHandBack(epoch)
    }

    override fun sendRecords() {
        graph?.takeIf { started }?.engineLoanHost?.sendRecords()
    }

    override fun onPhoneReading(reading: EventData.LoanPhoneReading) {
        graph?.takeIf { started }?.engineLoanHost?.onPhoneReading(reading)
    }

    override fun onCommand(command: EventData.LoanCommand) {
        graph?.takeIf { started }?.engineLoanHost?.onCommand(command)
    }

    override fun onRecordsAcked(sequence: Long) {
        graph?.takeIf { started }?.engineLoanHost?.onRecordsAcked(sequence)
    }

    /** The engine stops with the app process, which restarts at once without it. */
    override fun stop() {
        val graph = graph ?: return
        graph.appScope.launch {
            WorkManager.getInstance(context).cancelAllWork()
            EngineKeepAlive.cancel(context)
            delay(STOP_RESTART_DELAY_MS)
            restartApp("the loan ended")
        }
    }

    // Start

    private fun pendingGrantFile() = File(context.filesDir, PENDING_GRANT)

    private fun stateFile() = context.getSharedPreferences(EngineConfig.STATE_FILE, Context.MODE_PRIVATE)

    private fun pendingGrant(): LoanGrant? = pendingGrantFile().takeIf { it.exists() }?.let { file ->
        try {
            LoanData.decodeGrant(file.readText())
        } catch (e: IOException) {
            log.error(LTag.PUMP, "AAPS on watch: the grant could not be read", e)
            null
        }
    }

    /** Starts the engine from a grant: an empty database, the phone's history and settings, then the pump session. */
    private fun startEngine(grant: LoanGrant) {
        stateFile().edit()
            .putBoolean(EngineConfig.ENGINEERING_MODE_KEY, grant.engineeringMode)
            .putString(KEY_DRIVER, grant.driver.name)
            .commit()
        // Before anything opens them: what an earlier loan left there does not belong to this one. The settings of the
        // grant are merged into the engine's, so an old value the phone no longer has would stay.
        context.getSharedPreferences(EngineBindings.PREFERENCES_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        val database = context.getDatabasePath(DATABASE_FILE)
        listOf("", "-wal", "-shm", "-journal").forEach { File(database.path + it).delete() }
        start(grant.epoch, grant.history) { graph -> graph.startEngine(grant.driver, grant) }
    }

    /** The watch holds the pump, or gives it back, after a restart: the engine carries on from its own files. */
    private fun resumeEngine() {
        val epoch = WatchLoan.state.value.knownEpoch
        val driver = PumpHandover.Driver.entries.firstOrNull { it.name == stateFile().getString(KEY_DRIVER, null) }
        if (driver == null) {
            log.error(LTag.PUMP, "AAPS on watch: the watch holds a loan but does not know its pump")
            WatchLoan.onTakeFailed(epoch)
            return
        }
        start(epoch, history = null) { graph ->
            val started = graph.startEngine(driver, grant = null)
            if (started) WatchLoan.checkResume(graph.engineLoanHost.lastGoodLoopAt)
            started
        }
    }

    /** Starts the engine once, as `MainApp` starts the phone. [history] is set right after a grant. */
    private fun start(epoch: Long, history: LoanRecordBatch?, startEngine: suspend (EngineGraph) -> Boolean) {
        val graph = graph()
        graph.appScope.launch {
            // The engine must never take the watch app down: a failure is logged and the loan told
            try {
                startMutex.withLock {
                    if (!started) {
                        if (!startEngine(graph)) {
                            graph.aapsLogger.error(LTag.CORE, "Engine: the pump could not be taken")
                            WatchLoan.onTakeFailed(epoch)
                            return@launch
                        }
                        started = true
                    }
                }
                graph.engineLoanHost.start(epoch, history)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                graph.aapsLogger.error(LTag.CORE, "Engine: start failed", e)
                WatchLoan.onTakeFailed(epoch)
            }
        }
    }

    /** Stops the app process and starts it again a moment later (the alarm brings it back). */
    private fun restartApp(reason: String) {
        log.info(LTag.CORE, "Restarting the watch app: $reason")
        val intent = PendingIntent.getBroadcast(context, 0, Intent(context, EngineRestartReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)
        context.getSystemService(AlarmManager::class.java)
            .wakeAt(System.currentTimeMillis() + RESTART_DELAY_MS, intent)
        Process.killProcess(Process.myPid())
    }

    /** The creator of an engine worker, for [EngineWorkerFactory]. Null when the engine does not run. */
    fun workerCreator(className: String): MetroWorkerCreator? {
        if (graph == null && !WatchLoan.needsEngine) return null
        return graph().workerCreators.entries.firstOrNull { it.key.java.name == className }?.value
    }

    /** Fills the fields of an engine class that Android built (screen, service, receiver, worker). */
    @Suppress("UNCHECKED_CAST")
    fun injectMembers(target: Any): Boolean {
        val injector = graph().contributedMemberInjectors[target::class] ?: return false
        (injector as MembersInjector<Any>).injectMembers(target)
        return true
    }

    @Synchronized
    private fun graph(): EngineGraph = graph ?: createGraphFactory<EngineGraph.Factory>()
        .create(
            appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            context = context,
            memberInjector = memberInjector,
            databaseConfig = DatabaseConfig(inMemory = false, fileName = DATABASE_FILE),
            buildInfo = buildInfo,
            companion = companion,
            coreObjects = CoreObjectsGraph
        )
        .also { graph = it }

    /** Its own database file, so it is never taken for anything else on the watch. */
    private const val DATABASE_FILE = "aaps_engine.db"

    private const val PENDING_GRANT = "handover/pending_grant.json"
    private const val KEY_DRIVER = "loan_driver"
    private const val RESTART_DELAY_MS = 2_000L
    private const val STOP_RESTART_DELAY_MS = 5_000L

    /** The sensor sends 3 hours of readings, 36. */
    private const val MAX_STORED = 200

    private val startMutex = Mutex()
    @Volatile private var started = false
}
