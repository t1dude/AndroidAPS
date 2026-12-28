package app.aaps.database.transactions

import app.aaps.database.entities.Bolus
import app.aaps.database.entities.BolusCalculatorResult
import app.aaps.database.entities.Carbs
import app.aaps.database.entities.EffectiveProfileSwitch
import app.aaps.database.entities.ExtendedBolus
import app.aaps.database.entities.GlucoseValue
import app.aaps.database.entities.ProfileSwitch
import app.aaps.database.entities.RunningMode
import app.aaps.database.entities.TemporaryBasal
import app.aaps.database.entities.TemporaryTarget
import app.aaps.database.entities.TherapyEvent

/**
 * Stores records with the ids they have on another device, for a database that has no records yet. An id that is
 * already used, or 0, fails the whole transaction.
 */
class ImportRecordsTransaction(
    private val glucoseValues: List<GlucoseValue>,
    private val boluses: List<Bolus>,
    private val carbs: List<Carbs>,
    private val temporaryBasals: List<TemporaryBasal>,
    private val extendedBoluses: List<ExtendedBolus>,
    private val temporaryTargets: List<TemporaryTarget>,
    private val profileSwitches: List<ProfileSwitch>,
    private val effectiveProfileSwitches: List<EffectiveProfileSwitch>,
    private val runningModes: List<RunningMode>,
    private val therapyEvents: List<TherapyEvent>,
    private val bolusCalculatorResults: List<BolusCalculatorResult>
) : Transaction<Unit>() {

    override suspend fun run() {
        glucoseValues.forEach { require(it.id > 0L); database.glucoseValueDao.insert(it) }
        boluses.forEach { require(it.id > 0L); database.bolusDao.insert(it) }
        carbs.forEach { require(it.id > 0L); database.carbsDao.insert(it) }
        temporaryBasals.forEach { require(it.id > 0L); database.temporaryBasalDao.insert(it) }
        extendedBoluses.forEach { require(it.id > 0L); database.extendedBolusDao.insert(it) }
        temporaryTargets.forEach { require(it.id > 0L); database.temporaryTargetDao.insert(it) }
        profileSwitches.forEach { require(it.id > 0L); database.profileSwitchDao.insert(it) }
        effectiveProfileSwitches.forEach { require(it.id > 0L); database.effectiveProfileSwitchDao.insert(it) }
        runningModes.forEach { require(it.id > 0L); database.runningModeDao.insert(it) }
        therapyEvents.forEach { require(it.id > 0L); database.therapyEventDao.insert(it) }
        bolusCalculatorResults.forEach { require(it.id > 0L); database.bolusCalculatorResultDao.insert(it) }
    }
}
