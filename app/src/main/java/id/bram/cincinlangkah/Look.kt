package id.bram.cincinlangkah

import android.app.Activity
import android.content.Context
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.WindowCompat
import java.time.LocalTime

/** Tampilan: huruf Outfit ("Sporty bulat") + tema terang siang / gelap malam menurut jam. */
object Look {
    /** malam = 18:00–05:59 → tema gelap; siang → tema terang */
    fun nightNow(): Boolean = LocalTime.now().hour.let { it >= 18 || it < 6 }

    private var reg: Typeface? = null
    private var semi: Typeface? = null
    private var lite: Typeface? = null
    private fun load(ctx: Context) {
        if (reg != null) return
        try {
            reg = Typeface.createFromAsset(ctx.assets, "fonts/outfit_regular.ttf")
            semi = Typeface.createFromAsset(ctx.assets, "fonts/outfit_semibold.ttf")
            lite = Typeface.createFromAsset(ctx.assets, "fonts/outfit_light.ttf")
        } catch (_: Exception) {}
    }
    fun regular(ctx: Context): Typeface { load(ctx); return reg ?: Typeface.DEFAULT }
    fun semibold(ctx: Context): Typeface { load(ctx); return semi ?: Typeface.DEFAULT_BOLD }
    fun light(ctx: Context): Typeface { load(ctx); return lite ?: Typeface.DEFAULT }

    /** ganti huruf semua teks: tebal → SemiBold, biasa → Regular (yang sudah Outfit dibiarkan) */
    fun fonts(v: View) {
        if (v is TextView) {
            val t = v.typeface
            if (t !== reg && t !== semi && t !== lite) {
                val bold = t != null && t.isBold
                v.typeface = if (bold) semibold(v.context) else regular(v.context)
            }
        }
        if (v is ViewGroup) for (i in 0 until v.childCount) fonts(v.getChildAt(i))
    }

    /** pasang di Activity setelah setContentView: huruf otomatis + ikon status bar sesuai tema */
    fun install(act: Activity, pal: Pal) {
        load(act)
        val root = act.window.decorView
        act.window.statusBarColor = pal.bg
        act.window.navigationBarColor = pal.bg
        WindowCompat.getInsetsController(act.window, root).apply {
            isAppearanceLightStatusBars = !pal.night
            isAppearanceLightNavigationBars = !pal.night
        }
        fonts(root)
        root.viewTreeObserver.addOnGlobalLayoutListener { fonts(root) }
    }
}
