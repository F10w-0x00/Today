package io.github.f10w.today.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.google.android.material.color.MaterialColors
import io.github.f10w.today.data.BatteryConst
import io.github.f10w.today.data.BatterySample
import io.github.f10w.today.ui.Formatters
import kotlin.math.abs

/**
 * Hardware-accelerated Canvas Battery Drain & Charging Curve View with scroll-safe scrub.
 */
class BatteryCurveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class OverlayMetric { NONE, POWER_W, CURRENT_MA, TEMP_C }

    private var samples: List<BatterySample> = emptyList()
    private var windowStartMs: Long = 0L
    private var windowEndMs: Long = 1L
    private var overlay: OverlayMetric = OverlayMetric.NONE
    private var selectedIndex: Int = -1
    private var forecastTargetTsMs: Long? = null
    private var forecastTargetLevel: Int? = null

    var onSampleSelected: ((BatterySample?) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var isScrubbing = false

    private val chargeBandPaint = Paint().apply { color = 0x262E7D32 }
    private val screenOnBandPaint = Paint().apply { color = 0x24FB8C00 }
    private val screenOffBandPaint = Paint().apply { color = 0x12607D8B }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 1f * density
    }
    private val axisTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 10f * resources.displayMetrics.scaledDensity
    }
    private val chargingLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.4f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = 0xFF2E9E5B.toInt()
    }
    private val dischargingLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.4f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val areaFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val overlayLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        pathEffect = DashPathEffect(floatArrayOf(6f * density, 4f * density), 0f)
        color = 0xFFE67E22.toInt()
    }
    private val crosshairPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 1.2f * density
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val forecastLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.0f * density
        strokeCap = Paint.Cap.ROUND
        pathEffect = DashPathEffect(floatArrayOf(5f * density, 5f * density), 0f)
    }
    private val forecastRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
    }
    private val emptyTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 12.5f * resources.displayMetrics.scaledDensity
        textAlign = Paint.Align.CENTER
    }

    private val fillPath = Path()
    private val overlayPath = Path()
    private val bandRect = RectF()
    private var primaryColor: Int = 0xFF4C82C4.toInt()
    private var lastGradientTop: Float = -1f
    private var lastGradientBottom: Float = -1f

    init {
        refreshThemeColors()
    }

    fun refreshThemeColors() {
        val primary = MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimary, 0xFF4C82C4.toInt())
        val outline = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant, 0x33888888)
        val onSurfaceVar = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF888888.toInt())

        primaryColor = primary
        dischargingLinePaint.color = primary
        areaFillPaint.color = (primary and 0x00FFFFFF) or 0x1A000000
        lastGradientTop = -1f
        gridPaint.color = (outline and 0x00FFFFFF) or 0x55000000
        axisTextPaint.color = onSurfaceVar
        crosshairPaint.color = onSurfaceVar
        dotPaint.color = primary
        emptyTextPaint.color = onSurfaceVar
    }

    fun setData(
        points: List<BatterySample>,
        startMs: Long,
        endMs: Long,
        overlayMetric: OverlayMetric = overlay,
        forecastEndTsMs: Long? = null,
        forecastEndLevel: Int? = null
    ) {
        samples = points
        windowStartMs = startMs
        windowEndMs = maxOf(endMs, startMs + 60_000L)
        overlay = overlayMetric
        forecastTargetTsMs = forecastEndTsMs
        forecastTargetLevel = forecastEndLevel
        selectedIndex = -1
        onSampleSelected?.invoke(null)
        invalidate()
    }

    fun setOverlayMetric(metric: OverlayMetric) {
        overlay = metric
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val padLeft = 34f * density
        val padRight = if (overlay == OverlayMetric.NONE) 10f * density else 36f * density
        val padTop = 14f * density
        val padBottom = 22f * density

        val chartW = (w - padLeft - padRight).coerceAtLeast(1f)
        val chartH = (h - padTop - padBottom).coerceAtLeast(1f)
        val bottomY = padTop + chartH

        // Horizontal percentage grid lines: 0, 25, 50, 75, 100%
        axisTextPaint.textAlign = Paint.Align.RIGHT
        for (pct in intArrayOf(0, 25, 50, 75, 100)) {
            val y = bottomY - (pct / 100f) * chartH
            canvas.drawLine(padLeft, y, padLeft + chartW, y, gridPaint)
            if (pct == 0 || pct == 50 || pct == 100) {
                canvas.drawText("$pct%", padLeft - 5f * density, y + 3.5f * density, axisTextPaint)
            }
        }

        if (samples.isEmpty()) {
            canvas.drawText("暂无记录", padLeft + chartW * 0.5f, padTop + chartH * 0.5f, emptyTextPaint)
            drawTimeAxis(canvas, padLeft, chartW, h - 5f * density)
            return
        }

        val span = (windowEndMs - windowStartMs).coerceAtLeast(1L).toFloat()
        fun xOf(ts: Long): Float =
            padLeft + (((ts - windowStartMs).toFloat() / span).coerceIn(0f, 1f)) * chartW
        fun yOfLevel(level: Int): Float =
            bottomY - (level.coerceIn(0, 100) / 100f) * chartH

        // Layer 1: State background bands
        for (i in 0 until samples.lastIndex) {
            val a = samples[i]
            val b = samples[i + 1]
            if ((b.tsMs - a.tsMs) > 4L * 3600L * 1000L) continue
            val x1 = xOf(a.tsMs)
            val x2 = xOf(b.tsMs)
            if (x2 <= x1) continue
            bandRect.set(x1, padTop, x2, bottomY)
            val p = when {
                BatteryConst.isChargingLike(a.status) -> chargeBandPaint
                a.screenOn -> screenOnBandPaint
                else -> screenOffBandPaint
            }
            canvas.drawRect(bandRect, p)
        }

        // Layer 2: Soft Apple/Oura vertical gradient area fill under battery curve
        if (samples.size >= 2) {
            if (lastGradientTop != padTop || lastGradientBottom != bottomY) {
                val topAlpha = (primaryColor and 0x00FFFFFF) or 0x34000000
                val botAlpha = (primaryColor and 0x00FFFFFF) or 0x03000000
                areaFillPaint.shader = LinearGradient(
                    0f, padTop, 0f, bottomY, topAlpha, botAlpha, Shader.TileMode.CLAMP
                )
                lastGradientTop = padTop
                lastGradientBottom = bottomY
            }
            fillPath.reset()
            val firstX = xOf(samples.first().tsMs)
            fillPath.moveTo(firstX, bottomY)
            for (s in samples) {
                fillPath.lineTo(xOf(s.tsMs), yOfLevel(s.level))
            }
            fillPath.lineTo(xOf(samples.last().tsMs), bottomY)
            fillPath.close()
            canvas.drawPath(fillPath, areaFillPaint)
        }

        // Layer 3: Optional overlay metric (Power W / Current mA / Temp °C)
        if (overlay != OverlayMetric.NONE) {
            drawOverlayCurve(canvas, padLeft, padTop, chartW, chartH, bottomY, ::xOf)
        }

        // Layer 4: Primary battery % curve
        if (samples.size == 1) {
            val s = samples[0]
            dotPaint.color = if (BatteryConst.isChargingLike(s.status)) chargingLinePaint.color else dischargingLinePaint.color
            canvas.drawCircle(xOf(s.tsMs), yOfLevel(s.level), 4.5f * density, dotPaint)
            canvas.drawText(
                "记录中…",
                padLeft + chartW * 0.5f,
                padTop + chartH * 0.56f,
                emptyTextPaint
            )
        } else {
            for (i in 0 until samples.lastIndex) {
                val a = samples[i]
                val b = samples[i + 1]
                val paint = if (BatteryConst.isChargingLike(a.status) || BatteryConst.isChargingLike(b.status)) {
                    chargingLinePaint
                } else {
                    dischargingLinePaint
                }
                canvas.drawLine(xOf(a.tsMs), yOfLevel(a.level), xOf(b.tsMs), yOfLevel(b.level), paint)
            }
        }

        // Layer 4b: Subtle dashed forecast projection toward 100% (charging) or 20% (discharging)
        val fTs = forecastTargetTsMs
        val fLvl = forecastTargetLevel
        val latest = samples.lastOrNull()
        if (latest != null && fTs != null && fLvl != null && fTs > latest.tsMs && latest.tsMs < windowEndMs) {
            val clampedEndTs = minOf(fTs, windowEndMs)
            val totalDt = (fTs - latest.tsMs).toFloat().coerceAtLeast(1f)
            val frac = ((clampedEndTs - latest.tsMs).toFloat() / totalDt).coerceIn(0f, 1f)
            val endLevelF = latest.level + (fLvl - latest.level) * frac
            val sx = xOf(latest.tsMs)
            val sy = yOfLevel(latest.level)
            val ex = xOf(clampedEndTs)
            val ey = bottomY - (endLevelF.coerceIn(0f, 100f) / 100f) * chartH

            val baseColor = if (fLvl >= latest.level) chargingLinePaint.color else dischargingLinePaint.color
            forecastLinePaint.color = (baseColor and 0x00FFFFFF) or 0xA8000000.toInt()
            canvas.drawLine(sx, sy, ex, ey, forecastLinePaint)

            if (fTs <= windowEndMs) {
                forecastRingPaint.color = baseColor
                canvas.drawCircle(ex, ey, 3.6f * density, forecastRingPaint)
            }
        }

        // Layer 5: Interactive crosshair & active sample dot
        if (selectedIndex in samples.indices) {
            val s = samples[selectedIndex]
            val sx = xOf(s.tsMs)
            val sy = yOfLevel(s.level)
            canvas.drawLine(sx, padTop, sx, bottomY, crosshairPaint)
            dotPaint.color = if (BatteryConst.isChargingLike(s.status)) chargingLinePaint.color else dischargingLinePaint.color
            canvas.drawCircle(sx, sy, 4.5f * density, dotPaint)
        }

        drawTimeAxis(canvas, padLeft, chartW, h - 5f * density)
    }

    private fun drawOverlayCurve(
        canvas: Canvas,
        padLeft: Float,
        padTop: Float,
        chartW: Float,
        chartH: Float,
        bottomY: Float,
        xOf: (Long) -> Float
    ) {
        val values = ArrayList<Pair<Long, Float>>()
        for (s in samples) {
            val v: Float? = when (overlay) {
                OverlayMetric.POWER_W -> s.powerMw?.let { abs(it) / 1000f }
                OverlayMetric.CURRENT_MA -> s.currentUa?.let { abs(it) / 1000f }
                OverlayMetric.TEMP_C -> s.tempDc?.let { it / 10f }
                OverlayMetric.NONE -> null
            }
            if (v != null) values.add(s.tsMs to v)
        }
        if (values.size < 2) return

        val minV: Float
        val maxV: Float
        val unit: String
        when (overlay) {
            OverlayMetric.POWER_W -> {
                minV = 0f
                maxV = maxOf(values.maxOf { it.second } * 1.15f, 10f)
                unit = "W"
                overlayLinePaint.color = 0xFFE67E22.toInt()
            }
            OverlayMetric.CURRENT_MA -> {
                minV = 0f
                maxV = maxOf(values.maxOf { it.second } * 1.15f, 1000f)
                unit = "mA"
                overlayLinePaint.color = 0xFF8E44AD.toInt()
            }
            OverlayMetric.TEMP_C -> {
                minV = minOf(values.minOf { it.second } - 2f, 20f)
                maxV = maxOf(values.maxOf { it.second } + 2f, 45f)
                unit = "℃"
                overlayLinePaint.color = 0xFFE53935.toInt()
            }
            OverlayMetric.NONE -> return
        }

        val range = (maxV - minV).coerceAtLeast(1f)
        overlayPath.reset()
        values.forEachIndexed { idx, (ts, v) ->
            val x = xOf(ts)
            val y = bottomY - (((v - minV) / range).coerceIn(0f, 1f)) * chartH
            if (idx == 0) overlayPath.moveTo(x, y) else overlayPath.lineTo(x, y)
        }
        canvas.drawPath(overlayPath, overlayLinePaint)

        axisTextPaint.textAlign = Paint.Align.LEFT
        val rightX = padLeft + chartW + 4f * density
        val topLabel = if (overlay == OverlayMetric.CURRENT_MA) "${maxV.toInt()}" else String.format("%.0f%s", maxV, unit)
        val botLabel = if (overlay == OverlayMetric.CURRENT_MA) "0" else String.format("%.0f%s", minV, unit)
        canvas.drawText(topLabel, rightX, padTop + 8f * density, axisTextPaint)
        canvas.drawText(botLabel, rightX, bottomY, axisTextPaint)
    }

    private fun drawTimeAxis(canvas: Canvas, padLeft: Float, chartW: Float, y: Float) {
        axisTextPaint.textAlign = Paint.Align.CENTER
        val marks = 4
        for (i in 0..marks) {
            val frac = i.toFloat() / marks.toFloat()
            val ts = windowStartMs + ((windowEndMs - windowStartMs) * frac).toLong()
            val x = (padLeft + frac * chartW).coerceIn(padLeft + 14f * density, padLeft + chartW - 14f * density)
            canvas.drawText(Formatters.formatTimeHm(ts), x, y, axisTextPaint)
        }
    }

    private fun selectAtX(x: Float) {
        if (samples.isEmpty()) return
        val padLeft = 34f * density
        val padRight = if (overlay == OverlayMetric.NONE) 10f * density else 36f * density
        val chartW = (width - padLeft - padRight).coerceAtLeast(1f)
        val frac = ((x - padLeft) / chartW).coerceIn(0f, 1f)
        val targetTs = windowStartMs + ((windowEndMs - windowStartMs) * frac).toLong()
        var bestIdx = 0
        var bestDist = Long.MAX_VALUE
        for (i in samples.indices) {
            val d = abs(samples[i].tsMs - targetTs)
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        if (bestIdx != selectedIndex) {
            selectedIndex = bestIdx
            onSampleSelected?.invoke(samples[bestIdx])
            invalidate()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (samples.isEmpty()) return super.onTouchEvent(event)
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
            TypedValue.COMPLEX_UNIT_DIP, 172f, resources.displayMetrics
        ).toInt()
        val h = resolveSize(desiredH, heightMeasureSpec)
        setMeasuredDimension(getDefaultSize(suggestedMinimumWidth, widthMeasureSpec), h)
    }
}
