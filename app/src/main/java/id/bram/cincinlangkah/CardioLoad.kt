package id.bram.cincinlangkah

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * Cardio load mirip Fitbit: TRIMP (Banister) dari detak jantung.
 * Tiap menit: menit × HRr × 0,64·e^(1,92·HRr)  (wanita 0,86·e^(1,67·HRr)), HRr = (detak − istirahat)/(maks − istirahat).
 * Hanya dihitung saat HRr ≥ 0,3 supaya aktivitas ringan sehari-hari tidak terlalu menambah.
 * Diskala ×0,75 agar mendekati angka Fitbit (pingpong 35 mnt rata² 130 → ±33).
 * Target mingguan: rata-rata beban per minggu dari 28 hari terakhir × 0,8–1,3 (rentang ACWR ideal).
 */
object CardioLoad {
    private const val SCALE = 0.75

    fun trimp(l: List<Ycbt.HeartRec>, rest: Int, max: Int, male: Boolean): Double {
        val s = l.sortedBy { it.tsMs }
        var sum = 0.0
        for (i in s.indices) {
            val gap = if (i + 1 < s.size) ((s[i + 1].tsMs - s[i].tsMs) / 60_000.0).coerceIn(0.0, 5.0) else 0.5
            val r = ((s[i].hr - rest).toDouble() / (max - rest)).coerceIn(0.0, 1.1)
            if (r < 0.3) continue
            sum += gap * r * if (male) 0.64 * exp(1.92 * r) else 0.86 * exp(1.67 * r)
        }
        return sum * SCALE
    }

    class Params(val rest: Int, val max: Int, val male: Boolean)
    fun params(ctx: Context, date: LocalDate = LocalDate.now()): Params {
        val cfg = Program.cfg(ctx)
        val rest = WatchData.extraFor(date)?.restingHr ?: ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE).getInt("cl_rest", 65)
        if (WatchData.extraFor(date)?.restingHr != null) ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE).edit().putInt("cl_rest", rest).apply()
        return Params(rest, 220 - Program.age(cfg.birth, date), cfg.male)
    }

    /** detak satu rentang waktu: Fitbit → gelang → cincin */
    suspend fun hr(ctx: Context, from: Long, to: Long): List<Ycbt.HeartRec> {
        val w = try { WatchData.heart(ctx, from, to) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { emptyList() }
        if (w.isNotEmpty()) return w
        val db = Db.get(ctx)
        return withContext(Dispatchers.IO) { db.bandHr(from, to).ifEmpty { db.heart(from, to) } }
    }

    /** beban satu hari; hari yang sudah lewat disimpan supaya tidak dihitung ulang */
    suspend fun day(ctx: Context, d: LocalDate): Double? {
        val p = ctx.getSharedPreferences("cardio_load", Context.MODE_PRIVATE)
        val key = d.toString()
        if (d < LocalDate.now() && p.contains(key)) return p.getFloat(key, -1f).toDouble().takeIf { it >= 0 }
        val z = ZoneId.systemDefault()
        val from = d.atStartOfDay(z).toInstant().toEpochMilli(); val to = d.plusDays(1).atStartOfDay(z).toInstant().toEpochMilli()
        val l = hr(ctx, from, to)
        val pr = params(ctx, d)
        val v = if (l.size < 20) null else trimp(l, pr.rest, pr.max, pr.male)
        // simpan hari lampau (−1 = tidak ada data); hari ini selalu dihitung ulang
        if (d < LocalDate.now()) p.edit().putFloat(key, v?.toFloat() ?: -1f).apply()
        return v
    }

    class Week(
        val days: List<Pair<LocalDate, Double?>>,   // 7 hari terakhir (lama → baru)
        val load: Double,                           // jumlah 7 hari
        val lo: Double?, val hi: Double?,           // target mingguan (null = data belum cukup)
        val chronic: Double?,                       // rata-rata per minggu dari 28 hari
        val dataDays: Int,
    ) {
        val status: String get() = when {
            lo == null || hi == null -> "Data belum cukup (perlu ±14 hari)"
            load < lo -> "Di bawah target — tambah olahraga"
            load > hi -> "Melebihi target — beri waktu pulih"
            else -> "Dalam target — pertahankan"
        }
    }

    suspend fun week(ctx: Context, end: LocalDate = LocalDate.now()): Week {
        val all = (27 downTo 0).map { end.minusDays(it.toLong()) }.map { it to day(ctx, it) }
        val last7 = all.takeLast(7)
        val load = last7.sumOf { it.second ?: 0.0 }
        val have = all.count { it.second != null }
        val chronic = if (have >= 14) all.sumOf { it.second ?: 0.0 } / (have / 7.0) else null
        val base = chronic?.coerceAtLeast(60.0)
        return Week(last7, load, base?.times(0.8), base?.times(1.3), chronic, have)
    }

    fun fmt(v: Double) = v.roundToInt().toString()
}
