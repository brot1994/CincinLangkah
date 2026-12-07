package id.bram.cincinlangkah

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ImageSpan
import android.widget.TextView

/**
 * Ikon gelang buatan sendiri (bukan emoji jam): tali kain melingkar warna cerah + modul sensor gelap dengan lampu kecil.
 * Di teks ditulis sebagai [TOKEN], lalu diganti gambar oleh [apply].
 */
object BandIcon {
    const val TOKEN = ""

    class D(private val sz: Int) : Drawable() {
        private val strap = Paint(Paint.ANTI_ALIAS_FLAG)
        private val pod = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#1E2630") }
        private val podEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.parseColor("#5A6878") }
        private val led = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#7CFFB2") }
        init { setBounds(0, 0, sz, sz) }
        override fun getIntrinsicWidth() = sz
        override fun getIntrinsicHeight() = sz

        override fun draw(c: Canvas) {
            val b = bounds; val w = b.width().toFloat(); val h = b.height().toFloat()
            val x0 = b.left.toFloat(); val y0 = b.top.toFloat()
            strap.shader = LinearGradient(x0, y0, x0 + w, y0 + h,
                Color.parseColor("#FF3D8B"), Color.parseColor("#FFB21E"), Shader.TileMode.CLAMP)
            // tali: cincin lonjong (tampak miring) — lubang di dalamnya transparan
            val p = Path().apply {
                fillType = Path.FillType.EVEN_ODD
                addOval(RectF(x0 + w * 0.06f, y0 + h * 0.12f, x0 + w * 0.90f, y0 + h * 0.88f), Path.Direction.CW)
                addOval(RectF(x0 + w * 0.24f, y0 + h * 0.27f, x0 + w * 0.74f, y0 + h * 0.73f), Path.Direction.CW)
            }
            c.drawPath(p, strap)
            // modul sensor di sisi depan
            val r = RectF(x0 + w * 0.60f, y0 + h * 0.20f, x0 + w * 0.92f, y0 + h * 0.80f)
            val rad = w * 0.10f
            c.drawRoundRect(r, rad, rad, pod)
            podEdge.strokeWidth = (w * 0.035f).coerceAtLeast(1f)
            c.drawRoundRect(r, rad, rad, podEdge)
            // lampu kecil
            val lw = w * 0.05f
            c.drawRoundRect(RectF(r.left + w * 0.07f, y0 + h * 0.40f, r.left + w * 0.07f + lw, y0 + h * 0.60f), lw, lw, led)
        }
        override fun setAlpha(alpha: Int) { strap.alpha = alpha; pod.alpha = alpha; led.alpha = alpha }
        override fun setColorFilter(cf: ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    /** Ganti setiap [TOKEN] di [text] dengan ikon gelang seukuran huruf. */
    fun apply(text: CharSequence, textSizePx: Float): CharSequence {
        if (!text.contains(TOKEN)) return text
        val sp = SpannableString(text)
        val sz = (textSizePx * 1.25f).toInt().coerceAtLeast(8)
        var i = text.indexOf(TOKEN)
        while (i >= 0) {
            val span = if (android.os.Build.VERSION.SDK_INT >= 29) ImageSpan(D(sz), ImageSpan.ALIGN_CENTER) else ImageSpan(D(sz), ImageSpan.ALIGN_BASELINE)
            sp.setSpan(span, i, i + TOKEN.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            i = text.indexOf(TOKEN, i + TOKEN.length)
        }
        return sp
    }

    fun set(tv: TextView, text: CharSequence) { tv.text = apply(text, tv.textSize) }
}
