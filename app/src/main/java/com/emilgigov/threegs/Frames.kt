package com.emilgigov.threegs

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface

/** Draws the print around a developed photo: an instant-film mount or a scanned 35mm negative strip. */
object Frames {

    fun apply(photo: Bitmap, style: FrameStyle, frameNumber: Int): Bitmap = when (style) {
        FrameStyle.NONE -> photo
        FrameStyle.POLAROID -> polaroid(photo)
        FrameStyle.FILM -> film(photo, frameNumber)
    }

    /** Off-white instant mount: thin sides and top, deep bottom lip. Proportions of a 600-type print. */
    private fun polaroid(photo: Bitmap): Bitmap {
        val w = photo.width
        val h = photo.height
        val side = (w * 0.06f).toInt()
        val top = (w * 0.07f).toInt()
        val bottom = (w * 0.30f).toInt()
        val out = Bitmap.createBitmap(w + 2 * side, h + top + bottom, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.rgb(243, 240, 232))
        c.drawBitmap(photo, side.toFloat(), top.toFloat(), null)
        // Faint recess where the image sits under the mount.
        val edge = Paint().apply { style = Paint.Style.STROKE; strokeWidth = w * 0.0015f; color = Color.argb(46, 0, 0, 0) }
        c.drawRect(side.toFloat(), top.toFloat(), (side + w).toFloat(), (top + h).toFloat(), edge)
        return out
    }

    /**
     * 35mm negative as a scanner sees it: black rebate, rounded frame corners, backlit sprocket holes
     * and orange edge print. Measurements follow the 24x36 mm frame on 35 mm stock.
     */
    private fun film(photo: Bitmap, frameNumber: Int): Bitmap {
        val portrait = photo.height > photo.width
        val src = if (portrait) rotate(photo, -90f) else photo
        val w = src.width.toFloat()
        val h = src.height.toFloat()
        val mm = h / 24f
        val margin = 5.5f * mm
        val extend = 2.5f * mm
        val out = Bitmap.createBitmap((w + 2 * extend).toInt(), (h + 2 * margin).toInt(), Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.rgb(14, 12, 11))

        val image = RectF(extend, margin, extend + w, margin + h)
        c.save()
        c.clipPath(Path().apply { addRoundRect(image, 0.5f * mm, 0.5f * mm, Path.Direction.CW) })
        c.drawBitmap(src, extend, margin, null)
        c.restore()

        val hole = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(232, 226, 214) }
        val holeW = 1.98f * mm
        val holeH = 2.79f * mm
        val pitch = 4.75f * mm
        val yTop = 1.1f * mm
        val yBottom = out.height - 1.1f * mm - holeH
        var x = (pitch - holeW) / 2f - pitch * 0.3f
        while (x < out.width) {
            c.drawRoundRect(x, yTop, x + holeW, yTop + holeH, 0.4f * mm, 0.4f * mm, hole)
            c.drawRoundRect(x, yBottom, x + holeW, yBottom + holeH, 0.4f * mm, 0.4f * mm, hole)
            x += pitch
        }

        val print = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(224, 122, 42)
            textSize = 1.25f * mm
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.08f
        }
        val baseline = margin + h + (yBottom - margin - h) / 2f + print.textSize * 0.36f
        c.drawText("3GS 400", extend + 3f * mm, baseline, print)
        c.drawText(frameNumber.toString(), out.width / 2f - 1.5f * mm, baseline, print)
        val tri = Path().apply {
            val tx = out.width * 0.78f
            val ty = baseline - print.textSize * 0.38f
            moveTo(tx, ty - 0.45f * mm); lineTo(tx + 0.8f * mm, ty); lineTo(tx, ty + 0.45f * mm); close()
        }
        c.drawPath(tri, print)
        c.drawText("${frameNumber}A", out.width * 0.78f + 1.3f * mm, baseline, print)

        if (src !== photo) src.recycle()
        return if (portrait) rotate(out, 90f).also { out.recycle() } else out
    }

    private fun rotate(b: Bitmap, degrees: Float): Bitmap =
        Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(degrees) }, true)
}
