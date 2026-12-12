package id.bram.cincinlangkah

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/** Detail satu sesi olahraga (mirip ringkasan latihan Fitbit / Google Health). */
class ExerciseActivity : AppCompatActivity() {

    companion object {
        fun open(ctx: Context, start: Long, end: Long, label: String) {
            ctx.startActivity(Intent(ctx, ExerciseActivity::class.java)
                .putExtra("start", start).putExtra("end", end).putExtra("label", label))
        }
    }

    private val night by lazy {
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }
    private val pal by lazy { Pal(night) }
    private fun px(v: Int) = (v * resources.displayMetrics.density).roundToInt()
    private val prefs by lazy { getSharedPreferences("cfg", MODE_PRIVATE) }
    private lateinit var root: LinearLayout
    private var start = 0L
    private var end = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        start = intent.getLongExtra("start", 0L); end = intent.getLongExtra("end", 0L)
        val label = intent.getStringExtra("label") ?: "Olahraga"
        window.statusBarColor = pal.bg
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(18), px(8), px(18), px(28)); setBackgroundColor(pal.bg) }
        root.addView(TextView(this).apply {
            text = "←"; textSize = 24f; setTextColor(pal.fg); setPadding(px(4), px(4), px(16), px(10)); setOnClickListener { finish() }
        })
        root.addView(TextView(this).apply { textSize = 28f; setTextColor(pal.fg); typeface = Typeface.DEFAULT_BOLD; BandIcon.set(this, label) })
        val z = ZoneId.systemDefault()
        val day = Instant.ofEpochMilli(start).atZone(z).toLocalDate()
        val dayTxt = if (day == LocalDate.now()) "Hari ini" else day.format(DateTimeFormatter.ofPattern("EEEE, d MMM", Locale("id", "ID")))
        val tm = DateTimeFormatter.ofPattern("HH:mm")
        root.addView(TextView(this).apply {
            textSize = 15f; setTextColor(pal.muted); setPadding(0, px(4), 0, px(14))
            text = "$dayTxt · ${Instant.ofEpochMilli(start).atZone(z).format(tm)}–${Instant.ofEpochMilli(end).atZone(z).format(tm)}"
        })
        setContentView(ScrollView(this).apply { addView(root); setBackgroundColor(pal.bg) })
        lifecycleScope.launch { load(day) }
    }

    private fun safe(b: () -> Unit) = try { b() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) {}

    private suspend fun load(day: LocalDate) {
        val loading = TextView(this).apply { text = "Memuat…"; setTextColor(pal.muted) }
        root.addView(loading)
        var watch = emptyList<Ycbt.HeartRec>()
        try { watch = WatchData.heart(this, start, end) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) {}
        val db = Db.get(this)
        val (ring, band, bandSteps) = withContext(Dispatchers.IO) { Triple(db.heart(start, end), db.bandHr(start, end), db.bandSteps(start, end).sumOf { it.second }) }
        var tot = WatchData.Totals(null, null, null)
        try { tot = WatchData.totals(this, start, end) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) {}
        var extra = WatchData.extraFor(day)
        if (extra == null) try { extra = WatchData.extra(this, day) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) {}
        root.removeView(loading)

        // detak utama: Fitbit → gelang → cincin
        val hr = when { watch.isNotEmpty() -> watch; band.isNotEmpty() -> band; else -> ring }
        val cfg = Program.cfg(this)
        val age = Program.age(cfg.birth, day)
        val rest = extra?.restingHr ?: 65
        val zones = HrZones(rest, 220 - age)
        val mins = if (hr.isNotEmpty()) HrZones.minutes(zones, hr.filter { it.tsMs in start until end }) else IntArray(4)
        val durMin = ((end - start) / 60_000L).toInt()
        val avg = hr.takeIf { it.isNotEmpty() }?.map { it.hr }?.average()?.roundToInt()
        val mx = hr.maxOfOrNull { it.hr }
        // kalori: Fitbit; kalau tidak ada, perkiraan dari detak (rumus Keytel)
        var kcalEst = false
        val kcal = tot.kcal?.takeIf { it > 0 } ?: avg?.let { a ->
            kcalEst = true
            val w = prefs.getInt("berat", 70).toDouble()
            val perMin = if (cfg.male) (-55.0969 + 0.6309 * a + 0.1988 * w + 0.2017 * age) / 4.184
                         else (-20.4022 + 0.4472 * a - 0.1263 * w + 0.074 * age) / 4.184
            (perMin * durMin).coerceAtLeast(0.0)
        }
        val steps = tot.steps?.takeIf { it > 0 } ?: bandSteps.takeIf { it > 0 }
        val zoneMin = mins[1] + 2 * (mins[2] + mins[3])
        val goal = prefs.getInt("goal", 10000)

        row("Durasi", "$durMin mnt", null)
        row("Energi terbakar", kcal?.let { "${it.roundToInt()} kkal" } ?: "–", if (kcalEst) "perkiraan dari detak" else null)
        row("Jarak", tot.distM?.takeIf { it > 0 }?.let { "%.2f km".format(it / 1000) } ?: "–", null)
        row("Langkah", steps?.let { "%,d".format(it).replace(',', '.') } ?: "–", steps?.let { "${it * 100 / goal.coerceAtLeast(1)}% dari target" })
        row("Detak (rata²)", avg?.let { "$it bpm" } ?: "–", null)
        row("Detak (maks)", mx?.let { "$it bpm" } ?: "–", null)
        row("Cardio load", if (hr.isEmpty()) "–" else CardioLoad.fmt(CardioLoad.trimp(hr.filter { it.tsMs in start until end }, rest, zones.max, cfg.male)), "beban jantung (TRIMP)")
        row("Menit zona", "$zoneMin", "sedang ×1, berat & puncak ×2")

        if (hr.isEmpty()) return
        // kartu zona detak
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(px(16), px(14), px(16), px(14))
            background = GradientDrawable().apply { cornerRadius = px(20).toFloat(); setColor(pal.card) }
        }
        card.addView(TextView(this).apply { text = "Zona detak jantung"; textSize = 20f; typeface = Typeface.DEFAULT_BOLD; setTextColor(pal.fg) })
        card.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM; setPadding(0, px(8), 0, 0)
            addView(TextView(this@ExerciseActivity).apply { text = "$avg"; textSize = 40f; typeface = Typeface.DEFAULT_BOLD; setTextColor(pal.fg) })
            addView(TextView(this@ExerciseActivity).apply { text = " bpm (rata²)"; textSize = 16f; setTextColor(pal.fg); setPadding(0, 0, 0, px(8)) })
        })
        card.addView(TextView(this).apply {
            textSize = 14f; setTextColor(pal.muted); setPadding(0, px(2), 0, px(10))
            text = "Om ${mins[1]} menit di zona sedang, dan ${mins[2] + mins[3]} menit di zona berat & puncak."
        })
        card.addView(HeartZoneView(this, pal).apply {
            dayStart = start; spanMs = (end - start).coerceAtLeast(60_000L); this.zones = zones; hOverride = 200f
            when { watch.isNotEmpty() -> this.watch = watch; band.isNotEmpty() -> this.band = band; else -> pts = ring }
        })
        card.addView(TextView(this).apply {
            text = colorDots("● Ringan   ● Sedang   ● Berat   ● Puncak", HrZones.COLORS); textSize = 12.5f
            setTextColor(pal.muted); gravity = Gravity.CENTER; setPadding(0, px(6), 0, px(10))
        })
        val ranges = listOf("< ${zones.moderate}", "${zones.moderate}–${zones.vigorous - 1}", "${zones.vigorous}–${zones.peak - 1}", "≥ ${zones.peak}")
        val top = mins.maxOrNull()?.coerceAtLeast(1) ?: 1
        for (i in 3 downTo 0) {
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, px(4), 0, px(4)) }
            r.addView(TextView(this).apply { text = colorDots("● ${HrZones.NAMES[i]}", listOf(HrZones.COLORS[i])); textSize = 13f; setTextColor(pal.fg) },
                LinearLayout.LayoutParams(px(80), WRAP_CONTENT))
            r.addView(TextView(this).apply { text = ranges[i]; textSize = 11.5f; setTextColor(pal.muted) }, LinearLayout.LayoutParams(px(64), WRAP_CONTENT))
            val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            bar.addView(View(this).apply { background = GradientDrawable().apply { cornerRadius = px(4).toFloat(); setColor(HrZones.COLORS[i]) } },
                LinearLayout.LayoutParams(0, px(8), mins[i].toFloat().coerceAtLeast(if (mins[i] > 0) top * 0.02f else 0f)))
            bar.addView(View(this), LinearLayout.LayoutParams(0, px(8), (top - mins[i]).toFloat().coerceAtLeast(0f) + 0.001f))
            r.addView(bar, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            r.addView(TextView(this).apply { text = "${mins[i]} mnt"; textSize = 13f; setTextColor(pal.fg); gravity = Gravity.END },
                LinearLayout.LayoutParams(px(60), WRAP_CONTENT))
            card.addView(r)
        }
        card.addView(TextView(this).apply {
            textSize = 11f; setTextColor(pal.muted); setPadding(0, px(8), 0, 0)
            text = "Sumber detak: " + when { watch.isNotEmpty() -> "Fitbit"; band.isNotEmpty() -> "gelang"; else -> "cincin" } +
                " · istirahat $rest · maks ${zones.max} (220 − umur)"
        })
        root.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(16) })
    }

    private fun row(name: String, value: String, note: String?) {
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, px(12), 0, px(12)) }
        r.addView(TextView(this).apply { text = name; textSize = 16f; setTextColor(pal.fg) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        r.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.END
            addView(TextView(this@ExerciseActivity).apply { text = value; textSize = 26f; typeface = Typeface.DEFAULT_BOLD; setTextColor(pal.fg); gravity = Gravity.END })
            if (note != null) addView(TextView(this@ExerciseActivity).apply { text = note; textSize = 12.5f; setTextColor(pal.muted); gravity = Gravity.END })
        })
        root.addView(r)
    }
}
