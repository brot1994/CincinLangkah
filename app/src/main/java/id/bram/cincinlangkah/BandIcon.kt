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
 * Ikon gelang buatan sendiri (bukan emoji jam): tali kain biru dengan sisi dalam & garis kuning + modul sensor gelap dengan lampu kecil.
 * Di teks ditulis sebagai [TOKEN], lalu diganti gambar oleh [apply].
 */
object BandIcon {
    const val TOKEN = "\uE0B1"      // gelang Lige
    const val FITBIT = "\uE0B2"     // Fitbit / jam lewat Health Connect

    class D(private val sz: Int, private val fitbit: Boolean = false) : Drawable() {
        private val strap = Paint(Paint.ANTI_ALIAS_FLAG)
        private val pod = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#16181C") }
        private val stripe = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFC21A"); strokeCap = Paint.Cap.BUTT }
        private val podEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.parseColor("#4A5058") }
        private val led = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        init { setBounds(0, 0, sz, sz) }
        override fun getIntrinsicWidth() = sz
        override fun getIntrinsicHeight() = sz

        override fun draw(c: Canvas) {
            val b = bounds; val w = b.width().toFloat(); val h = b.height().toFloat()
            val x0 = b.left.toFloat(); val y0 = b.top.toFloat()
            fun R(l: Float, t: Float, r: Float, bt: Float) = RectF(x0 + w * l, y0 + h * t, x0 + w * r, y0 + h * bt)
            val outer = Path().apply { addOval(R(0.04f, 0.10f, 0.92f, 0.90f), Path.Direction.CW) }
            val lining = Path().apply { addOval(R(0.13f, 0.17f, 0.80f, 0.83f), Path.Direction.CW) }
            val hole = Path().apply { addOval(R(0.26f, 0.26f, 0.76f, 0.74f), Path.Direction.CW) }
            // sisi luar tali: biru
            val blue = Path(outer).apply { op(hole, Path.Op.DIFFERENCE) }
            if (fitbit) { strap.shader = null; strap.color = Color.parseColor("#1E4FE0") }
            else strap.shader = LinearGradient(x0, y0, x0 + w, y0 + h, Color.parseColor("#FF2E7E"), Color.parseColor("#FF8A1E"), Shader.TileMode.CLAMP)
            c.drawPath(blue, strap); strap.shader = null
            // sisi dalam tali yang terlihat (bagian belakang kiri): kuning
            val back = Path().apply { addRect(R(0f, 0f, 0.55f, 1f), Path.Direction.CW) }
            val yellow = Path(lining).apply { op(hole, Path.Op.DIFFERENCE); op(back, Path.Op.INTERSECT) }
            strap.color = Color.parseColor(if (fitbit) "#FFC21A" else "#FFE14D"); c.drawPath(yellow, strap)
            // garis kuning miring di depan (hanya gaya Fitbit)
            if (fitbit) { c.save(); c.clipPath(blue)
            stripe.strokeWidth = w * 0.05f
            c.drawLine(x0 + w * 0.62f, y0 + h * 0.04f, x0 + w * 0.98f, y0 + h * 0.40f, stripe)
            c.drawLine(x0 + w * 0.56f, y0 + h * 0.70f, x0 + w * 0.92f, y0 + h * 1.04f, stripe)
            c.restore() }
            // modul sensor hitam di sisi depan
            val r = R(0.58f, 0.22f, 0.90f, 0.78f)
            val rad = w * 0.10f
            c.drawRoundRect(r, rad, rad, pod)
            podEdge.strokeWidth = (w * 0.03f).coerceAtLeast(1f)
            c.drawRoundRect(r, rad, rad, podEdge)
            // lampu putih kecil
            val lw = w * 0.05f
            c.drawRoundRect(RectF(r.left + w * 0.07f, y0 + h * 0.40f, r.left + w * 0.07f + lw, y0 + h * 0.60f), lw, lw, led)
        }
        override fun setAlpha(alpha: Int) { strap.alpha = alpha; stripe.alpha = alpha; pod.alpha = alpha; led.alpha = alpha }
        override fun setColorFilter(cf: ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    /** Ganti setiap [TOKEN] (gelang) dan [FITBIT] di [text] dengan ikon seukuran huruf. */
    fun apply(text: CharSequence, textSizePx: Float): CharSequence {
        if (!text.contains(TOKEN) && !text.contains(FITBIT)) return text
        val sp = SpannableString(text)
        val sz = (textSizePx * 1.25f).toInt().coerceAtLeast(8)
        for ((tok, fb) in listOf(TOKEN to false, FITBIT to true)) {
            var i = text.indexOf(tok)
            while (i >= 0) {
                val d = D(sz, fb)
                val span = if (android.os.Build.VERSION.SDK_INT >= 29) ImageSpan(d, ImageSpan.ALIGN_CENTER) else ImageSpan(d, ImageSpan.ALIGN_BASELINE)
                sp.setSpan(span, i, i + tok.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                i = text.indexOf(tok, i + tok.length)
            }
        }
        return sp
    }

    /** ikon untuk sumber data "jam" (Fitbit) atau gelang */
    fun forSrc(src: String) = if (src == "gelang") TOKEN else FITBIT

    fun set(tv: TextView, text: CharSequence) { tv.text = apply(text, tv.textSize) }
}
