package app.aaps.wear.engine

import app.aaps.core.data.plugin.PluginType
import app.aaps.core.interfaces.handover.HandoverSnapshot
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.maintenance.Prefs
import app.aaps.core.interfaces.plugin.PluginBase
import app.aaps.core.interfaces.rx.events.EventAppInitialized
import app.aaps.core.keys.BooleanComposedKey
import app.aaps.core.keys.LongNonKey
import app.aaps.core.keys.StringNonKey
import app.aaps.core.interfaces.handover.PumpHandover
import app.aaps.wear.engine.di.EngineGraph
import app.aaps.wear.engine.di.EngineStringOwners
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withTimeoutOrNull

/** As on the phone: a plugin that will not start must not hold the engine up for ever. */
private const val PLUGIN_START_WAIT_MS = 60_000L

/**
 * Starts the engine, as `MainApp` starts the phone: the plugin list without what the watch does not run, the
 * phone's [settings] if a grant brought them (keeping the engine's own pump), the phone's [pumpIdentity], the
 * engine's pump ([driver], see [selectPump]) with the [pumpSession] of the grant, the plugins the settings enable,
 * then the running mode check. Called once per process by `WatchEngine`; kept here so a test can run the same start
 * on a graph of its own.
 *
 * Without a [pumpSession] (a restart while the watch holds the pump) the driver goes on from its own saved state.
 * Returns false when the pump session could not be taken: then the engine sends nothing to the pump.
 *
 * The running mode is the phone's, from the grant: closed loop or LGS, the phone refuses a start in any other.
 */
internal suspend fun EngineGraph.startEngine(
    settings: Map<String, String>?,
    driver: PumpHandover.Driver,
    pumpSession: String? = null,
    pumpIdentity: HandoverSnapshot.PumpIdentity? = null
): Boolean {
    EngineStringOwners.registerAll()
    resourceHelperImpl.start()
    val (plugins, problems) = mergePlugins(
        listOf(
            "Metro" to contributedPlugins,
            "Metro @APS" to contributedApsPlugins,
            "Metro @PumpDriver" to contributedPumpDriverPlugins,
            "Metro @NotNSClient" to contributedNotNsClientPlugins
        )
    )
    problems.forEach { aapsLogger.error(LTag.CORE, "Engine plugin list: $it") }
    pluginStore.plugins = EnginePlugins.forWatch(plugins)
    // After the plugin list, which the import reads to find each setting's key; before the plugins start,
    // so they start with the phone's choices
    if (settings != null) {
        val outcome = preferenceImportApplier.apply(Prefs(settings, emptyMap()), keepPumpSettings = true)
        aapsLogger.info(LTag.CORE, "Engine: phone settings applied: $outcome")
        engineLog.note("Engine: ${settings.size} phone settings taken in")
        takePumpIdentity(pumpIdentity)
    }
    val pump = selectPump(driver) ?: return false
    // Before the plugins start, so the driver starts with its pump
    if (pumpSession != null && !pump.take(pumpSession)) {
        engineLog.note("Engine: the $driver session could not be taken")
        return false
    }
    val pluginsStarted = configBuilder.initialize()
    if (withTimeoutOrNull(PLUGIN_START_WAIT_MS) { pluginsStarted.joinAll() } == null)
        aapsLogger.warn(LTag.CORE, "Engine: plugins did not finish starting within $PLUGIN_START_WAIT_MS ms")
    runningModeExpiryScheduler.start()
    // Before the mode check: there is no profile until init has completed (ProfileFunction). Nothing runs the
    // loop before EventAppInitialized: the engine takes readings only after this start.
    config.initCompleted()
    runningModeReconciler.start()
    rxBus.send(EventAppInitialized())
    aapsLogger.info(LTag.CORE, "Engine started with ${pluginStore.plugins.size} plugins")
    // A line for the log only: it must never stop the start
    val glucose = runCatching { activePlugin.activeBgSource.javaClass.simpleName }.getOrDefault("none")
    engineLog.note("Engine started: ${pluginStore.plugins.count { it.isEnabled() }} of ${pluginStore.plugins.size} plugins on, pump $driver, glucose $glucose, mode ${loop.runningMode()}")
    engineReporter.start()
    // As MainApp does on the phone: the pump gets the running profile, its status is read, the pump
    // unreachable alarm is checked. On every CGM reading and from an alarm, not WorkManager (see EngineKeepAlive).
    engineKeepAlive.start()
    return true
}

/**
 * The pump AAPS takes records from is the phone's (see [HandoverSnapshot.PumpIdentity]), whatever an earlier run
 * registered. Without one from the phone none is registered, so the pump's first record registers it.
 */
private fun EngineGraph.takePumpIdentity(identity: HandoverSnapshot.PumpIdentity?) {
    if (identity == null) {
        preferences.remove(StringNonKey.ActivePumpType)
        preferences.remove(StringNonKey.ActivePumpSerialNumber)
        preferences.remove(LongNonKey.ActivePumpChangeTimestamp)
        engineLog.note("Engine: the phone sent no pump identity, the pump's first record registers it")
        return
    }
    preferences.put(StringNonKey.ActivePumpType, identity.type)
    preferences.put(StringNonKey.ActivePumpSerialNumber, identity.serial)
    preferences.put(LongNonKey.ActivePumpChangeTimestamp, identity.since)
    engineLog.note("Engine: records taken from ${identity.type} ${identity.serial}, as on the phone")
}

/**
 * The engine's pump: the driver the grant names, and only that one, set in the config builder's own settings
 * before the plugins start, whatever the phone's settings or an earlier run left there. Null when this watch app
 * has no such driver.
 */
private fun EngineGraph.selectPump(driver: PumpHandover.Driver): PumpHandover? {
    val chosen = pluginStore.plugins.firstOrNull { it.getType() == PluginType.PUMP && (it as? PumpHandover)?.handoverDriver == driver }
    if (chosen == null) {
        aapsLogger.error(LTag.CORE, "Engine: no $driver driver in this watch app")
        return null
    }
    pluginStore.plugins.filter { it.getType() == PluginType.PUMP }.forEach { plugin ->
        preferences.put(BooleanComposedKey.ConfigBuilderEnabled, "${PluginType.PUMP.name}_${plugin::class.simpleName}", value = plugin === chosen)
    }
    aapsLogger.info(LTag.CORE, "Engine: pump ${chosen::class.simpleName}")
    return chosen as PumpHandover
}

/** The plugin buckets in display order, as `mergePlugins` in `:app` merges them. A clash is reported, not hidden. */
internal fun mergePlugins(sources: List<Pair<String, Map<Int, PluginBase>>>): Pair<List<PluginBase>, List<String>> {
    val problems = mutableListOf<String>()
    val merged = LinkedHashMap<Int, PluginBase>()
    val owner = mutableMapOf<Int, String>()
    for ((name, plugins) in sources) {
        for ((key, plugin) in plugins) {
            owner[key]?.let { problems += "order key $key used by both $it and $name (${plugin.javaClass.simpleName})" }
            merged[key] = plugin
            owner[key] = name
        }
    }
    return merged.toList().sortedBy { it.first }.map { it.second } to problems
}
