package com.th0rgal.razrairdrop

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import androidx.core.content.ContextCompat

/**
 * Circular sender/device avatar used as the large icon of AirDrop notifications, similar to how
 * AirDrop and Xiaomi Share show who a transfer is from/to. Pure stock APIs (Bitmap + Canvas).
 */
object AirDropAvatar {
    // Blue / indigo / violet / pink / orange tones; deliberately no green.
    private val COLORS = intArrayOf(
        0xFF0B57D0.toInt(), 0xFF4F46E5.toInt(), 0xFF7C4DFF.toInt(),
        0xFFC2185B.toInt(), 0xFFD84315.toInt(), 0xFF00639B.toInt(),
    )
    const val ACCENT = 0xFF0B57D0.toInt()

    fun make(context: Context, name: String, sizePx: Int = 192): Bitmap {
        val clean = name.trim().trim('"', '“', '”', '\'')
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLORS[(clean.lowercase().hashCode() and 0x7fffffff) % COLORS.size]
        }
        c.drawCircle(sizePx / 2f, sizePx / 2f, sizePx / 2f, bg)
        val initial = clean.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()
        if (initial != null && clean.lowercase() != "unknown") {
            val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFFFFFFF.toInt()
                textSize = sizePx * 0.46f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
            val y = sizePx / 2f - (tp.descent() + tp.ascent()) / 2f
            c.drawText(initial.toString(), sizePx / 2f, y, tp)
        } else {
            ContextCompat.getDrawable(context, R.drawable.ic_qs_airdrop)?.let { d ->
                val pad = (sizePx * 0.24f).toInt()
                d.setBounds(pad, pad, sizePx - pad, sizePx - pad)
                d.draw(c)
            }
        }
        return bmp
    }
}
