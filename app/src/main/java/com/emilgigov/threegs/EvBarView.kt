package com.emilgigov.threegs

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View

/** The brightness scale shown next to the finger: centre is the metered exposure. */
class EvBarView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    /** 0 = darkest, 1 = brightest. */
    var level = 0.5f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    private val inset = dp(12f)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.paper)
        strokeWidth = dp(1.5f)
        setShadowLayer(dp(3f), 0f, 0f, 0x88000000.toInt())
    }
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.amber)
        setShadowLayer(dp(3f), 0f, 0f, 0x88000000.toInt())
    }

    override fun onDraw(canvas: Canvas) {
        val x = width / 2f
        val top = inset
        val bottom = height - inset
        canvas.drawLine(x, top, x, bottom, line)
        val mid = (top + bottom) / 2f
        canvas.drawLine(x - dp(5f), mid, x + dp(5f), mid, line)
        canvas.drawCircle(x, bottom - level * (bottom - top), dp(7f), knob)
    }

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
}
