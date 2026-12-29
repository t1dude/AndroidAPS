package app.aaps.wear.complications.circle

import android.app.PendingIntent
import android.graphics.drawable.Icon
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.SmallImage
import androidx.wear.watchface.complications.data.SmallImageComplicationData
import androidx.wear.watchface.complications.data.SmallImageType
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.rx.weardata.LoopStatusData
import app.aaps.wear.R
import app.aaps.wear.complications.ComplicationAction
import app.aaps.wear.complications.ModernBaseComplicationProviderService
import app.aaps.wear.complications.OverviewFace
import app.aaps.wear.complications.appearance
import app.aaps.wear.handover.WatchEngineHook
import app.aaps.wear.handover.WatchLooping
import app.aaps.wear.data.ComplicationData as ComplicationStore

/**
 * The left of the overview face's circle: a tap on the running-mode arrow opens the running mode, and beside the arrow
 * is the watch symbol while this watch does the looping ([WatchLoopRenderer]). Without the symbol the picture is empty
 * and only takes the taps. One slot for both, as a face has 8 slots at most.
 *
 * Made for that face, so it is HIDDEN in the manifest. `GlucoseCircleUpdater` asks for a new picture when the
 * state of the loop changes: no data comes when the watch stops to loop.
 */
class WatchLoopComplication : ModernBaseComplicationProviderService() {

    override fun buildComplicationData(type: ComplicationType, data: ComplicationStore, complicationPendingIntent: PendingIntent): ComplicationData? =
        build(type, data.statusData.loopMode, complicationPendingIntent)

    /** Without new data for some time the mode is not known, but whether this watch loops is. */
    override fun buildNoSyncComplicationData(type: ComplicationType, data: ComplicationStore, complicationPendingIntent: PendingIntent): ComplicationData? =
        build(type, LoopStatusData.LoopMode.UNKNOWN, complicationPendingIntent)

    private fun build(type: ComplicationType, mode: LoopStatusData.LoopMode, complicationPendingIntent: PendingIntent): ComplicationData? {
        if (type != ComplicationType.SMALL_IMAGE) {
            aapsLogger.warn(LTag.WEAR, "WatchLoopComplication unexpected type: $type")
            return null
        }
        val looping = WatchEngineHook.looping(System.currentTimeMillis())
        val description = getString(
            when (looping) {
                WatchLooping.OFF     -> mode.appearance().fullLabelRes
                WatchLooping.LOOPING -> R.string.watch_loop_running
                WatchLooping.LATE    -> R.string.watch_loop_late
            }
        )
        val picture = WatchLoopRenderer.render(resources.displayMetrics.widthPixels, OverviewFace.WIDTH, looping, mode)
        return SmallImageComplicationData.Builder(
            smallImage = SmallImage.Builder(image = Icon.createWithBitmap(picture), type = SmallImageType.PHOTO).build(),
            contentDescription = PlainComplicationText.Builder(text = description).build()
        )
            .setTapAction(complicationPendingIntent)
            .build()
    }

    override fun getComplicationAction(): ComplicationAction = ComplicationAction.RUNNING_MODE

    override fun getProviderCanonicalName(): String = WatchLoopComplication::class.java.canonicalName!!
}
