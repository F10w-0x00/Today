package io.github.f10w.today.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.google.android.material.color.MaterialColors
import io.github.f10w.today.ui.Formatters
import kotlin.math.abs

/**
 * Hardware-accelerated zero-dependency Canvas 24-hour usage bar chart with scroll-safe tap & scrub.
 */
class HourlyUsageChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var hourlyMs: LongArray = LongArray(24)
    private var selectedHour: Int = -1
    var onHourSelected: ((hour: Int, durationMs: Long) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var isScrubbing = false

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val barMutedPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val barSelectedPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 0.8f * density
    }
    private val avgLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.0f * density
        pathEffect = DashPathEffect(floatArrayOf(4f * density, 4f * density), 0f)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 10f * resources.displayMetrics.scaledDensity
        textAlign = Paint.Align.CENTER
        fontFeatureSettings = "tnum"
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11f * resources.displayMetrics.scaledDensity
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val rect = RectF()
    private val badgeRect = RectF()

    init {
        refreshThemeColors()
    }

    fun refreshThemeColors() {
        val primary = MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimary, 0xFF3F51B5.toInt())
        val onPrimary = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnPrimary, 0xFFFFFFFF.toInt())
        val outline = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant, 0x33888888)
        val onSurfaceVar = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF888888.toInt())

        barPaint.color = primary
        barMutedPaint.color = (primary and 0x00FFFFFF) or 0x48000000
        barSelectedPaint.color = primary
        gridPaint.color = (outline and 0x00FFFFFF) or 0x55000000
        avgLinePaint.color = (primary and 0x00FFFFFF) or 0x66000000
        textPaint.color = onSurfaceVar
        badgeBgPaint.color = primary
        badgeTextPaint.color = onPrimary
    }

    fun setData(buckets: LongArray) {
        hourlyMs = if (buckets.size == 24) buckets.copyOf() else LongArray(24)
        selectedHour = -1
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val padLeft = 8f * density
        val padRight = 8f * density
        val padTop = 24f * density
        val padBottom = 20f * density

        val chartW = (w - padLeft - padRight).coerceAtLeast(1f)
        val chartH = (h - padTop - padBottom).coerceAtLeast(1f)

        val maxVal = maxOf(hourlyMs.maxOrNull() ?: 0L, 15L * 60L * 1000L)
        val capVal = minOf(maxOf(maxVal, 30L * 60L * 1000L), 60L * 60L * 1000L)

        val baseY = padTop + chartH
        canvas.drawLine(padLeft, baseY, padLeft + chartW, baseY, gridPaint)
        canvas.drawLine(padLeft, padTop + chartH * 0.5f, padLeft + chartW, padTop + chartH * 0.5f, gridPaint)

        // Subtle Apple Screen Time style average rhythm dashed line across active hours
        val nonZero = hourlyMs.filter { it > 0L }
        if (nonZero.size >= 2) {
            val avgMs = nonZero.average().toLong().coerceAtMost(capVal)
            val avgY = baseY - (avgMs.toFloat() / capVal.toFloat()).coerceIn(0f, 1f) * chartH
            canvas.drawLine(padLeft, avgY, padLeft + chartW, avgY, avgLinePaint)
        }

        val slotW = chartW / 24f
        val barW = (slotW * 0.58f).coerceAtLeast(2.5f * density)
        val radius = barW * 0.5f

        for (i in 0 until 24) {
            val v = hourlyMs[i].coerceAtMost(capVal)
            val ratio = (v.toFloat() / capVal.toFloat()).coerceIn(0f, 1f)
            val barH = if (v > 0L) maxOf(ratio * chartH, 3f * density) else 2f * density
            val cx = padLeft + slotW * i + slotW * 0.5f
            rect.set(cx - barW * 0.5f, baseY - barH, cx + barW * 0.5f, baseY)
            val paint = when {
                v == 0L -> gridPaint
                selectedHour == -1 -> barPaint
                selectedHour == i -> barSelectedPaint
                else -> barMutedPaint
            }
            canvas.drawRoundRect(rect, radius, radius, paint)
        }

        // Friendly time-of-day axis marks
        val labelY = h - 4f * density
        val ticks = intArrayOf(0, 6, 12, 18, 24)
        for (t in ticks) {
            val x = padLeft + (t / 24f) * chartW
            val clampedX = x.coerceIn(padLeft + 12f * density, w - padRight - 12f * density)
            canvas.drawText(String.format("%02d时", t), clampedX, labelY, textPaint)
        }

        if (selectedHour in 0..23) {
            val label = String.format("%02d:00 · %s", selectedHour, Formatters.formatDurationShort(hourlyMs[selectedHour]))
            val tw = badgeTextPaint.measureText(label)
            val bw = tw + 14f * density
            val bh = 18f * density
            val rawCx = padLeft + slotW * selectedHour + slotW * 0.5f
            val cx = rawCx.coerceIn(padLeft + bw * 0.5f, w - padRight - bw * 0.5f)
            badgeRect.set(cx - bw * 0.5f, 2f * density, cx + bw * 0.5f, 2f * density + bh)
            canvas.drawRoundRect(badgeRect, bh * 0.5f, bh * 0.5f, badgeBgPaint)
            val ty = badgeRect.centerY() - (badgeTextPaint.descent() + badgeTextPaint.ascent()) * 0.5f
            canvas.drawText(label, cx, ty, badgeTextPaint)
        }
    }

    private fun selectAtX(x: Float) {
        val padLeft = 8f * density
        val padRight = 8f * density
        val chartW = (width - padLeft - padRight).coerceAtLeast(1f)
        val idx = (((x - padLeft) / chartW) * 24f).toInt().coerceIn(0, 23)
        if (idx != selectedHour) {
            selectedHour = idx
            onHourSelected?.invoke(idx, hourlyMs[idx])
            invalidate()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                isScrubbing = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = abs(event.x - downX)
                val dy = abs(event.y - downY)
                if (!isScrubbing) {
                    if (dx > touchSlop && dx > dy) {
                        isScrubbing = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                        selectAtX(event.x)
                        return true
                    } else if (dy > touchSlop && dy > dx) {
                        parent?.requestDisallowInterceptTouchEvent(false)
                        return false
                    }
                } else {
                    selectAtX(event.x)
                    return true
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val dx = abs(event.x - downX)
                val dy = abs(event.y - downY)
                if (!isScrubbing && dx <= touchSlop && dy <= touchSlop) {
                    selectAtX(event.x)
                    performClick()
                }
                isScrubbing = false
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                isScrubbing = false
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredH = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, 128f, resources.displayMetrics
        ).toInt()
        val h = resolveSize(desiredH, heightMeasureSpec)
        setMeasuredDimension(getDefaultSize(suggestedMinimumWidth, widthMeasureSpec), h)
    }
}
