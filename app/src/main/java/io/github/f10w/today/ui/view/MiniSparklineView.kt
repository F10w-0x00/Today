package io.github.f10w.today.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.google.android.material.color.MaterialColors
import io.github.f10w.today.R
import java.time.LocalTime

/**
 * Ultra-lightweight 12-bar (2-hour bucket) micro-rhythm sparkline for Bento glance cards.
 */
class MiniSparklineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val dp = resources.displayMetrics.density
    private val buckets = LongArray(12)
    private var activeBucket: Int = -1

    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pastPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val idlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    init {
        val primary = MaterialColors.getColor(
            this,
            androidx.appcompat.R.attr.colorPrimary,
            ContextCompat.getColor(context, R.color.seed_primary)
        )
        val onSurface = MaterialColors.getColor(
            this,
            com.google.android.material.R.attr.colorOnSurface,
            0xFF6D788A.toInt()
        )
        activePaint.color = primary
        pastPaint.color = (primary and 0x00FFFFFF) or 0x7A000000
        idlePaint.color = (onSurface and 0x00FFFFFF) or 0x18000000
    }

    fun setHourlyData(hourlyMs: LongArray, isToday: Boolean) {
        buckets.fill(0L)
        val limit = minOf(24, hourlyMs.size)
        for (i in 0 until limit) {
            buckets[i / 2] += hourlyMs[i]
        }
        activeBucket = if (isToday) (LocalTime.now().hour / 2).coerceIn(0, 11) else -1
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val maxVal = maxOf(buckets.maxOrNull() ?: 0L, 15L * 60L * 1000L)
        val slotW = w / 12f
        val barW = (slotW * 0.54f).coerceAtLeast(2f * dp)
        val radius = barW / 2f
        val minIdleH = (2.5f * dp).coerceAtMost(h)
        val minActiveH = (4.5f * dp).coerceAtMost(h)

        for (i in 0 until 12) {
            val v = buckets[i]
            val barH = if (v > 0L) {
                val frac = (v.toFloat() / maxVal.toFloat()).coerceIn(0f, 1f)
                maxOf(minActiveH, frac * h)
            } else {
                minIdleH
            }
            val cx = i * slotW + slotW / 2f
            rect.set(cx - barW / 2f, h - barH, cx + barW / 2f, h)
            val paint = when {
                v <= 0L -> idlePaint
                i == activeBucket -> activePaint
                else -> pastPaint
            }
            canvas.drawRoundRect(rect, radius, radius, paint)
        }
    }
}
