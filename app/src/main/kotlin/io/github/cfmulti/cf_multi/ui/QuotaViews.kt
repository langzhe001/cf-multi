package io.github.cfmulti.cf_multi.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.TypedValue
import android.view.View

/**
 * Canvas quota visuals for the resources dashboard (v0.7.0):
 * [QuotaRingView] (main + mini rings), [QuotaMeterBarView] (storage
 * bars) and [QuotaTrendView] (24h Workers line + fill). Pure
 * framework Views, zero dependencies; every colour is passed in by
 * the caller from the resolved [CfTheme.Palette] so light/dark and
 * threshold colours (blue/amber/red) stay a page decision, never a
 * hardcoded value here. Fractions are clamped to 0..1 for drawing;
 * over-limit is expressed by the caller's text, not by an arc that
 * wraps past a full circle.
 */

/** Ring with a centred label (percent) and optional sub-label. */
class QuotaRingView(
    context: Context,
    fraction: Float,
    private val centerText: String,
    private val ringColor: Int,
    private val trackColor: Int,
    private val textColor: Int,
    private val centerSubText: String? = null,
    private val strokeDp: Float = 10f,
    private val textSizeSp: Float = 16f,
    private val defaultSizeDp: Int = 96,
) : View(context) {

    private val clampedFraction: Float = fraction.coerceIn(0f, 1f)

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = trackColor
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = ringColor
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = textColor
        textAlign = Paint.Align.CENTER
        typeface = CfWidgets.semibold()
    }
    private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = textColor
        textAlign = Paint.Align.CENTER
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val fallback = CfTheme.dp(context, defaultSizeDp)
        val w = resolveSize(fallback, widthMeasureSpec)
        val h = resolveSize(fallback, heightMeasureSpec)
        val size = minOf(w, h).coerceAtLeast(1)
        setMeasuredDimension(size, size)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val stroke = CfTheme.dp(context, strokeDp).toFloat()
            .coerceAtMost(minOf(width, height) / 2f)
        trackPaint.strokeWidth = stroke
        ringPaint.strokeWidth = stroke
        val inset = stroke / 2f + 1f
        val bounds = RectF(
            inset, inset, width - inset, height - inset,
        )
        canvas.drawArc(bounds, -90f, 360f, false, trackPaint)
        if (clampedFraction > 0f) {
            canvas.drawArc(
                bounds, -90f, clampedFraction * 360f, false, ringPaint,
            )
        }
        val cx = width / 2f
        val cy = height / 2f
        textPaint.textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP, textSizeSp,
            resources.displayMetrics,
        )
        val fm = textPaint.fontMetrics
        val textBaseline = cy - (fm.ascent + fm.descent) / 2f -
            if (centerSubText == null) 0f else textPaint.textSize * 0.32f
        canvas.drawText(centerText, cx, textBaseline, textPaint)
        if (centerSubText != null) {
            subTextPaint.textSize = textPaint.textSize * 0.52f
            canvas.drawText(
                centerSubText, cx,
                textBaseline + textPaint.textSize * 0.95f, subTextPaint,
            )
        }
    }
}

/** Horizontal meter bar (storage usage): track + clamped fill. */
class QuotaMeterBarView(
    context: Context,
    fraction: Float,
    private val barColor: Int,
    private val trackColor: Int,
    private val defaultHeightDp: Int = 8,
) : View(context) {

    private val clampedFraction: Float = fraction.coerceIn(0f, 1f)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = resolveSize(CfTheme.dp(context, 160), widthMeasureSpec)
        val h = resolveSize(
            CfTheme.dp(context, defaultHeightDp), heightMeasureSpec,
        )
        setMeasuredDimension(w, h.coerceAtLeast(1))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val radius = height / 2f
        paint.color = trackColor
        canvas.drawRoundRect(
            0f, 0f, width.toFloat(), height.toFloat(),
            radius, radius, paint,
        )
        if (clampedFraction > 0f) {
            // A visible sliver for tiny-but-nonzero usage; the exact
            // percent is always in the neighbouring text.
            val fillWidth = maxOf(
                width * clampedFraction, height.toFloat(),
            ).coerceAtMost(width.toFloat())
            paint.color = barColor
            canvas.drawRoundRect(
                0f, 0f, fillWidth, height.toFloat(),
                radius, radius, paint,
            )
        }
    }
}

/**
 * 24h trend: line + translucent fill from per-hour fractions
 * (0..1, already normalised by the caller via
 * `QuotaLimits.trendFractions`). Zero points draw only the baseline
 * (the page shows an explicit absent-data line instead of relying
 * on this), one point draws a flat line, many points a polyline
 * with a dot on the peak.
 */
class QuotaTrendView(
    context: Context,
    fractions: List<Float>,
    private val lineColor: Int,
    private val fillColor: Int,
    private val axisColor: Int,
    private val defaultHeightDp: Int = 72,
) : View(context) {

    private val points: List<Float> = fractions.map { it.coerceIn(0f, 1f) }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = lineColor
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = fillColor
    }
    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = axisColor
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = lineColor
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = resolveSize(CfTheme.dp(context, 280), widthMeasureSpec)
        val h = resolveSize(
            CfTheme.dp(context, defaultHeightDp), heightMeasureSpec,
        )
        setMeasuredDimension(w, h.coerceAtLeast(1))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val padX = CfTheme.dp(context, 4).toFloat()
        val padTop = CfTheme.dp(context, 6).toFloat()
        val padBottom = CfTheme.dp(context, 4).toFloat()
        val chartW = (width - padX * 2).coerceAtLeast(1f)
        val chartH = (height - padTop - padBottom).coerceAtLeast(1f)
        val baseline = padTop + chartH
        axisPaint.strokeWidth = CfTheme.dp(context, 1).toFloat()
        canvas.drawLine(padX, baseline, padX + chartW, baseline, axisPaint)
        if (points.isEmpty()) return

        fun xAt(index: Int): Float = if (points.size == 1) {
            padX + chartW / 2f
        } else {
            padX + chartW * index / (points.size - 1)
        }
        fun yAt(fraction: Float): Float = baseline - chartH * fraction

        val line = Path()
        val fill = Path()
        if (points.size == 1) {
            val y = yAt(points[0])
            line.moveTo(padX, y)
            line.lineTo(padX + chartW, y)
            fill.moveTo(padX, baseline)
            fill.lineTo(padX, y)
            fill.lineTo(padX + chartW, y)
            fill.lineTo(padX + chartW, baseline)
            fill.close()
        } else {
            points.forEachIndexed { index, fraction ->
                val x = xAt(index)
                val y = yAt(fraction)
                if (index == 0) {
                    line.moveTo(x, y)
                    fill.moveTo(x, baseline)
                    fill.lineTo(x, y)
                } else {
                    line.lineTo(x, y)
                    fill.lineTo(x, y)
                }
            }
            fill.lineTo(xAt(points.lastIndex), baseline)
            fill.close()
        }
        canvas.drawPath(fill, fillPaint)
        linePaint.strokeWidth = CfTheme.dp(context, 2).toFloat()
        canvas.drawPath(line, linePaint)
        val peakIndex = points.indices.maxByOrNull { points[it] } ?: 0
        canvas.drawCircle(
            xAt(peakIndex), yAt(points[peakIndex]),
            CfTheme.dp(context, 3).toFloat(), dotPaint,
        )
    }
}
