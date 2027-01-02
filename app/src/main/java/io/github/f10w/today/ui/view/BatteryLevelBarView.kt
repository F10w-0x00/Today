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

/**
 * Calm horizontal pill battery bar with a subtle 20% reserve marker notch.
 */
class BatteryLevelBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val dp = resources.displayMetrics.density
    private var level: Int = 0
    private var showLowMark: Boolean = true

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 1.4f * dp
    }
    private val rect = RectF()

    init {
        val pill = MaterialColors.getColor(
            this,
            R.attr.todayPillColor,
            ContextCompat.getColor(context, R.color.surface_pill)
        )
        val primary = MaterialColors.getColor(
            this,
            androidx.appcompat.R.attr.colorPrimary,
            ContextCompat.getColor(context, R.color.seed_primary)
        )
        val card = MaterialColors.getColor(
            this,
            R.attr.todayCardColor,
            ContextCompat.getColor(context, R.color.surface_card)
        )
        trackPaint.color = pill
        fillPaint.color = primary
        tickPaint.color = card
    }

    fun setState(levelPct: Int, fillColor: Int, show20PctMarker: Boolean = true) {
        level = levelPct.coerceIn(0, 100)
        fillPaint.color = fillColor
        showLowMark = show20PctMarker
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = h / 2f

        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, r, r, trackPaint)

        if (level > 0) {
            val fillW = maxOf(h, w * (level / 100f)).coerceAtMost(w)
            rect.set(0f, 0f, fillW, h)
            canvas.drawRoundRect(rect, r, r, fillPaint)
        }

        if (showLowMark) {
            val markX = w * 0.20f
            canvas.drawLine(markX, 0f, markX, h, tickPaint)
        }
    }
}
