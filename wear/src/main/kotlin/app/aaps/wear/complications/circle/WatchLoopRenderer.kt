package app.aaps.wear.complications.circle

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import androidx.annotation.ColorInt
import androidx.core.graphics.createBitmap
import app.aaps.core.interfaces.rx.weardata.LoopStatusData
import app.aaps.wear.handover.WatchLooping

/**
 * The watch symbol of the overview face, beside the running-mode arrow: this watch does the looping (AAPS on watch).
 * It has the colour of the arrow, and is amber with an exclamation mark when the watch should loop and does not.
 * All sizes are in units of the face.
 */
internal object WatchLoopRenderer {

    /** The size of the slot (`MODE_W`, `MODE_H` in the generator) */
    const val WIDTH = 100f
    const val HEIGHT = 152f

    @ColorInt const val LATE_COLOR = 0xFFFFB300.toInt()

    /** The middle of the symbol in the slot, left of the arrow */
    private const val MIDDLE_X = 20f
    private const val MIDDLE_Y = 74f
    private const val CASE_RADIUS = 14.4f
    private const val LINE = 3.6f

    /** The colour of the symbol, null for no symbol. Grey while the running mode is not known, as there is no arrow then. */
    @ColorInt fun color(looping: WatchLooping, mode: LoopStatusData.LoopMode): Int? = when (looping) {
        WatchLooping.OFF     -> null
        WatchLooping.LOOPING -> mode.arrow()?.color ?: GlucoseCircleRenderer.MUTED
        WatchLooping.LATE    -> LATE_COLOR
    }

    /** The picture for a screen [screenWidthPx] wide, [faceWidth] units across. Empty without a symbol. */
    fun render(screenWidthPx: Int, faceWidth: Float, looping: WatchLooping, mode: LoopStatusData.LoopMode): Bitmap {
        val unit = screenWidthPx / faceWidth
        val bitmap = createBitmap((WIDTH * unit).toInt(), (HEIGHT * unit).toInt())
        val color = color(looping, mode) ?: return bitmap
        val canvas = Canvas(bitmap)
        canvas.scale(unit, unit)
        canvas.translate(MIDDLE_X, MIDDLE_Y)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = LINE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        // The strap over and under the case
        for (side in listOf(-1f, 1f)) canvas.drawPath(polygon(-7.2f to 14.4f * side, -5.4f to 22.8f * side, 5.4f to 22.8f * side, 7.2f to 14.4f * side), fill)
        canvas.drawCircle(0f, 0f, CASE_RADIUS, line)
        if (looping == WatchLooping.LATE) {
            canvas.drawLine(0f, -7.4f, 0f, 1.6f, line)
            canvas.drawCircle(0f, 7.6f, 2.4f, fill)
        } else {
            canvas.drawLine(0f, -6.6f, 0f, 0.6f, line)
            canvas.drawLine(0f, 0.6f, 5.2f, 4.2f, line)
        }
        return bitmap
    }

    private fun polygon(vararg points: Pair<Float, Float>) = Path().apply {
        points.forEachIndexed { index, (x, y) -> if (index == 0) moveTo(x, y) else lineTo(x, y) }
        close()
    }
}
