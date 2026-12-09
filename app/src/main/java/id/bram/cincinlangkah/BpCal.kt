package id.bram.cincinlangkah

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Kalibrasi tensi pribadi: pasangan (tensimeter manset, detak & HRV gelang saat itu).
 * Dari ≥10 pasangan dibuat rumus linier SYS/DIA = a + b·detak (b "diciutkan" ke 0 kalau datanya
 * tidak mendukung), lalu diuji dengan leave-one-out supaya ketahuan rata-rata melesetnya.
 */
object BpCal {
    const val MIN_PAIRS = 10
    const val MAX_MAE = 10.0     // rumus dianggap layak kalau rata-rata meleset sistolik ≤ 10 mmHg

    class Pair(val ts: Long, val sys: Int, val dia: Int, val hr: Int?, val rmssd: Int?, val ringSys: Int?, val ringDia: Int?,
               val hrSrc: String? = null) {
        fun json() = JSONObject().put("t", ts).put("s", sys).put("d", dia).put("h", hr ?: -1).put("r", rmssd ?: -1)
            .put("rs", ringSys ?: -1).put("rd", ringDia ?: -1).apply { if (hrSrc != null) put("hs", hrSrc) }
        companion object {
            fun of(j: JSONObject) = Pair(j.getLong("t"), j.getInt("s"), j.getInt("d"),
                j.optInt("h", -1).takeIf { it > 0 }, j.optInt("r", -1).takeIf { it > 0 },
                j.optInt("rs", -1).takeIf { it > 0 }, j.optInt("rd", -1).takeIf { it > 0 },
                j.optString("hs", "").takeIf { it.isNotEmpty() })
        }
    }

    class Line(val a: Double, val b: Double) { fun at(x: Double) = a + b * x }
    class Model(val n: Int, val sys: Line, val dia: Line, val maeSys: Double, val maeDia: Double,
                val maeMeanSys: Double, val ringMae: Double?, val ringN: Int,
                val hrMin: Double, val hrMax: Double, val sysMean: Double, val diaMean: Double,
                val sysLo: Int, val sysHi: Int, val diaLo: Int, val diaHi: Int) {
        val ok get() = n >= MIN_PAIRS && maeSys <= MAX_MAE
        /** detak benar-benar membantu menebak tensi? kalau tidak, pakai rata-rata manset saja */
        val hrHelps get() = maeSys < maeMeanSys - 0.5
        /** perkiraan: detak dibatasi ke rentang saat kalibrasi (tidak menebak di luar data),
         *  hasil dibatasi ke rentang manset yang pernah terukur */
        fun est(hr: Double): kotlin.Pair<Int, Int> {
            if (!hrHelps) return sysMean.roundToInt() to diaMean.roundToInt()
            val x = hr.coerceIn(hrMin, hrMax)
            return sys.at(x).roundToInt().coerceIn(sysLo, sysHi) to dia.at(x).roundToInt().coerceIn(diaLo, diaHi)
        }
    }

    private fun p(ctx: Context) = ctx.getSharedPreferences("bpcal", Context.MODE_PRIVATE)

    fun pairs(ctx: Context): List<Pair> = try {
        val a = JSONArray(p(ctx).getString("pairs", "[]"))
        (0 until a.length()).map { Pair.of(a.getJSONObject(it)) }
    } catch (_: Exception) { emptyList() }

    private fun save(ctx: Context, l: List<Pair>) {
        p(ctx).edit().putString("pairs", JSONArray().apply { l.forEach { put(it.json()) } }.toString()).apply()
    }

    /** Simpan hasil manset (+ data gelang & cincin terdekat). Hasil manset juga masuk ke data tensi. */
    fun add(ctx: Context, sys: Int, dia: Int, hr: Int?, rmssd: Int?, hrSrc: String? = if (hr != null) "gelang" else null) {
        val now = System.currentTimeMillis()
        val db = Db.get(ctx)
        // tensi cincin terdekat (±90 menit)
        val ring = db.vitals("bp", now - 90 * 60_000L, now + 60_000L).filter { it.v1 in 70..230 }
            .minByOrNull { abs(it.tsMs - now) }
        save(ctx, pairs(ctx) + Pair(now, sys, dia, hr, rmssd, ring?.v1, ring?.v2, hrSrc))
        db.putVitals(listOf(Ycbt.Vital(now, "bpcuff", sys, dia)))
        logAll(ctx)
    }

    /** tulis semua data kalibrasi + rumus ke log (untuk cadangan / dicek) */
    fun logAll(ctx: Context) {
        val l = pairs(ctx); if (l.isEmpty()) return
        val f = java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.getDefault())
        AppLog.d("🩺 Data kalibrasi tensi (${l.size}):")
        for (p in l) AppLog.d("🩺 ${f.format(java.util.Date(p.ts))} manset ${p.sys}/${p.dia} ❤${p.hr ?: "-"}${if (p.hrSrc == "fitbit") "(Fitbit)" else ""} hrv ${p.rmssd ?: "-"}" +
            (p.ringSys?.let { " 💍$it/${p.ringDia}" } ?: ""))
        model(ctx)?.let { m ->
            AppLog.d("🩺 rata² %.0f/%.0f, detak %.0f–%.0f, rumus SYS=%.1f%+.2f×detak DIA=%.1f%+.2f×detak, meleset ±%.1f/%.1f (rata² saja ±%.1f), %s".format(
                m.sysMean, m.diaMean, m.hrMin, m.hrMax, m.sys.a, m.sys.b, m.dia.a, m.dia.b, m.maeSys, m.maeDia, m.maeMeanSys,
                if (m.hrHelps) "pakai rumus detak" else "pakai rata-rata"))
        }
        for (f in fits(ctx)) AppLog.d("🩺 rumus ${f.name}: ${f.n} data, meleset ±%.1f/%.1f (rata² saja ±%.1f)%s".format(
            f.maeSys, f.maeDia, f.maeMean, if (f.helps) " ✔ membantu" else ""))
        best(ctx)?.let { AppLog.d("🩺 dipakai: ${it.name}") }
    }

    /** detak Fitbit (Health Connect) rata-rata di sekitar waktu [ts]: −5 … +2 menit; null kalau < 3 titik */
    suspend fun fitbitHr(ctx: Context, ts: Long): Int? = try {
        WatchData.heart(ctx, ts - 5 * 60_000L, ts + 2 * 60_000L).map { it.hr }.takeIf { it.size >= 3 }?.average()?.roundToInt()
    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }

    /** data kalibrasi tanpa detak (gelang tidak terbaca) diisi dari detak Fitbit begitu datanya sudah masuk Health Connect */
    suspend fun fillFromWatch(ctx: Context): Int {
        val l = pairs(ctx)
        val now = System.currentTimeMillis()
        var n = 0
        val out = l.map { p ->
            if (p.hr != null || now - p.ts > 2 * 86_400_000L) p
            else fitbitHr(ctx, p.ts)?.let { h -> n++; Pair(p.ts, p.sys, p.dia, h, p.rmssd, p.ringSys, p.ringDia, "fitbit") } ?: p
        }
        if (n > 0) { save(ctx, out); AppLog.d("🩺 $n data kalibrasi dilengkapi detak Fitbit") }
        return n
    }

    fun removeLast(ctx: Context) { val l = pairs(ctx); if (l.isNotEmpty()) save(ctx, l.dropLast(1)) }

    /** regresi linier satu peubah dengan penyusutan kemiringan (ridge) */
    private fun fit(x: List<Double>, y: List<Double>, lambda: Double = 30.0): Line {
        val mx = x.average(); val my = y.average()
        val sxy = x.indices.sumOf { (x[it] - mx) * (y[it] - my) }
        val sxx = x.sumOf { (it - mx) * (it - mx) }
        val b = sxy / (sxx + lambda * x.size)
        return Line(my - b * mx, b)
    }

    private fun loo(x: List<Double>, y: List<Double>): Double = x.indices.map { i ->
        val xs = x.filterIndexed { j, _ -> j != i }; val ys = y.filterIndexed { j, _ -> j != i }
        abs(fit(xs, ys).at(x[i]) - y[i])
    }.average()

    private fun looMean(y: List<Double>): Double = y.indices.map { i -> abs(y.filterIndexed { j, _ -> j != i }.average() - y[i]) }.average()

    fun model(ctx: Context): Model? {
        val all = pairs(ctx)
        val l = all.filter { it.hr != null }
        val rp = all.filter { it.ringSys != null }
        val ringMae = rp.takeIf { it.isNotEmpty() }?.map { abs(it.ringSys!! - it.sys).toDouble() }?.average()
        if (l.size < 3) return null
        val x = l.map { it.hr!!.toDouble() }
        val ys = l.map { it.sys.toDouble() }; val yd = l.map { it.dia.toDouble() }
        return Model(l.size, fit(x, ys), fit(x, yd), loo(x, ys), loo(x, yd), looMean(ys), ringMae, rp.size,
            x.min(), x.max(), ys.average(), yd.average(),
            l.minOf { it.sys }, l.maxOf { it.sys }, l.minOf { it.dia }, l.maxOf { it.dia })
    }

    // ───────────── rumus banyak-masukan (tahap 1) ─────────────
    // Masukan yang bisa dipakai: detak gelang, tensi cincin, jam (pola harian). Semua kombinasi dicoba,
    // dinilai dengan leave-one-out; yang dipakai hanya kalau benar-benar lebih baik dari rata-rata manset.

    enum class Feat(val label: String) { HR("detak"), RING("tensi cincin"), HOUR("jam") }

    private fun hourOf(ts: Long): Double {
        val t = Instant.ofEpochMilli(ts).atZone(ZoneId.systemDefault())
        return t.hour + t.minute / 60.0
    }

    /** baris masukan untuk satu target (sistolik/diastolik); null kalau masukannya tidak lengkap */
    private fun row(feats: List<Feat>, hr: Double?, ring: Double?, hour: Double): DoubleArray? {
        val r = ArrayList<Double>()
        for (f in feats) when (f) {
            Feat.HR -> r += hr ?: return null
            Feat.RING -> r += ring ?: return null
            Feat.HOUR -> { r += kotlin.math.sin(2 * Math.PI * hour / 24); r += kotlin.math.cos(2 * Math.PI * hour / 24) }
        }
        return r.toDoubleArray()
    }

    class Lin(val mean: DoubleArray, val sd: DoubleArray, val beta: DoubleArray, val y0: Double,
              val lo: DoubleArray, val hi: DoubleArray) {
        fun at(x: DoubleArray): Double {
            var v = y0
            for (j in x.indices) v += beta[j] * ((x[j].coerceIn(lo[j], hi[j]) - mean[j]) / sd[j])
            return v
        }
    }

    /** regresi ridge (masukan distandarkan) */
    private fun ridge(xs: List<DoubleArray>, y: List<Double>, lambda: Double = 1.0): Lin {
        val n = xs.size; val k = xs.firstOrNull()?.size ?: 0
        val mean = DoubleArray(k) { j -> xs.sumOf { it[j] } / n }
        val sd = DoubleArray(k) { j -> kotlin.math.sqrt(xs.sumOf { (it[j] - mean[j]).let { d -> d * d } } / n).coerceAtLeast(1e-6) }
        val lo = DoubleArray(k) { j -> xs.minOf { it[j] } }; val hi = DoubleArray(k) { j -> xs.maxOf { it[j] } }
        val ym = y.average()
        if (k == 0) return Lin(mean, sd, DoubleArray(0), ym, lo, hi)
        val z = xs.map { r -> DoubleArray(k) { j -> (r[j] - mean[j]) / sd[j] } }
        val a = Array(k) { i -> DoubleArray(k) { j -> z.sumOf { it[i] * it[j] } + if (i == j) lambda * n else 0.0 } }
        val b = DoubleArray(k) { i -> z.indices.sumOf { r -> z[r][i] * (y[r] - ym) } }
        // eliminasi Gauss
        for (c in 0 until k) {
            val piv = (c until k).maxBy { abs(a[it][c]) }
            val t = a[c]; a[c] = a[piv]; a[piv] = t; val tb = b[c]; b[c] = b[piv]; b[piv] = tb
            for (r in c + 1 until k) { val f = a[r][c] / a[c][c]; for (j in c until k) a[r][j] -= f * a[c][j]; b[r] -= f * b[c] }
        }
        val beta = DoubleArray(k)
        for (r in k - 1 downTo 0) { var v = b[r]; for (j in r + 1 until k) v -= a[r][j] * beta[j]; beta[r] = v / a[r][r] }
        return Lin(mean, sd, beta, ym, lo, hi)
    }

    class Fit(val feats: List<Feat>, val n: Int, val sys: Lin, val dia: Lin, val maeSys: Double, val maeDia: Double,
              val maeMean: Double, val sysLo: Int, val sysHi: Int, val diaLo: Int, val diaHi: Int) {
        val name get() = if (feats.isEmpty()) "rata-rata manset" else feats.joinToString(" + ") { it.label }
        val helps get() = feats.isNotEmpty() && maeSys < maeMean - 0.5
        fun est(hr: Double?, ringS: Double?, ringD: Double?, hour: Double): kotlin.Pair<Int, Int>? {
            val xs = row(feats, hr, ringS, hour) ?: return null
            val xd = row(feats, hr, ringD, hour) ?: return null
            return sys.at(xs).roundToInt().coerceIn(sysLo - 5, sysHi + 5) to dia.at(xd).roundToInt().coerceIn(diaLo - 5, diaHi + 5)
        }
    }

    private val CANDIDATES = listOf(
        emptyList(), listOf(Feat.HR), listOf(Feat.RING), listOf(Feat.HOUR),
        listOf(Feat.HR, Feat.RING), listOf(Feat.HR, Feat.HOUR), listOf(Feat.RING, Feat.HOUR),
        listOf(Feat.HR, Feat.RING, Feat.HOUR))

    /** semua rumus yang bisa dibuat dari data sekarang, terbaik dulu */
    fun fits(ctx: Context): List<Fit> {
        val all = pairs(ctx)
        val out = ArrayList<Fit>()
        for (fs in CANDIDATES) {
            val rows = all.mapNotNull { p ->
                val h = hourOf(p.ts)
                val xs = row(fs, p.hr?.toDouble(), p.ringSys?.toDouble(), h) ?: return@mapNotNull null
                val xd = row(fs, p.hr?.toDouble(), p.ringDia?.toDouble(), h) ?: return@mapNotNull null
                Triple(p, xs, xd)
            }
            val cols = rows.firstOrNull()?.second?.size ?: 0
            if (rows.size < maxOf(MIN_PAIRS, 4 * (cols + 1))) continue
            val ys = rows.map { it.first.sys.toDouble() }; val yd = rows.map { it.first.dia.toDouble() }
            fun loo(xs: List<DoubleArray>, y: List<Double>) = y.indices.map { i ->
                val m = ridge(xs.filterIndexed { j, _ -> j != i }, y.filterIndexed { j, _ -> j != i })
                abs(m.at(xs[i]) - y[i])
            }.average()
            out += Fit(fs, rows.size, ridge(rows.map { it.second }, ys), ridge(rows.map { it.third }, yd),
                loo(rows.map { it.second }, ys), loo(rows.map { it.third }, yd), looMean(ys),
                rows.minOf { it.first.sys }, rows.maxOf { it.first.sys }, rows.minOf { it.first.dia }, rows.maxOf { it.first.dia })
        }
        // yang dipakai: masukan yang membantu, diurut dari meleset terkecil; rata-rata manset selalu jadi cadangan terakhir
        val good = out.filter { it.helps }.sortedWith(compareBy({ it.maeSys }, { it.feats.size }))
        return good + out.filter { it.feats.isEmpty() }
    }

    fun best(ctx: Context): Fit? = fits(ctx).firstOrNull()

    /** perkiraan tensi per jam (hanya kalau kalibrasi layak); tiap jam memakai rumus terbaik yang masukannya tersedia */
    fun estimates(ctx: Context, from: Long, to: Long): List<Ycbt.Vital> {
        val m = model(ctx)?.takeIf { it.ok } ?: return emptyList()
        val fits = fits(ctx).ifEmpty { return emptyList() }
        val db = Db.get(ctx)
        val z = ZoneId.systemDefault()
        fun hourKey(ts: Long) = Instant.ofEpochMilli(ts).atZone(z).withMinute(0).withSecond(0).withNano(0).toInstant().toEpochMilli()
        val hr = db.bandHr(from, to).filter { it.hr in 35..180 }.groupBy { hourKey(it.tsMs) }.mapValues { e -> e.value.map { it.hr }.average() }
        val ring = db.vitals("bp", from, to).filter { it.v1 in 70..230 }.groupBy { hourKey(it.tsMs) }
            .mapValues { e -> e.value.map { it.v1 }.average() to e.value.map { it.v2 }.average() }
        val hours = (hr.keys + ring.keys).toSortedSet()
        return hours.mapNotNull { h ->
            val mid = h + 1_800_000L
            val r = ring[h]
            for (f in fits) {
                val e = f.est(hr[h], r?.first, r?.second, hourOf(mid)) ?: continue
                return@mapNotNull Ycbt.Vital(mid, "bpest", e.first, e.second)
            }
            null
        }
    }
}
