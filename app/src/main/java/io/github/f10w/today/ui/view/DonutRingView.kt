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
import kotlin.math.min

/**
 * Lightweight Scene-inspired circular donut gauge drawn purely on Canvas (Monet & DayNight aware).
 */
class DonutRingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val dp = resources.displayMetrics.density
    private val sp = resources.displayMetrics.scaledDensity

    private var progress: Float = 0f
    private var centerText: String = "--"
    private var subText: String = ""

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 9.0f * dp
        val onSurface = resolveAttrColor(com.google.android.material.R.attr.colorOnSurface, 0xFF8A94A6.toInt())
        color = (onSurface and 0x00FFFFFF) or 0x16000000
    }

    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 9.0f * dp
        color = resolveAttrColor(
            androidx.appcompat.R.attr.colorPrimary,
            ContextCompat.getColor(context, R.color.seed_primary)
        )
    }

    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 15.5f * sp
        isFakeBoldText = true
        fontFeatureSettings = "tnum"
        color = resolveAttrColor(com.google.android.material.R.attr.colorOnSurface, 0xFF1B202B.toInt())
    }

    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 10.5f * sp
        color = resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF6D788A.toInt())
    }

    private val arcRect = RectF()

    fun setState(
        progress: Float,
        centerText: String,
        subText: String = "",
        arcColor: Int? = null
    ) {
        this.progress = progress.coerceIn(0f, 1f)
        this.centerText = centerText
        this.subText = subText
        if (arcColor != null) {
            arcPaint.color = arcColor
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = min(width - paddingLeft - paddingRight, height - paddingTop - paddingBottom).toFloat()
        if (size <= 0f) return

        val stroke = trackPaint.strokeWidth
        val half = stroke / 2f + 1.5f * dp
        val cx = width / 2f
        val cy = height / 2f
        val radius = size / 2f - half
        if (radius <= 0f) return

        arcRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
        canvas.drawArc(arcRect, 0f, 360f, false, trackPaint)

        val sweep = (360f * progress).let { if (progress > 0f && it < 8f) 8f else it }
        if (sweep > 0f) {
            canvas.drawArc(arcRect, -90f, sweep, false, arcPaint)
        }

        if (subText.isNotEmpty()) {
            val valOffset = (valuePaint.descent() + valuePaint.ascent()) / 2f
            canvas.drawText(centerText, cx, cy - 5f * dp - valOffset, valuePaint)
            val subOffset = (subPaint.descent() + subPaint.ascent()) / 2f
            canvas.drawText(subText, cx, cy + 11f * dp - subOffset, subPaint)
        } else {
            val valOffset = (valuePaint.descent() + valuePaint.ascent()) / 2f
            canvas.drawText(centerText, cx, cy - valOffset, valuePaint)
        }
    }

    private fun resolveAttrColor(attr: Int, fallback: Int): Int =
        MaterialColors.getColor(this, attr, fallback)
}
