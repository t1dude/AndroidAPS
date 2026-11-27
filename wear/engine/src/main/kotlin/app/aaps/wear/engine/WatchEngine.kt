package app.aaps.wear.engine

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Process
import android.util.Log
import androidx.work.WorkManager
import app.aaps.core.data.model.GV
import app.aaps.core.interfaces.di.MetroMemberInjector
import app.aaps.core.interfaces.handover.HandoverSnapshot
import app.aaps.core.interfaces.handover.LoanFiles
import app.aaps.core.interfaces.handover.LoanRefusal
import app.aaps.core.interfaces.handover.LoanWatchStatus
import app.aaps.core.interfaces.handover.PumpHandover
import app.aaps.core.interfaces.handover.WatchLoanState
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.rx.weardata.EventData
import app.aaps.core.objects.di.CoreObjectsGraph
import app.aaps.core.objects.workflow.MetroWorkerCreator
import app.aaps.database.DATABASE_VERSION
import app.aaps.database.di.DatabaseConfig
import app.aaps.wear.engine.di.EngineGraph
import app.aaps.wear.engine.loan.LoanSnapshotIds
import app.aaps.wear.engine.loan.LoanWatchActivity
import app.aaps.wear.engine.loan.WatchLoan
import dev.zacsweers.metro.MembersInjector
import dev.zacsweers.metro.createGraphFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.zip.ZipInputStream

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

    @Volatile private var graph: EngineGraph? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Called once by the companion at app start. Builds nothing unless the watch holds the pump. */
    fun install(context: Context, memberInjector: MetroMemberInjector, buildInfo: EngineBuildInfo, companion: CompanionLink, lastOwnReadingAt: () -> Long?) {
        this.context = context.applicationContext
        this.memberInjector = memberInjector
        this.buildInfo = buildInfo
        this.companion = companion
        WatchLoan.install(this.context, buildInfo.versionName, companion::sendToPhone, this, lastOwnReadingAt)
        // A grant came while the engine ran, and the app restarted for it: start from it
        val grant = importPendingGrant()
        when {
            grant != null          -> startEngine(grant)
            WatchLoan.needsEngine  -> resumeEngine()
            else                   -> {
                WorkManager.getInstance(this.context).cancelAllWork()
                EngineKeepAlive.cancel(this.context)
            }
        }
    }

    /** True while the engine runs: the companion then sends the watch's actions to it, not to the phone. */
    fun isRunning(): Boolean = started

    /** The engine's screen, for the companion's menu. */
    fun screenIntent(context: Context): Intent = Intent(context, LoanWatchActivity::class.java)

    /** A message from the phone that is the loan's business. False when it is not. */
    fun onMessageFromPhone(data: EventData): Boolean = WatchLoan.onMessage(data)

    /** The handover snapshot channel brought a file: a grant, checked by the loan first. */
    fun onSnapshot(received: File) {
        scope.launch { if (!WatchLoan.onGrant(received)) received.delete() }
    }

    /** An action of the watch's own screens (`EventData.Action...`) while the engine runs: the engine answers it. */
    fun onAction(data: EventData) {
        graph?.takeIf { started }?.engineLoanHost?.onAction(data)
    }

    /** New readings from the watch's own G7 (companion). Kept only while the engine runs. */
    fun onGlucose(readings: List<GV>) {
        if (!started) return
        val graph = graph
        graph?.appScope?.launch {
            graph.watchG7Source.store(readings)
            readings.maxByOrNull { it.timestamp }?.let { graph.engineReporter.onReadingStored(it.timestamp, it.value) }
            graph.engineLoanHost.onReading()
            graph.engineKeepAlive.onReading()
        }
    }

    /** The alarm of the keep alive: no CGM reading for a while (see [EngineKeepAlive]). */
    fun onKeepAliveAlarm() {
        if (!started) return
        graph?.engineKeepAlive?.onAlarm()
    }

    /** How the watch is doing, for its screen. Null while the engine does not run. */
    suspend fun status(): LoanWatchStatus? = graph?.takeIf { started }?.engineLoanHost?.status()

    /** Sends the engine's log to the phone. */
    suspend fun sendLog(): Boolean = graph?.engineLog?.sendToPhone() ?: false

    // WatchLoan.Engine

    override fun startFromGrant(file: File, epoch: Long) {
        val pending = pendingGrantFile()
        pending.parentFile?.mkdirs()
        pending.delete()
        if (!file.renameTo(pending)) {
            file.copyTo(pending, overwrite = true)
            file.delete()
        }
        if (graph != null) restartApp("a grant arrived while the engine ran")
        else importPendingGrant()?.let { startEngine(it) } ?: WatchLoan.onTakeFailed(epoch)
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

    override fun onRecordsAcked(sequence: Long) {
        graph?.takeIf { started }?.engineLoanHost?.onRecordsAcked(sequence)
    }

    /** The engine stops with the app process, which restarts at once without it. The log goes to the phone first. */
    override fun stop() {
        val graph = graph ?: return
        graph.appScope.launch {
            runCatching { graph.engineLog.sendToPhone() }
            WorkManager.getInstance(context).cancelAllWork()
            EngineKeepAlive.cancel(context)
            delay(STOP_RESTART_DELAY_MS)
            restartApp("the loan ended")
        }
    }

    // Start

    private class Grant(val epoch: Long, val settings: Map<String, String>, val pumpSession: String, val driver: PumpHandover.Driver, val pumpIdentity: HandoverSnapshot.PumpIdentity?)

    private fun pendingGrantFile() = File(context.filesDir, PENDING_GRANT)

    private fun stateFile() = context.getSharedPreferences(EngineConfig.STATE_FILE, Context.MODE_PRIVATE)

    /**
     * Unpacks a waiting grant: its database becomes the engine's database (before anything opens it), its settings,
     * pump session and driver are returned for the start. A grant of another database version is refused: the
     * engine could not open it (the watch checked this already, see [WatchLoan.onGrant]).
     */
    private fun importPendingGrant(): Grant? {
        val file = pendingGrantFile()
        if (!file.exists()) return null
        try {
            val entries = mutableMapOf<String, ByteArray>()
            ZipInputStream(file.inputStream().buffered()).use { zip ->
                generateSequence { zip.nextEntry }.forEach { entries[it.name] = zip.readBytes() }
            }
            val manifest = HandoverSnapshot.decodeLines(entries[HandoverSnapshot.MANIFEST]?.decodeToString().orEmpty())
            if (manifest[HandoverSnapshot.KEY_DATABASE_VERSION]?.toIntOrNull() != DATABASE_VERSION) return null
            val database = entries[HandoverSnapshot.DATABASE] ?: return null
            val driver = PumpHandover.Driver.entries.firstOrNull { it.name == manifest[LoanFiles.KEY_DRIVER] } ?: return null
            val epoch = manifest[LoanFiles.KEY_EPOCH]?.toLongOrNull() ?: return null
            val engineeringMode = manifest[HandoverSnapshot.KEY_ENGINEERING_MODE].toBoolean()
            stateFile().edit()
                .putBoolean(EngineConfig.ENGINEERING_MODE_KEY, engineeringMode)
                .putString(KEY_DRIVER, driver.name)
                .putLong(KEY_EPOCH, epoch)
                .commit()
            val target = context.getDatabasePath(DATABASE_FILE)
            target.parentFile?.mkdirs()
            listOf("", "-wal", "-shm", "-journal").forEach { File(target.path + it).delete() }
            target.writeBytes(database)
            LoanSnapshotIds.store(context, target)
            Log.i(TAG, "AAPS on watch: grant of loan $epoch taken in, database ${database.size / 1024} KB, pump $driver")
            return Grant(
                epoch = epoch,
                settings = HandoverSnapshot.decodeLines(entries[HandoverSnapshot.SETTINGS]?.decodeToString().orEmpty()),
                pumpSession = entries[HandoverSnapshot.PUMP_SESSION]?.decodeToString().orEmpty(),
                driver = driver,
                pumpIdentity = HandoverSnapshot.PumpIdentity.of(manifest)
            )
        } catch (e: Exception) {
            Log.e(TAG, "AAPS on watch: the grant could not be read", e)
            return null
        } finally {
            file.delete()
        }
    }

    /** Starts the engine from a grant: the phone's settings, then the pump session, before the plugins start. */
    private fun startEngine(grant: Grant) {
        start(newLoanEpoch = grant.epoch) { graph ->
            graph.startEngine(grant.settings, grant.driver, grant.pumpSession, grant.pumpIdentity)
        }
    }

    /** The watch holds the pump, or gives it back, after a restart: the engine carries on from its own files. */
    private fun resumeEngine() {
        val driver = PumpHandover.Driver.entries.firstOrNull { it.name == stateFile().getString(KEY_DRIVER, null) }
        if (driver == null) {
            Log.e(TAG, "AAPS on watch: the watch holds a loan but does not know its pump")
            return
        }
        start(newLoanEpoch = null) { graph ->
            val started = graph.startEngine(settings = null, driver = driver, pumpSession = null, pumpIdentity = null)
            if (started) WatchLoan.checkResume(graph.engineLoanHost.lastGoodLoopAt)
            started
        }
    }

    /** Starts the engine once, as `MainApp` starts the phone. [newLoanEpoch] is set right after a grant. */
    private fun start(newLoanEpoch: Long?, startEngine: suspend (EngineGraph) -> Boolean) {
        val graph = graph()
        graph.appScope.launch {
            // The engine must never take the watch app down: a failure is logged and the loan told
            try {
                startMutex.withLock {
                    if (!started) {
                        if (!startEngine(graph)) {
                            graph.engineLog.note("The pump could not be taken")
                            newLoanEpoch?.let { WatchLoan.onTakeFailed(it) }
                            return@launch
                        }
                        started = true
                    }
                }
                val epoch = (WatchLoan.state.value as? WatchLoanState.Holding)?.epoch ?: (WatchLoan.state.value as? WatchLoanState.Returning)?.epoch
                    ?: stateFile().getLong(KEY_EPOCH, 0L)
                graph.engineLoanHost.start(epoch, newLoan = newLoanEpoch != null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                graph.aapsLogger.error(LTag.CORE, "Engine: start failed", e)
                runCatching { graph.engineLog.note("Engine: start failed: ${e.javaClass.simpleName} ${e.message}") }
                newLoanEpoch?.let { WatchLoan.onTakeFailed(it) }
            }
        }
    }

    /** Stops the app process and starts it again a moment later (the alarm brings it back). */
    private fun restartApp(reason: String) {
        Log.i(TAG, "Restarting the watch app: $reason")
        val intent = PendingIntent.getBroadcast(context, 0, Intent(context, EngineRestartReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)
        context.getSystemService(AlarmManager::class.java)
            .setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + RESTART_DELAY_MS, intent)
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

    private const val PENDING_GRANT = "handover/pending_grant.zip"
    private const val KEY_DRIVER = "loan_driver"
    private const val KEY_EPOCH = "loan_epoch"
    private const val RESTART_DELAY_MS = 2_000L
    private const val STOP_RESTART_DELAY_MS = 5_000L
    private const val TAG = "AAPS-Engine"

    private val startMutex = Mutex()
    @Volatile private var started = false
}
