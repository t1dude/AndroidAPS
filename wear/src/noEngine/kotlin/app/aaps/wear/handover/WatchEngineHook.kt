package app.aaps.wear.handover

import android.content.Context
import android.content.Intent
import androidx.work.WorkerFactory
import app.aaps.core.data.model.GV
import app.aaps.core.interfaces.di.MetroMemberInjector
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.rx.weardata.EventData

/** No AAPS engine in this flavour: only the full watch app has one (see src/full). */
@Suppress("UNUSED_PARAMETER")
object WatchEngineHook {

    fun install(context: Context, memberInjector: MetroMemberInjector, rxBus: RxBus, aapsLogger: AAPSLogger, isBatteryRestricted: () -> Boolean) = Unit

    fun injectMembers(target: Any): Boolean = false

    /** No workers of its own: WorkManager builds whatever comes itself. */
    fun workerFactory(): WorkerFactory? = null

    fun onGlucose(reading: GV) = Unit

    fun isEngineRunning(): Boolean = false

    fun looping(now: Long): WatchLooping = WatchLooping.OFF

    /** The watch's messages go to the phone. */
    fun routesToEngine(data: EventData): Boolean = false

    /** The phone's data is always shown. */
    fun dropsPhoneData(data: EventData): Boolean = false

    val hasEngine: Boolean = false

    fun menuLabel(context: Context): String? = null

    fun screenIntent(context: Context): Intent? = null
}
