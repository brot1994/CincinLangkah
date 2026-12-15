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
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/** Halaman detail satu metrik dengan pilihan Hari / Minggu / Bulan. */
class DetailActivity : AppCompatActivity() {

    companion object {
        fun open(ctx: Context, m: Metric, date: LocalDate, mode: Int = 0) {
            ctx.startActivity(Intent(ctx, DetailActivity::class.java)
                .putExtra("metric", m.name).putExtra("date", date.toString()).putExtra("mode", mode))
        }
    }

    private val id = Locale("id", "ID")
    private lateinit var metric: Metric
    private var date: LocalDate = LocalDate.now()
    private var mode = 0 // 0 hari, 1 minggu, 2 bulan
    private var job: Job? = null

    private val night by lazy { Look.nightNow() }
    private val pal by lazy { Pal(night) }
    private fun px(v: Int) = (v * resources.displayMetrics.density).roundToInt()
    private val prefs by lazy { getSharedPreferences("cfg", MODE_PRIVATE) }

    private lateinit var tabs: List<TextView>
    private lateinit var dateLbl: TextView
    private lateinit var nextBtn: TextView
    private lateinit var big: TextView
    private lateinit var sub: TextView
    private lateinit var chartBox: LinearLayout
    private lateinit var listBox: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        metric = Metric.valueOf(intent.getStringExtra("metric") ?: Metric.STEPS.name)
        date = intent.getStringExtra("date")?.let { LocalDate.parse(it) } ?: LocalDate.now()
        mode = savedInstanceState?.getInt("mode") ?: intent.getIntExtra("mode", 0)
        window.statusBarColor = pal.bg
        build()
        load()
    }

    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); out.putInt("mode", mode) }

    // ---------------- UI ----------------
    private fun build() {
        val col = metric.color(pal)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(px(14), px(8), px(14), px(28)); setBackgroundColor(pal.bg)
        }
        // bar atas
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        bar.addView(TextView(this).apply {
            text = "←"; textSize = 24f; setTextColor(pal.fg); setPadding(px(4), px(4), px(16), px(4))
            setOnClickListener { finish() }
        })
        bar.addView(TextView(this).apply {
            text = "${metric.emoji}  ${metric.title}"; textSize = 19f; setTextColor(pal.fg); typeface = Typeface.DEFAULT_BOLD
        })
        root.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = px(10) })

        // Hari | Minggu | Bulan
        val seg = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(px(4), px(4), px(4), px(4))
            background = GradientDrawable().apply { cornerRadius = px(14).toFloat(); setColor(pal.card) }
        }
        tabs = listOf("Hari", "Minggu", "Bulan").mapIndexed { i, t ->
            TextView(this).apply {
                text = t; textSize = 15f; gravity = Gravity.CENTER; setPadding(0, px(9), 0, px(9))
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                setOnClickListener { mode = i; load() }
            }.also { seg.addView(it) }
        }
        root.addView(seg)

        // navigasi tanggal
        val nav = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, px(12), 0, px(6)) }
        nav.addView(circleBtn("‹") { step(-1) })
        dateLbl = TextView(this).apply {
            textSize = 15f; setTextColor(pal.fg); gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            setOnClickListener { date = LocalDate.now(); load() }
        }
        nav.addView(dateLbl)
        nextBtn = circleBtn("›") { step(1) }
        nav.addView(nextBtn)
        root.addView(nav)

        // ringkasan + grafik
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(px(16), px(14), px(16), px(14))
            background = GradientDrawable().apply {
                cornerRadius = px(20).toFloat()
                setColor(androidx.core.graphics.ColorUtils.blendARGB(pal.card, col, if (night) 0.10f else 0.06f))
            }
        }
        big = TextView(this).apply { textSize = 30f; setTextColor(pal.fg); typeface = Typeface.DEFAULT_BOLD }
        sub = TextView(this).apply { textSize = 13f; setTextColor(pal.muted); setPadding(0, px(2), 0, px(10)) }
        chartBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        card.addView(big); card.addView(sub); card.addView(chartBox)
        root.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(4) })

        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, px(10), 0, 0) }
        root.addView(listBox)

        setContentView(ScrollView(this).apply { addView(root); setBackgroundColor(pal.bg) })

        Look.install(this, pal)
    }

    private fun circleBtn(t: String, onClick: () -> Unit) = TextView(this).apply {
        text = t; textSize = 22f; setTextColor(pal.fg); gravity = Gravity.CENTER
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(pal.card) }
        layoutParams = LinearLayout.LayoutParams(px(38), px(38))
        setOnClickListener { onClick() }
    }

    private fun step(dir: Int) {
        val n = when (mode) { 0 -> date.plusDays(dir.toLong()); 1 -> date.plusWeeks(dir.toLong()); else -> date.plusMonths(dir.toLong()) }
        date = if (n > LocalDate.now()) LocalDate.now() else n
        load()
    }

    private fun weekStart(d: LocalDate) = d.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

    private fun dates(): List<LocalDate> = when (mode) {
        1 -> (0..6).map { weekStart(date).plusDays(it.toLong()) }
        else -> (1..date.lengthOfMonth()).map { date.withDayOfMonth(it) }
    }

    private fun label(): String = when (mode) {
        0 -> if (date == LocalDate.now()) "Hari ini" else date.format(DateTimeFormatter.ofPattern("EEEE, d MMM yyyy", id))
        1 -> {
            val a = weekStart(date); val b = a.plusDays(6)
            if (a.month == b.month) "${a.dayOfMonth} – ${b.format(DateTimeFormatter.ofPattern("d MMM yyyy", id))}"
            else "${a.format(DateTimeFormatter.ofPattern("d MMM", id))} – ${b.format(DateTimeFormatter.ofPattern("d MMM yyyy", id))}"
        }
        else -> date.format(DateTimeFormatter.ofPattern("MMMM yyyy", id))
    }

    // ---------------- data ----------------
    private fun load() {
        tabs.forEachIndexed { i, t ->
            val sel = i == mode
            t.setTextColor(if (sel) pal.fg else pal.muted)
            t.typeface = if (sel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            t.background = if (sel) GradientDrawable().apply {
                cornerRadius = px(11).toFloat(); setColor(androidx.core.graphics.ColorUtils.blendARGB(pal.card, pal.fg, 0.14f))
            } else null
        }
        dateLbl.text = label()
        val atEnd = when (mode) { 0 -> date >= LocalDate.now(); 1 -> weekStart(date).plusDays(6) >= LocalDate.now()
            else -> date.withDayOfMonth(date.lengthOfMonth()) >= LocalDate.now() }
        nextBtn.alpha = if (atEnd) 0.3f else 1f
        big.text = "…"; sub.text = ""
        job?.cancel()
        job = lifecycleScope.launch {
            if (mode == 0) showDay() else showPeriod()
        }
    }

    private fun fmt(v: Double?, v2: Double? = null): String {
        if (v == null) return "–"
        return when (metric) {
            Metric.STEPS -> "%,d".format(v.roundToInt()).replace(',', '.')
            Metric.KCAL -> "${v.roundToInt()} kkal"
            Metric.SLEEP -> { val m = v.roundToInt(); "${m / 60}j ${m % 60}m" }
            Metric.HEART -> "${v.roundToInt()} bpm"
            Metric.EXERCISE -> "${v.roundToInt()} mnt"
            Metric.SPO2 -> "${v.roundToInt()}%"
            Metric.BP -> "${v.roundToInt()}/${v2?.roundToInt() ?: "–"}"
            Metric.HRV -> "${v.roundToInt()} ms"
            Metric.RESP -> "${v.roundToInt()}/mnt"
            Metric.STRESS -> "${v.roundToInt()}"
        }
    }

    private val tf = SimpleDateFormat("HH:mm", Locale.US)

    private suspend fun showDay() {
        val d = Daily.detail(this, metric, date)
        val r = d.report
        chartBox.removeAllViews(); listBox.removeAllViews()
        val ds = Report.dayStart(date)
        when (metric) {
            Metric.STEPS, Metric.KCAL -> {
                big.text = if (metric == Metric.STEPS) fmt(r.total) else fmt(r.kcal)
                sub.text = "%.2f km".format(id, r.distKm) +
                    "  ·  💍 ${fmtN(r.ring.sum())}  ·  📱 ${fmtN(r.phoneBest.sum())}"
                chartBox.addView(HourBarsView(this, pal).apply {
                    ring = r.ring; phone = r.phoneBest; watch = r.watch; band = r.band
                    nowHour = if (date == LocalDate.now()) java.time.LocalTime.now().hour else -1
                })
                chartBox.addView(legendRow(listOf(pal.ring to "Cincin", pal.phone to "HP", pal.awake to "${BandIcon.FITBIT} Fitbit", pal.band to "${BandIcon.TOKEN} Gelang")
                    .filter { RingBridge.hasRing(this@DetailActivity) || it.second != "Cincin" }))
                for (h in 23 downTo 0) if (r.fused[h] >= 0.5) listRow("%02d:00".format(h), fmtN(r.fused[h]) + " langkah", null)
            }
            Metric.SLEEP -> {
                val asleep = d.sleep.filter { it.stage in 1..3 }.sumOf { it.durSec } / 60.0
                big.text = fmt(asleep.takeIf { it > 0 })
                if (d.sleep.isEmpty()) sub.text = "belum ada data tidur" else BandIcon.set(sub,
                    "${tf.format(Date(d.sleep.first().startMs))} – ${tf.format(Date(d.sleep.maxOf { it.startMs + it.durSec * 1000L }))}" +
                        "  ·  " + (if (d.sleepFromWatch) "dari ${WatchData.sleepSrc(date)} ${BandIcon.forSrc(WatchData.sleepSrc(date))}" else "dari cincin 💍"))
                chartBox.addView(SleepView(this, pal).apply { segs = d.sleep })
                if (d.sleep.isNotEmpty()) chartBox.addView(TextView(this).apply {
                    text = colorDots("● Nyenyak   ● Ringan   ● REM   ● Terjaga", (1..4).map { pal.stage(it) })
                    textSize = 12.5f; setTextColor(pal.muted); setPadding(0, px(4), 0, 0)
                })
                fun m(st: Int) = d.sleep.filter { it.stage == st }.sumOf { it.durSec } / 60
                if (d.sleep.isNotEmpty()) sleepStats(d.sleep, asleep.roundToInt(), m(1), m(2), m(3), m(4))
                val all = try { WatchData.sleepAll(this, date) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { emptyList() }
                if (all.size >= 2) sleepCompare(all)
            }
            Metric.HEART -> {
                val all = (d.heartRing + d.heartWatch + d.heartBand).filter { it.hr in 25..230 }.sortedBy { it.tsMs }
                val z = heartZones(all)
                big.text = if (all.isEmpty()) "–" else "${all.minOf { it.hr }}–${all.maxOf { it.hr }} bpm"
                sub.text = if (all.isEmpty()) "belum ada data" else all.maxBy { it.hr }.let { m ->
                    "Tertinggi ${m.hr} bpm di zona ${HrZones.NAMES[z.zone(m.hr)].lowercase()} (${tf.format(Date(m.tsMs))}) · rata² ${all.map { it.hr }.average().roundToInt()} · terakhir ${all.last().hr}" }
                chartBox.addView(HeartZoneView(this, pal).apply { pts = d.heartRing; watch = d.heartWatch; band = d.heartBand; dayStart = ds; zones = z })
                chartBox.addView(TextView(this).apply {
                    text = colorDots("● Ringan   ● Sedang   ● Berat   ● Puncak", HrZones.COLORS); textSize = 12.5f
                    setTextColor(pal.muted); gravity = Gravity.CENTER; setPadding(0, px(6), 0, 0)
                })
                chartBox.addView(legendRow(listOf(pal.ring to "Cincin", pal.band to "${BandIcon.TOKEN} Gelang", android.graphics.Color.parseColor("#38BDF8") to "${BandIcon.FITBIT} Fitbit")
                    .filter { (it.second == "Cincin" && d.heartRing.isNotEmpty()) || (it.second.endsWith("Gelang") && d.heartBand.isNotEmpty()) || (it.second.endsWith("Fitbit") && d.heartWatch.isNotEmpty()) }))
                if (all.isNotEmpty()) zoneStats(z, when { d.heartWatch.isNotEmpty() -> d.heartWatch; d.heartBand.isNotEmpty() -> d.heartBand; else -> d.heartRing })
            }
            Metric.EXERCISE -> {
                val mins = d.sessions.sumOf { ((it.second - it.first) / 60_000L).toInt() }
                big.text = if (d.sessions.isEmpty()) "–" else "$mins mnt"
                sub.text = if (d.sessions.isEmpty()) "belum ada olahraga" else "${d.sessions.size} sesi"
                for (s in d.sessions) listRow(s.third, "${tf.format(Date(s.first))}–${tf.format(Date(s.second))} · ${(s.second - s.first) / 60_000} mnt", null) {
                    ExerciseActivity.open(this@DetailActivity, s.first, s.second, s.third)
                }
                try { cardioCard(CardioLoad.week(this, date)) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) {}
            }
            else -> {
                val v = d.vitals
                if (v.isEmpty()) { big.text = "–"; sub.text = "belum ada data" }
                else {
                    val last = v.last()
                    big.text = if (metric == Metric.BP) "${last.v1}/${last.v2}" else fmt(last.v1.toDouble())
                    sub.text = "terakhir ${tf.format(Date(last.tsMs))}" +
                        if (metric != Metric.BP && v.size > 1) " · ${v.minOf { it.v1 }}–${v.maxOf { it.v1 }}" else ""
                }
                chartBox.addView(SparkView(this, pal).apply {
                    color = this@DetailActivity.metric.color(this@DetailActivity.pal); dayStart = ds; hOverride = 130f
                    a = v.map { it.tsMs to it.v1 }
                    b = if (metric == Metric.BP) v.map { it.tsMs to it.v2 } else emptyList()
                })
                if (metric == Metric.STRESS && v.isNotEmpty()) stressStats(v.map { it.v1 })
                for (x in v.reversed()) listRow(tf.format(Date(x.tsMs)) + when (x.kind) { "bpcuff" -> "  🩺 manset"; "bpest" -> "  ≈ perkiraan"; else -> "" },
                    if (metric == Metric.BP) "${x.v1}/${x.v2}" else fmt(x.v1.toDouble()), null)
                if (metric == Metric.BP && v.any { it.kind == "bpest" }) listBox.addView(TextView(this).apply {
                    text = "≈ = perkiraan dari detak gelang memakai rumus kalibrasi pribadi (bukan hasil ukur tensi)."
                    textSize = 11f; setTextColor(pal.muted); setPadding(px(4), px(2), px(4), px(8))
                })
            }
        }
    }

    private suspend fun showPeriod() {
        val ds = dates()
        val vals = ds.map { Daily.value(this, metric, it) }
        chartBox.removeAllViews(); listBox.removeAllViews()
        val has = vals.filter { it.v != null }
        if (has.isEmpty()) { big.text = "–"; sub.text = "belum ada data" }
        else when {
            metric == Metric.BP -> {
                big.text = fmt(has.map { it.v!! }.average(), has.mapNotNull { it.v2 }.average())
                sub.text = "rata² · ${has.size} hari ada data"
            }
            metric.additive -> {
                big.text = fmt(has.map { it.v!! }.average())
                sub.text = "rata² per hari · total ${fmt(has.sumOf { it.v!! })} · ${has.size} hari"
            }
            else -> {
                big.text = fmt(has.map { it.v!! }.average())
                val lo = has.mapNotNull { it.lo }.minOrNull(); val hi = has.mapNotNull { it.hi }.maxOrNull()
                sub.text = "rata²" + (if (lo != null && hi != null && metric != Metric.SLEEP) " · ${fmt(lo)} – ${fmt(hi)}" else "") +
                    " · ${has.size} hari"
            }
        }
        chartBox.addView(PeriodBarsView(this, pal).apply {
            this.vals = vals; metric = this@DetailActivity.metric; color = this@DetailActivity.metric.color(this@DetailActivity.pal)
            onPick = { d -> date = d; mode = 0; load() }
        })
        chartBox.addView(TextView(this).apply {
            text = "Ketuk batang untuk membuka harinya"; textSize = 11f; setTextColor(pal.muted); setPadding(0, px(4), 0, 0)
        })
        for (v in vals.reversed()) if (v.v != null) {
            listRow(v.date.format(DateTimeFormatter.ofPattern("EEE, d MMM", id)), fmt(v.v, v.v2), null) {
                date = v.date; mode = 0; load()
            }
        }
    }

    // ---------------- kartu statistik (gaya QWatch) ----------------
    private val green = android.graphics.Color.parseColor("#2ECC71")
    private val amber = android.graphics.Color.parseColor("#F2994A")
    private fun hm(min: Int) = "${min / 60}j ${min % 60}m"

    /** kotak statistik 2 kolom: (judul, rujukan, nilai, label status, warna status) */
    private fun statGrid(items: List<Array<Any?>>) {
        for (pair in items.chunked(2)) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            pair.forEachIndexed { i, it ->
                val box = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL; setPadding(px(14), px(10), px(12), px(12))
                    background = GradientDrawable().apply { cornerRadius = px(16).toFloat(); setColor(pal.card) }
                }
                val tint = it.getOrNull(5) as Int?
                if (tint != null) box.background = GradientDrawable().apply {
                    cornerRadius = px(16).toFloat(); setColor(pal.card); setStroke(px(2), tint)
                }
                box.addView(TextView(this).apply {
                    text = if (tint != null) colorDots(it[0] as String, listOf(tint)) else it[0] as String
                    textSize = 13.5f; setTextColor(pal.fg)
                })
                (it[1] as String?)?.let { r -> box.addView(TextView(this).apply { text = r; textSize = 11f; setTextColor(pal.muted) }) }
                val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, px(6), 0, 0) }
                line.addView(TextView(this).apply {
                    text = it[2] as String; textSize = 22f; setTextColor(pal.fg); typeface = Typeface.DEFAULT_BOLD
                    layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                })
                (it[3] as String?)?.let { b ->
                    val col = it[4] as Int
                    line.addView(TextView(this).apply {
                        text = b; textSize = 10.5f; setTextColor(android.graphics.Color.WHITE); setPadding(px(7), px(2), px(7), px(2))
                        background = GradientDrawable().apply { cornerRadius = px(6).toFloat(); setColor(col) }
                    })
                }
                box.addView(line)
                row.addView(box, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { if (i == 0) marginEnd = px(8) })
            }
            if (pair.size == 1) row.addView(View(this), LinearLayout.LayoutParams(0, 0, 1f))
            listBox.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = px(8) })
        }
    }

    /** Perbandingan tidur antar perangkat (kalau malam itu memakai lebih dari satu) */
    private fun sleepCompare(all: List<WatchData.SleepSrc>) {
        listBox.addView(TextView(this).apply {
            text = "📊 Perbandingan perangkat"; textSize = 16f; setTextColor(pal.fg); typeface = Typeface.DEFAULT_BOLD
            setPadding(px(4), px(14), 0, px(4))
        })
        // grafik tahap tidur tiap perangkat, sumbu waktu disamakan
        val sp = all.flatMap { it.segs }
        val t0 = sp.minOf { it.startMs }; val t1 = sp.maxOf { it.startMs + it.durSec * 1000L }
        for (src in all) {
            listBox.addView(TextView(this).apply { textSize = 13f; BandIcon.set(this, src.label); setTextColor(pal.muted); setPadding(px(4), px(6), 0, 0) })
            listBox.addView(SleepView(this, pal).apply { segs = src.segs; rangeStart = t0; rangeEnd = t1 },
                LinearLayout.LayoutParams(MATCH_PARENT, px(70)))
        }
        // tabel angka
        fun mins(l: List<Ycbt.SleepSeg>, st: Int) = l.filter { it.stage == st }.sumOf { it.durSec } / 60
        val rows = ArrayList<List<String>>()
        rows += listOf("") + all.map { it.label }
        rows += listOf("Total tidur") + all.map { a -> hm(a.segs.filter { it.stage in 1..3 }.sumOf { it.durSec } / 60) }
        rows += listOf("Nyenyak") + all.map { hm(mins(it.segs, 1)) }
        rows += listOf("Ringan") + all.map { hm(mins(it.segs, 2)) }
        rows += listOf("REM") + all.map { hm(mins(it.segs, 3)) }
        rows += listOf("Terjaga") + all.map { hm(mins(it.segs, 4)) }
        rows += listOf("Tidur") + all.map { a -> a.segs.filter { it.stage in 1..3 }.minOfOrNull { it.startMs }?.let { tf.format(Date(it)) } ?: "–" }
        rows += listOf("Bangun") + all.map { a -> a.segs.filter { it.stage in 1..3 }.maxOfOrNull { it.startMs + it.durSec * 1000L }?.let { tf.format(Date(it)) } ?: "–" }
        rows += listOf("Detak tidur") + all.map { a -> a.hr.filter { it in 30..150 }.takeIf { it.isNotEmpty() }?.average()?.roundToInt()?.let { "$it bpm" } ?: "–" }
        val table = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(px(12), px(10), px(12), px(10))
            background = GradientDrawable().apply { cornerRadius = px(16).toFloat(); setColor(pal.card) }
        }
        rows.forEachIndexed { i, r ->
            val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, px(5), 0, px(5)) }
            r.forEachIndexed { j, cell ->
                line.addView(TextView(this).apply {
                    textSize = if (i == 0) 12f else 13.5f
                    BandIcon.set(this, cell)
                    setTextColor(if (i == 0 || j == 0) pal.muted else pal.fg)
                    if (i > 0 && j > 0) typeface = Typeface.DEFAULT_BOLD
                    gravity = if (j == 0) Gravity.START else Gravity.END
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, if (j == 0) 1.2f else 1f))
            }
            table.addView(line)
        }
        listBox.addView(table, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(8) })
        listBox.addView(TextView(this).apply {
            text = "Yang dipakai di ringkasan: Fitbit → gelang → cincin. Selisih antar alat wajar karena tiap alat punya cara sendiri menentukan tahap tidur."
            textSize = 11f; setTextColor(pal.muted); setPadding(px(4), px(4), px(4), px(8))
        })
    }

    private suspend fun sleepStats(segs: List<Ycbt.SleepSeg>, asleep: Int, deep: Int, light: Int, rem: Int, awake: Int) {
        val sl = segs.filter { it.stage in 1..3 }
        val bed = sl.minOf { it.startMs }; val wake = sl.maxOf { it.startMs + it.durSec * 1000L }
        val wakeups = segs.count { it.stage == 4 && it.startMs > bed && it.startMs < wake }
        // blok nyenyak = segmen nyenyak beruntun (celah ≤ 2 menit digabung)
        val blocks = ArrayList<Long>(); var curEnd = -1L
        for (sg in segs.filter { it.stage == 1 }.sortedBy { it.startMs }) {
            val end = sg.startMs + sg.durSec * 1000L
            if (curEnd >= 0 && sg.startMs - curEnd <= 120_000L && blocks.isNotEmpty()) blocks[blocks.size - 1] += sg.durSec / 60L
            else blocks += sg.durSec / 60L
            curEnd = end
        }
        val avgBlock = if (blocks.isEmpty()) 0.0 else blocks.average()
        val cont = (40 + 3 * avgBlock - 4 * wakeups).roundToInt().coerceIn(0, 100)
        val pDeep = if (asleep > 0) deep * 100 / asleep else 0
        val pLight = if (asleep > 0) light * 100 / asleep else 0
        // detak saat tidur: Fitbit → gelang → cincin
        var fHr = emptyList<Ycbt.HeartRec>()
        try { fHr = WatchData.heart(this, bed, wake) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) {}
        val hr = (if (fHr.size >= 10) fHr else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            Db.get(this@DetailActivity).let { db -> db.bandHr(bed, wake).ifEmpty { db.heart(bed, wake) } }
        }).map { it.hr }.filter { it in 30..150 }
        // detak istirahat saat tidur = rata-rata 10% terendah
        val restHr = hr.sorted().let { s -> if (s.size >= 10) s.take(s.size / 10).average().roundToInt() else null }
        fun st(ok: Boolean, lo: Boolean) = if (ok) "Normal" else if (lo) "Rendah" else "Tinggi"
        fun sc(ok: Boolean) = if (ok) green else amber
        listBox.addView(TextView(this).apply {
            text = "${tf.format(Date(bed))} – ${tf.format(Date(wake))}"; textSize = 13f; setTextColor(pal.muted); setPadding(px(4), 0, 0, px(6))
        })
        statGrid(listOf(
            arrayOf<Any?>("Total tidur", "Rujukan 6–10 jam", hm(asleep), if (asleep in 360..600) "Normal" else if (asleep < 360) "Kurang" else "Lebih", sc(asleep in 360..600)),
            arrayOf<Any?>("Kontinuitas nyenyak", "Rujukan 70–100", "$cont", st(cont >= 70, true), sc(cont >= 70)),
            arrayOf<Any?>("Porsi nyenyak", "Rujukan 20–60%", "$pDeep%", st(pDeep in 20..60, pDeep < 20), sc(pDeep in 20..60)),
            arrayOf<Any?>("Porsi ringan", "Rujukan ±50%", "$pLight%", st(pLight <= 60, false), sc(pLight <= 60)),
            arrayOf<Any?>("● Nyenyak", null, hm(deep), null, null, pal.stage(1)),
            arrayOf<Any?>("● Ringan", null, hm(light), null, null, pal.stage(2)),
            arrayOf<Any?>("● REM", null, hm(rem), null, null, pal.stage(3)),
            arrayOf<Any?>("● Terjaga", "$wakeups× terbangun", hm(awake), null, null, pal.stage(4)),
            *(GHealth.skinTempCached(this@DetailActivity)[date]?.let { v ->
                val week = GHealth.skinTempCached(this@DetailActivity).filterKeys { it > date.minusDays(7) && it <= date }.toSortedMap()
                arrayOf(arrayOf<Any?>("🌡 Suhu kulit", "dari normalmu · 7 malam: " + week.values.joinToString(" ") { "%+.1f".format(it) },
                    GHealth.fmtSkin(v), if (v >= 1.0) "Tinggi" else if (v <= -1.0) "Rendah" else "Normal", sc(kotlin.math.abs(v) < 1.0)))
            } ?: emptyArray()),
            arrayOf<Any?>("❤ Detak saat tidur", if (hr.isEmpty()) null else "${hr.min()}–${hr.max()} bpm" + (restHr?.let { " · terendah ±$it" } ?: ""),
                if (hr.isEmpty()) "–" else "${hr.average().roundToInt()} bpm", null, null),
        ))
        listBox.addView(TextView(this).apply {
            text = "Kontinuitas = panjang rata-rata blok tidur nyenyak dikurangi jumlah terbangun (hitungan aplikasi ini, bukan angka QWatch)."
            textSize = 11f; setTextColor(pal.muted); setPadding(px(4), px(2), px(4), px(8))
        })
    }

    /** batas zona: detak istirahat (Fitbit, atau perkiraan dari data hari itu) & detak maks 220 − umur */
    private fun heartZones(all: List<Ycbt.HeartRec>): HrZones {
        val age = Program.age(Program.cfg(this).birth, date)
        val rest = WatchData.extraFor(date)?.restingHr
            ?: all.map { it.hr }.sorted().let { s -> if (s.size >= 10) s[s.size / 10] else null }
            ?: 65
        return HrZones(rest, 220 - age)
    }

    private fun zoneStats(z: HrZones, l: List<Ycbt.HeartRec>) {
        val mins = HrZones.minutes(z, l)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(px(14), px(12), px(14), px(12))
            background = GradientDrawable().apply { cornerRadius = px(16).toFloat(); setColor(pal.card) }
        }
        box.addView(TextView(this).apply { text = "Waktu di zona detak"; textSize = 16f; typeface = Typeface.DEFAULT_BOLD; setTextColor(pal.fg) })
        box.addView(TextView(this).apply {
            text = "Detak istirahat ${z.rest} · maks ${z.max} (220 − umur)"; textSize = 11.5f; setTextColor(pal.muted); setPadding(0, px(2), 0, px(8))
        })
        val ranges = listOf("< ${z.moderate}", "${z.moderate}–${z.vigorous - 1}", "${z.vigorous}–${z.peak - 1}", "≥ ${z.peak}")
        val top = mins.maxOrNull()?.coerceAtLeast(1) ?: 1
        for (i in 3 downTo 0) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, px(4), 0, px(4)) }
            row.addView(TextView(this).apply {
                text = colorDots("● ${HrZones.NAMES[i]}", listOf(HrZones.COLORS[i])); textSize = 13f; setTextColor(pal.fg)
            }, LinearLayout.LayoutParams(px(80), WRAP_CONTENT))
            row.addView(TextView(this).apply { text = ranges[i]; textSize = 11.5f; setTextColor(pal.muted) }, LinearLayout.LayoutParams(px(64), WRAP_CONTENT))
            val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            bar.addView(View(this).apply { background = GradientDrawable().apply { cornerRadius = px(4).toFloat(); setColor(HrZones.COLORS[i]) } },
                LinearLayout.LayoutParams(0, px(8), mins[i].toFloat().coerceAtLeast(if (mins[i] > 0) top * 0.02f else 0f)))
            bar.addView(View(this), LinearLayout.LayoutParams(0, px(8), (top - mins[i]).toFloat().coerceAtLeast(0f) + 0.001f))
            row.addView(bar, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            row.addView(TextView(this).apply {
                text = if (mins[i] >= 60) "${mins[i] / 60} j ${mins[i] % 60} m" else "${mins[i]} mnt"; textSize = 13f; setTextColor(pal.fg); gravity = Gravity.END
            }, LinearLayout.LayoutParams(px(70), WRAP_CONTENT))
            box.addView(row)
        }
        listBox.addView(box, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = px(10) })
    }

    /** kartu cardio load mingguan: progres terhadap target + batang 7 hari */
    private fun cardioCard(w: CardioLoad.Week) {
        val red = android.graphics.Color.parseColor("#F87171"); val col = android.graphics.Color.parseColor("#34D399")
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(px(14), px(12), px(14), px(12))
            background = GradientDrawable().apply { cornerRadius = px(16).toFloat(); setColor(pal.card) }
        }
        box.addView(TextView(this).apply { text = "❤️ Cardio load mingguan"; textSize = 16f; typeface = Typeface.DEFAULT_BOLD; setTextColor(pal.fg) })
        box.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM; setPadding(0, px(6), 0, 0)
            addView(TextView(this@DetailActivity).apply { text = CardioLoad.fmt(w.load); textSize = 34f; typeface = Typeface.DEFAULT_BOLD; setTextColor(pal.fg) })
            addView(TextView(this@DetailActivity).apply {
                text = if (w.lo != null) "  / target ${CardioLoad.fmt(w.lo)}–${CardioLoad.fmt(w.hi!!)}" else "  7 hari terakhir"
                textSize = 14f; setTextColor(pal.muted); setPadding(0, 0, 0, px(7))
            })
        })
        // bilah progres: zona target diarsir
        if (w.lo != null && w.hi != null) {
            val top = maxOf(w.hi * 1.25, w.load * 1.05)
            val bar = android.widget.FrameLayout(this)
            bar.addView(View(this).apply { background = GradientDrawable().apply { cornerRadius = px(5).toFloat(); setColor(pal.grid) } },
                android.widget.FrameLayout.LayoutParams(MATCH_PARENT, px(10)))
            bar.post {
                val wpx = bar.width
                bar.addView(View(this).apply { background = GradientDrawable().apply { setColor(androidx.core.graphics.ColorUtils.setAlphaComponent(col, 70)) } },
                    android.widget.FrameLayout.LayoutParams(((w.hi - w.lo) / top * wpx).toInt(), px(10)).apply { leftMargin = (w.lo / top * wpx).toInt() })
                bar.addView(View(this).apply { background = GradientDrawable().apply { cornerRadius = px(5).toFloat(); setColor(if (w.load > w.hi) red else col) } },
                    android.widget.FrameLayout.LayoutParams((w.load / top * wpx).toInt().coerceAtLeast(px(4)), px(10)))
            }
            box.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, px(10)).apply { topMargin = px(6) })
        }
        box.addView(TextView(this).apply {
            text = w.status; textSize = 13f; setPadding(0, px(8), 0, px(8))
            setTextColor(when { w.lo == null -> pal.muted; w.load > w.hi!! -> red; w.load < w.lo -> amber; else -> green })
        })
        // batang harian 7 hari
        val mx = (w.days.mapNotNull { it.second }.maxOrNull() ?: 1.0).coerceAtLeast(1.0)
        val bars = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM }
        for ((dd, v) in w.days) bars.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
            addView(TextView(this@DetailActivity).apply { text = v?.let { CardioLoad.fmt(it) } ?: "–"; textSize = 10.5f; setTextColor(pal.muted); gravity = Gravity.CENTER })
            addView(View(this@DetailActivity).apply { background = GradientDrawable().apply { cornerRadius = px(4).toFloat(); setColor(if (dd == date) col else androidx.core.graphics.ColorUtils.setAlphaComponent(col, 140)) } },
                LinearLayout.LayoutParams(px(16), (px(70) * ((v ?: 0.0) / mx)).toInt().coerceAtLeast(px(2))))
            addView(TextView(this@DetailActivity).apply {
                text = dd.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, Locale("id", "ID")).take(3); textSize = 11f; setTextColor(pal.muted); gravity = Gravity.CENTER
            })
        }, LinearLayout.LayoutParams(0, px(105), 1f))
        box.addView(bars)
        box.addView(TextView(this).apply {
            textSize = 11f; setTextColor(pal.muted); setPadding(0, px(8), 0, 0)
            text = "Dihitung dari detak (Fitbit → gelang → cincin) dengan rumus TRIMP. Target = rata-rata 4 minggu × 0,8–1,3. " +
                "Angka bisa sedikit beda dari Fitbit."
        })
        listBox.addView(box, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(8); bottomMargin = px(10) })
    }

    private fun stressStats(v: List<Int>) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(px(14), px(12), px(14), px(12))
            background = GradientDrawable().apply { cornerRadius = px(16).toFloat(); setColor(pal.card) }
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((t, x) in listOf("Rata-rata" to v.average().roundToInt(), "Minimum" to v.min(), "Maksimum" to v.max())) {
            row.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                addView(TextView(this@DetailActivity).apply { text = "$x"; textSize = 24f; setTextColor(pal.fg); typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER })
                addView(TextView(this@DetailActivity).apply { text = t; textSize = 12f; setTextColor(pal.muted); gravity = Gravity.CENTER })
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        box.addView(row)
        val cats = listOf(
            Triple("Rileks 0–29", 0..29, android.graphics.Color.parseColor("#3B82F6")),
            Triple("Normal 30–59", 30..59, android.graphics.Color.parseColor("#22D3EE")),
            Triple("Sedang 60–79", 60..79, android.graphics.Color.parseColor("#FBBF24")),
            Triple("Tinggi 80–100", 80..100, android.graphics.Color.parseColor("#F97316")),
        )
        val cnt = cats.map { (_, r, _) -> v.count { it in r } }
        val dist = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, px(12), 0, 0) }
        dist.addView(DonutView(this, pal).apply { parts = cnt.zip(cats).map { (n, c) -> n.toDouble() to c.third } },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val leg = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        cats.forEachIndexed { i, (t, _, col) ->
            val l = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, px(5), 0, px(5)) }
            l.addView(TextView(this).apply { text = "●  $t"; textSize = 13f; setTextColor(col); layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f) })
            l.addView(TextView(this).apply { text = "${cnt[i] * 100 / v.size}%"; textSize = 13f; setTextColor(pal.fg); typeface = Typeface.DEFAULT_BOLD })
            leg.addView(l)
        }
        dist.addView(leg, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.4f))
        box.addView(dist)
        listBox.addView(box, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = px(8) })
    }

    private fun fmtN(v: Double) = "%,d".format(v.roundToInt()).replace(',', '.')

    private fun legendRow(items: List<Pair<Int, String>>) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; setPadding(0, px(6), 0, 0)
        for ((c, t) in items) addView(TextView(this@DetailActivity).apply {
            textSize = 12f; BandIcon.set(this, "●  $t"); setTextColor(c); setPadding(0, 0, px(16), 0)
        })
    }

    private fun listRow(left: String, right: String, dot: Int?, onClick: (() -> Unit)? = null) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(px(14), px(12), px(14), px(12))
            background = GradientDrawable().apply { cornerRadius = px(14).toFloat(); setColor(pal.card) }
            if (onClick != null) setOnClickListener { onClick() }
        }
        row.addView(TextView(this).apply {
            textSize = 14f; BandIcon.set(this, left); setTextColor(dot ?: pal.fg)
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        })
        row.addView(TextView(this).apply { text = right + if (onClick != null) "  ›" else ""; textSize = 14f; setTextColor(pal.fg); typeface = Typeface.DEFAULT_BOLD })
        listBox.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = px(6) })
    }
}
