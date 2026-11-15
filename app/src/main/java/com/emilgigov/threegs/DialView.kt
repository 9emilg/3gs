package com.emilgigov.threegs

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.roundToInt

/** A horizontal scale of labelled stops: drag to scrub, tap a label to jump to it. */
class DialView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    var onIndexChanged: ((Int) -> Unit)? = null

    /** Keeps the labels upright when the phone is turned. */
    var labelRotation = 0f
        set(value) {
            field = value
            invalidate()
        }

    private var options: List<String> = emptyList()
    private var index = 0
    private var position = 0f
    private var downX = 0f
    private var downPosition = 0f
    private var dragging = false

    private val spacing = dp(68f)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val paper = context.getColor(R.color.paper)
    private val amber = context.getColor(R.color.amber)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13f, resources.displayMetrics)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    fun show(labels: List<String>, selected: Int) {
        options = labels
        index = selected.coerceIn(0, (labels.size - 1).coerceAtLeast(0))
        position = index.toFloat()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f - (text.ascent() + text.descent()) / 2f
        options.forEachIndexed { i, label ->
            val x = cx + (i - position) * spacing
            if (x < -spacing || x > width + spacing) return@forEachIndexed
            text.color = if (i == index) amber else paper
            text.alpha = if (i == index) 255 else (200 - abs(i - position) * 40f).toInt().coerceAtLeast(50)
            canvas.save()
            canvas.rotate(labelRotation, x, height / 2f)
            canvas.drawText(label, x, cy, text)
            canvas.restore()
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x
                downPosition = position
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.x - downX
                if (!dragging && abs(dx) > slop) dragging = true
                if (dragging) {
                    position = (downPosition - dx / spacing).coerceIn(0f, (options.size - 1).coerceAtLeast(0).toFloat())
                    select(position.roundToInt())
                    invalidate()
                }
            }
            MotionEvent.ACTION_UP -> {
                if (!dragging) select((index + ((e.x - width / 2f) / spacing).roundToInt()).coerceIn(0, (options.size - 1).coerceAtLeast(0)))
                position = index.toFloat()
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> {
                position = index.toFloat()
                invalidate()
            }
        }
        return true
    }

    private fun select(i: Int) {
        if (i == index) return
        index = i
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        onIndexChanged?.invoke(i)
    }

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
}
