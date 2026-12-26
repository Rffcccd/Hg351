package com.ziadsalama.hg531

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.view.View
import android.view.animation.PathInterpolator

/** Draws the power symbol stroke by stroke: the arc first, then the middle line. */
class PowerDrawView(context: Context) : View(context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 6.5f
    }

    // Same geometry as ic_launcher_foreground (108 x 108 viewport).
    private val arc = Path().apply { addArc(34f, 34.11f, 74f, 74.11f, -128.68f, -282.64f) }
    private val line = Path().apply { moveTo(54f, 50f); lineTo(54f, 32f) }
    private val part = Path()
    private var time = 0f

    private val smooth = PathInterpolator(0.45f, 0f, 0.2f, 1f)
    private val animator = ValueAnimator.ofFloat(0f, TOTAL).apply {
        duration = TOTAL.toLong()
        interpolator = android.view.animation.LinearInterpolator()
        addUpdateListener {
            time = it.animatedValue as Float
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animator.startDelay = 150L
        animator.start()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.scale(width / 108f, height / 108f)
        drawPart(canvas, arc, time / ARC)
        drawPart(canvas, line, (time - ARC) / LINE)
    }

    private fun drawPart(canvas: Canvas, path: Path, fraction: Float) {
        if (fraction <= 0f) return
        val measure = PathMeasure(path, false)
        part.reset()
        measure.getSegment(0f, measure.length * smooth.getInterpolation(fraction.coerceAtMost(1f)), part, true)
        canvas.drawPath(part, paint)
    }

    private companion object {
        const val ARC = 1100f
        const val LINE = 500f
        const val TOTAL = ARC + LINE
    }
}
