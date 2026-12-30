package app.aaps.wear.alarm

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.wear.di.WearScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn

/**
 * A vibration of an exact length for a glucose alarm. It is marked as an alarm, which the silent mode of the watch does
 * not block, and runs at full strength where the watch lets us set it. A notification that comes with it must be on a
 * channel that does not vibrate.
 *
 * Adapted from `CgmAlarmWear` in nightscout/AndroidAPS pull request 5397 by t1dude (commit
 * `bec1b16ba20`), see the NOTICE file of this module.
 */
@SingleIn(WearScope::class)
@Inject
class AlarmVibration(
    private val context: Context,
    private val aapsLogger: AAPSLogger
) {

    private val vibrator: Vibrator? get() = context.getSystemService(Vibrator::class.java)

    fun start(seconds: Int, urgent: Boolean) {
        val vibrator = vibrator ?: return
        if (seconds <= 0 || !vibrator.hasVibrator()) return
        val timings = pattern(seconds, urgent)
        // Full strength. Without amplitudes the watch uses its default strength, and a low at night
        // has to wake the wearer.
        val effect =
            if (vibrator.hasAmplitudeControl()) VibrationEffect.createWaveform(timings, amplitudes(timings), -1)
            else VibrationEffect.createWaveform(timings, -1)
        try {
            // USAGE_ALARM: the silent mode of the watch does not block an alarm vibration. The watch app
            // runs from Android 11, and VibrationAttributes exists only from Android 13, so older
            // watches mark the alarm with AudioAttributes. Without this, the call failed there and the
            // alarm did not vibrate at all.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
            else
                @Suppress("DEPRECATION")
                vibrator.vibrate(effect, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
        } catch (e: Exception) {
            aapsLogger.error(LTag.WEAR, "Alarm vibration failed", e)
        }
    }

    fun stop() {
        vibrator?.cancel()
    }

    companion object {

        /** The strongest amplitude [VibrationEffect.createWaveform] accepts (its range is 1..255). */
        const val MAX_AMPLITUDE = 255

        /**
         * On and off pulses (ms) that fill [seconds]: long pulses for urgent alarms, shorter ones
         * otherwise. Starts at once (the first value is the wait before the first pulse).
         */
        fun pattern(seconds: Int, urgent: Boolean): LongArray {
            val on = if (urgent) 900L else 600L
            val off = if (urgent) 300L else 400L
            val total = seconds * 1000L
            val timings = mutableListOf(0L)
            var used = 0L
            while (used < total) {
                val pulse = minOf(on, total - used)
                timings += pulse
                used += pulse
                if (used < total) {
                    timings += off
                    used += off
                }
            }
            return timings.toLongArray()
        }

        /** Full strength for each pulse in [timings] (odd positions), off for the gaps. */
        fun amplitudes(timings: LongArray): IntArray = IntArray(timings.size) { if (it % 2 == 1) MAX_AMPLITUDE else 0 }
    }
}
