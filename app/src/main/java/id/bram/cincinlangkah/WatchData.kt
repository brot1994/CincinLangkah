package id.bram.cincinlangkah

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.RespiratoryRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.Vo2MaxRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.reflect.KClass
import kotlin.math.roundToInt

/**
 * Data jam (Huawei Watch lewat Health Sync) dan sumber lain di Health Connect:
 * detak jantung, tidur, SpO2, sesi olahraga.
 */
object WatchData {
    val PERMS = setOf(
        HealthPermission.getReadPermission(HeartRateRecord::class),
        HealthPermission.getReadPermission(SleepSessionRecord::class),
        HealthPermission.getReadPermission(OxygenSaturationRecord::class),
        HealthPermission.getReadPermission(ExerciseSessionRecord::class),
    )

    /** izin HRV terpisah: tambahan, tidak wajib (supaya izin lama tetap dianggap lengkap) */
    val HRV_PERM = HealthPermission.getReadPermission(HeartRateVariabilityRmssdRecord::class)

    suspend fun hrvGranted(ctx: Context): Boolean = HcSteps.available(ctx) &&
        HealthConnectClient.getOrCreate(ctx).permissionController.getGrantedPermissions().contains(HRV_PERM)

    /** HRV (RMSSD, ms) dari Fitbit/jam di Health Connect — biasanya diukur saat tidur */
    suspend fun hrv(ctx: Context, from: Long, to: Long): List<Ycbt.Vital> {
        if (!hrvGranted(ctx)) return emptyList()
        val c = HealthConnectClient.getOrCreate(ctx)
        return readAll(c, HeartRateVariabilityRmssdRecord::class, Instant.ofEpochMilli(from), Instant.ofEpochMilli(to))
            .filter { isVitalSrc(ctx, it.metadata.dataOrigin.packageName) }
            .map { Ycbt.Vital(it.time.toEpochMilli(), "hrv", it.heartRateVariabilityMillis.toInt()) }
            .filter { it.v1 in 5..300 }.sortedBy { it.tsMs }
    }

    class Session(val start: Long, val end: Long, val type: String?, val label: String, val src: String)

    class Day(
        val heart: List<Ycbt.HeartRec>,
        val sleep: List<Ycbt.SleepSeg>,
        val spo2: List<Ycbt.Vital>,
        val sessions: List<Session>,
        val hrv: List<Ycbt.Vital> = emptyList(),
    )

    private val lastLog = HashMap<LocalDate, String>()

    suspend fun granted(ctx: Context): Boolean = HcSteps.available(ctx) &&
        HealthConnectClient.getOrCreate(ctx).permissionController.getGrantedPermissions().containsAll(PERMS)

    private suspend fun <T : Record> readAll(c: HealthConnectClient, k: KClass<T>, from: Instant, to: Instant): List<T> {
        val out = ArrayList<T>()
        var token: String? = null
        do {
            val r = c.readRecords(ReadRecordsRequest(k, TimeRangeFilter.between(from, to), pageToken = token))
            out += r.records
            token = r.pageToken
        } while (!token.isNullOrEmpty())
        return out
    }

    private fun mapType(t: Int): String? = when (t) {
        ExerciseSessionRecord.EXERCISE_TYPE_TABLE_TENNIS -> Exercise.PINGPONG
        ExerciseSessionRecord.EXERCISE_TYPE_WALKING -> Exercise.JALAN
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING,
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL -> Exercise.LARI
        else -> null
    }

    /** Sesi olahraga dari Health Connect dalam rentang waktu (dipakai juga oleh detektor). */
    suspend fun sessions(ctx: Context, from: Long, to: Long): List<Session> {
        if (!granted(ctx)) return emptyList()
        val c = HealthConnectClient.getOrCreate(ctx)
        return readAll(c, ExerciseSessionRecord::class, Instant.ofEpochMilli(from), Instant.ofEpochMilli(to))
            .filter { isVitalSrc(ctx, it.metadata.dataOrigin.packageName) }.map {
            val ty = mapType(it.exerciseType)
            Session(it.startTime.toEpochMilli(), it.endTime.toEpochMilli(), ty,
                it.title?.takeIf { s -> s.isNotBlank() } ?: ty?.let { t -> Exercise.label(t) } ?: "Olahraga",
                it.metadata.dataOrigin.packageName)
        }
    }

    class Totals(val kcal: Double?, val distM: Double?, val steps: Int?)

    /** kalori aktif, jarak & langkah dalam rentang waktu (Fitbit diutamakan), dibagi proporsional bila catatan melewati batas */
    suspend fun totals(ctx: Context, from: Long, to: Long): Totals {
        if (!HcSteps.available(ctx)) return Totals(null, null, null)
        val c = HealthConnectClient.getOrCreate(ctx)
        val granted = c.permissionController.getGrantedPermissions()
        val a = Instant.ofEpochMilli(from - 6 * 3_600_000L); val b = Instant.ofEpochMilli(to + 6 * 3_600_000L)
        suspend fun <T : Record> rd(k: KClass<T>): List<T> = if (!granted.contains(HealthPermission.getReadPermission(k))) emptyList()
            else try { readAll(c, k, a, b).filter { isVitalSrc(ctx, it.metadata.dataOrigin.packageName) } }
            catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { emptyList() }
        fun <T : Record> pick(l: List<T>) = l.filter { isFitbit(it.metadata.dataOrigin.packageName) }.ifEmpty { l }
        fun part(s: Instant, e: Instant, v: Double): Double {
            val s0 = s.toEpochMilli(); val e0 = e.toEpochMilli()
            val ov = minOf(e0, to) - maxOf(s0, from)
            if (ov <= 0) return 0.0
            return if (e0 <= s0) v else v * ov / (e0 - s0).toDouble()
        }
        val kc = pick(rd(ActiveCaloriesBurnedRecord::class))
        val di = pick(rd(DistanceRecord::class))
        val st = pick(rd(androidx.health.connect.client.records.StepsRecord::class))
        return Totals(
            kc.takeIf { it.isNotEmpty() }?.sumOf { part(it.startTime, it.endTime, it.energy.inKilocalories) },
            di.takeIf { it.isNotEmpty() }?.sumOf { part(it.startTime, it.endTime, it.distance.inMeters) },
            st.takeIf { it.isNotEmpty() }?.sumOf { part(it.startTime, it.endTime, it.count.toDouble()) }?.roundToInt(),
        )
    }

    suspend fun heart(ctx: Context, from: Long, to: Long): List<Ycbt.HeartRec> {
        if (!granted(ctx)) return emptyList()
        val c = HealthConnectClient.getOrCreate(ctx)
        val all = readAll(c, HeartRateRecord::class, Instant.ofEpochMilli(from), Instant.ofEpochMilli(to))
        logOrigins("detak", all.map { it.metadata.dataOrigin.packageName }, from)
        val recs = all.filter { isVitalSrc(ctx, it.metadata.dataOrigin.packageName) }
        // prioritas: Fitbit dulu, jam lain hanya kalau Fitbit kosong
        val fb = recs.filter { isFitbit(it.metadata.dataOrigin.packageName) }
        return (if (fb.isNotEmpty()) fb else recs)
            .flatMap { r -> r.samples.map { Ycbt.HeartRec(it.time.toEpochMilli(), it.beatsPerMinute.toInt()) } }
            .filter { it.hr in 25..230 && it.tsMs in from until to }.sortedBy { it.tsMs }
    }

    /** Tidur "malam sebelum" tanggal ini: 18:00 hari sebelumnya s/d 14:00. */
    fun isFitbit(pkg: String) = pkg.contains("fitbit", ignoreCase = true) || HcSteps.isGoogleHealth(pkg)
    /** sumber detak/tidur/SpO₂/olahraga: semua aplikasi kecuali aplikasi ini sendiri & sensor HP bawaan */
    fun isVitalSrc(ctx: Context, pkg: String) = pkg != ctx.packageName && !pkg.startsWith("id.bram.") && !pkg.startsWith("com.android.healthconnect")
    private val srcByDate = HashMap<LocalDate, String>()
    /** Nama sumber tidur ("Fitbit"/"gelang"/"jam") untuk tanggal itu (setelah sleep() dipanggil). */
    fun sleepSrc(date: LocalDate) = synchronized(srcByDate) { srcByDate[date] } ?: "jam"

    /**
     * Tidur dengan urutan prioritas: Fitbit → gelang Lige → jam lain (Health Connect).
     * Cincin dipakai pemanggil kalau semua ini kosong. Tidur singkat dari gelang/cincin di luar sesi utama ikut ditambahkan.
     */
    suspend fun sleep(ctx: Context, date: LocalDate): List<Ycbt.SleepSeg> {
        val hc = try { sleepHc(ctx, date) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { emptyMap() }
        val fb = hc.filterKeys { isFitbit(it) }.values.flatten().sortedBy { it.startMs }
        val zone = ZoneId.systemDefault()
        val wFrom = date.minusDays(1).atStartOfDay(zone).plusHours(18).toInstant().toEpochMilli()
        val wTo = date.atStartOfDay(zone).plusHours(14).toInstant().toEpochMilli()
        val db = Db.get(ctx)
        val band = db.bandSleep(wFrom, wTo)
        if (fb.isNotEmpty()) {
            synchronized(srcByDate) { srcByDate[date] = "Fitbit" }
            return withNaps(date, fb, listOf("gelang" to band, "cincin" to db.sleep(wFrom, wTo)))
        }
        if (band.isNotEmpty()) {
            synchronized(srcByDate) { srcByDate[date] = "gelang" }
            return withNaps(date, band, listOf("cincin" to db.sleep(wFrom, wTo)))
        }
        synchronized(srcByDate) { srcByDate[date] = "jam" }
        return hc.values.flatten().sortedBy { it.startMs }
    }

    private val napLogged = HashSet<String>()

    /** kelompokkan potongan tidur jadi blok (jeda > 20 menit = blok baru), kembalikan [mulai, selesai] tiap blok */
    private fun blocks(l: List<Ycbt.SleepSeg>): List<kotlin.Pair<List<Ycbt.SleepSeg>, LongRange>> {
        val out = ArrayList<kotlin.Pair<List<Ycbt.SleepSeg>, LongRange>>()
        var cur = ArrayList<Ycbt.SleepSeg>(); var a = 0L; var b = 0L
        for (s in l.sortedBy { it.startMs }) {
            val e = s.startMs + s.durSec * 1000L
            if (cur.isNotEmpty() && s.startMs - b > 20 * 60_000L) { out += cur to (a..b); cur = ArrayList() }
            if (cur.isEmpty()) a = s.startMs
            cur += s; b = maxOf(b, e)
        }
        if (cur.isNotEmpty()) out += cur to (a..b)
        return out
    }

    /**
     * Tambahkan tidur siang/power nap dari perangkat lain (gelang/cincin) yang TIDAK tumpang-tindih
     * dengan sesi tidur sumber utama — misalnya Fitbit melewatkan tidur singkat < 1 jam.
     */
    private fun withNaps(date: LocalDate, main: List<Ycbt.SleepSeg>, others: List<kotlin.Pair<String, List<Ycbt.SleepSeg>>>): List<Ycbt.SleepSeg> {
        val pad = 15 * 60_000L
        val taken = ArrayList(blocks(main).map { (it.second.first - pad)..(it.second.last + pad) })
        val out = ArrayList(main)
        for ((name, l) in others) for ((segs, r) in blocks(l)) {
            val asleep = segs.filter { it.stage in 1..3 }.sumOf { it.durSec }
            if (asleep < 10 * 60) continue
            if (taken.any { r.first <= it.last && r.last >= it.first }) continue
            out += segs; taken += (r.first - pad)..(r.last + pad)
            val key = "$date@${r.first}"
            if (napLogged.add(key)) AppLog.d("😴 Tidur singkat dari $name ditambahkan: %s–%s (%d mnt)".format(
                java.time.Instant.ofEpochMilli(r.first).atZone(ZoneId.systemDefault()).toLocalTime().withNano(0).withSecond(0),
                java.time.Instant.ofEpochMilli(r.last).atZone(ZoneId.systemDefault()).toLocalTime().withNano(0).withSecond(0),
                asleep / 60))
        }
        return out.sortedBy { it.startMs }
    }

    private val lastOrigins = HashMap<String, String>()
    /** catat aplikasi mana saja yang menulis data ke Health Connect (untuk cek Fitbit sudah tersambung) */
    private fun logOrigins(what: String, pkgs: List<String>, from: Long) {
        // dicatat sekali per jenis+rentang waktu, dan hanya nama aplikasinya (jumlah titik berubah terus → tidak memenuhi log)
        val msg = if (pkgs.isEmpty()) "kosong" else pkgs.distinct().sorted().joinToString()
        val key = "$what@${from / 3_600_000L}"
        if (lastOrigins[key] != msg) {
            lastOrigins[key] = msg
            if (pkgs.isNotEmpty() && lastOrigins["any:$what"] != msg) { lastOrigins["any:$what"] = msg; AppLog.d("⌚ Sumber $what di Health Connect: $msg") }
        }
    }

    class SleepSrc(val label: String, val segs: List<Ycbt.SleepSeg>, val hr: List<Int>)

    /** Tidur malam itu dari SEMUA perangkat yang dipakai (Fitbit/jam lain, gelang, cincin) — untuk perbandingan. */
    suspend fun sleepAll(ctx: Context, date: LocalDate): List<SleepSrc> {
        val zone = ZoneId.systemDefault()
        val from = date.minusDays(1).atStartOfDay(zone).plusHours(18).toInstant().toEpochMilli()
        val to = date.atStartOfDay(zone).plusHours(14).toInstant().toEpochMilli()
        val db = Db.get(ctx)
        val out = ArrayList<SleepSrc>()
        fun span(l: List<Ycbt.SleepSeg>): kotlin.Pair<Long, Long>? = l.filter { it.stage in 1..3 }.takeIf { it.isNotEmpty() }
            ?.let { s -> s.minOf { it.startMs } to s.maxOf { it.startMs + it.durSec * 1000L } }
        val hc = try { if (granted(ctx)) sleepHc(ctx, date) else emptyMap() }
            catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { emptyMap() }
        val fb = hc.filterKeys { isFitbit(it) }.values.flatten().sortedBy { it.startMs }
        if (fb.isNotEmpty()) {
            val hr = span(fb)?.let { (a, b) -> try { heart(ctx, a, b).map { it.hr } } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { emptyList() } } ?: emptyList()
            out += SleepSrc("${BandIcon.FITBIT} Fitbit", fb, hr)
        }
        for ((pkg, l) in hc) if (!isFitbit(pkg) && l.isNotEmpty()) out += SleepSrc("⌚ " + pkg.substringAfterLast('.'), l, emptyList())
        val band = db.bandSleep(from, to)
        if (band.isNotEmpty()) out += SleepSrc("${BandIcon.TOKEN} Gelang", band, span(band)?.let { (a, b) -> db.bandHr(a, b).map { it.hr } } ?: emptyList())
        val ring = db.sleep(from, to)
        if (ring.isNotEmpty()) out += SleepSrc("💍 Cincin", ring, span(ring)?.let { (a, b) -> db.heart(a, b).map { it.hr } } ?: emptyList())
        return out
    }

    /** tidur dari wearable di Health Connect, dikelompokkan per aplikasi sumber */
    private suspend fun sleepHc(ctx: Context, date: LocalDate): Map<String, List<Ycbt.SleepSeg>> {
        if (!granted(ctx)) return emptyMap()
        val c = HealthConnectClient.getOrCreate(ctx)
        val zone = ZoneId.systemDefault()
        val sFrom = date.minusDays(1).atStartOfDay(zone).plusHours(18).toInstant()
        val sTo = date.atStartOfDay(zone).plusHours(14).toInstant()
        val bySrc = HashMap<String, ArrayList<Ycbt.SleepSeg>>()
        val recs = readAll(c, SleepSessionRecord::class, sFrom, sTo)
        logOrigins("tidur", recs.map { it.metadata.dataOrigin.packageName }, sFrom.toEpochMilli())
        for (s in recs) {
            val pkg = s.metadata.dataOrigin.packageName
            if (!isVitalSrc(ctx, pkg)) continue
            val sleep = bySrc.getOrPut(pkg) { ArrayList() }
            if (s.stages.isEmpty()) {
                sleep += Ycbt.SleepSeg(s.startTime.toEpochMilli(),
                    ((s.endTime.toEpochMilli() - s.startTime.toEpochMilli()) / 1000).toInt(), 2)
            } else for (st in s.stages) {
                val stage = when (st.stage) {
                    SleepSessionRecord.STAGE_TYPE_DEEP -> 1
                    SleepSessionRecord.STAGE_TYPE_LIGHT, SleepSessionRecord.STAGE_TYPE_SLEEPING -> 2
                    SleepSessionRecord.STAGE_TYPE_REM -> 3
                    else -> 4
                }
                sleep += Ycbt.SleepSeg(st.startTime.toEpochMilli(),
                    ((st.endTime.toEpochMilli() - st.startTime.toEpochMilli()) / 1000).toInt(), stage)
            }
        }
        bySrc.values.forEach { l -> l.sortBy { it.startMs } }
        return bySrc
    }

    suspend fun spo2(ctx: Context, from: Long, to: Long): List<Ycbt.Vital> {
        if (!granted(ctx)) return emptyList()
        val c = HealthConnectClient.getOrCreate(ctx)
        return readAll(c, OxygenSaturationRecord::class, Instant.ofEpochMilli(from), Instant.ofEpochMilli(to))
            .filter { isVitalSrc(ctx, it.metadata.dataOrigin.packageName) }
            .map { Ycbt.Vital(it.time.toEpochMilli(), "spo2", it.percentage.value.toInt()) }
            .filter { it.v1 in 70..100 }.sortedBy { it.tsMs }
    }

    private var warnedPerm = false
    /** izin tambahan (tidak wajib): kalori, jarak, detak istirahat, napas, VO₂max, lantai */
    val EXTRA_PERMS = setOf(
        HealthPermission.getReadPermission(ActiveCaloriesBurnedRecord::class),
        HealthPermission.getReadPermission(TotalCaloriesBurnedRecord::class),
        HealthPermission.getReadPermission(DistanceRecord::class),
        HealthPermission.getReadPermission(RestingHeartRateRecord::class),
        HealthPermission.getReadPermission(RespiratoryRateRecord::class),
        HealthPermission.getReadPermission(Vo2MaxRecord::class),
        HealthPermission.getReadPermission(FloorsClimbedRecord::class),
    )

    suspend fun extraGranted(ctx: Context): Boolean = HcSteps.available(ctx) &&
        HealthConnectClient.getOrCreate(ctx).permissionController.getGrantedPermissions().containsAll(EXTRA_PERMS)

    /** data tambahan Fitbit per hari */
    class Extra(val activeKcal: Double?, val totalKcal: Double?, val distM: Double?, val restingHr: Int?,
                val resp: Double?, val vo2: Double?, val floors: Int?)

    private val extraByDate = HashMap<LocalDate, Extra>()
    fun extraFor(date: LocalDate): Extra? = synchronized(extraByDate) { extraByDate[date] }

    suspend fun extra(ctx: Context, date: LocalDate): Extra? {
        val c = HealthConnectClient.getOrCreate(ctx)
        val granted = c.permissionController.getGrantedPermissions()
        val zone = ZoneId.systemDefault()
        val from = date.atStartOfDay(zone).toInstant(); val to = date.plusDays(1).atStartOfDay(zone).toInstant()
        fun ok(k: KClass<out Record>) = granted.contains(HealthPermission.getReadPermission(k))
        fun fb(r: Record) = isFitbit(r.metadata.dataOrigin.packageName)
        suspend fun <T : Record> rd(k: KClass<T>): List<T> = if (!ok(k)) emptyList() else try { readAll(c, k, from, to) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { emptyList() }
        val act = rd(ActiveCaloriesBurnedRecord::class).filter(::fb)
        val tot = rd(TotalCaloriesBurnedRecord::class).filter(::fb)
        val dist = rd(DistanceRecord::class).filter(::fb)
        val rhr = rd(RestingHeartRateRecord::class).filter { isVitalSrc(ctx, it.metadata.dataOrigin.packageName) }
        val resp = rd(RespiratoryRateRecord::class).filter { isVitalSrc(ctx, it.metadata.dataOrigin.packageName) }
        val vo2 = rd(Vo2MaxRecord::class).filter { isVitalSrc(ctx, it.metadata.dataOrigin.packageName) }
        val fl = rd(FloorsClimbedRecord::class).filter(::fb)
        // Kalori aktif Fitbit di Health Connect kadang tidak lengkap (mis. olahraga belum terhitung),
        // jadi bandingkan juga dengan: kalori total − BMR untuk rentang yang sudah tercakup. Ambil yang lebih besar.
        val actSum = act.takeIf { it.isNotEmpty() }?.sumOf { it.energy.inKilocalories }
        val fromTotal = tot.takeIf { it.isNotEmpty() }?.let { l ->
            val cfg = Program.cfg(ctx)
            val w = Db.get(ctx).latestWeight(to.toEpochMilli())?.second ?: cfg.w0
            val bmrDay = Program.bmr(w, cfg.heightCm, Program.age(cfg.birth, date), cfg.male)
            val coverEnd = minOf(l.maxOf { it.endTime.toEpochMilli() }, to.toEpochMilli(), System.currentTimeMillis())
            val coveredMin = (coverEnd - from.toEpochMilli()) / 60_000.0
            // BMR per jam versi Fitbit sendiri: rata-rata 3 jam dengan kalori total terendah (biasanya saat tidur).
            // Lebih cocok dengan angka Fitbit daripada rumus Mifflin.
            val f0 = from.toEpochMilli()
            val hourly = DoubleArray(24)
            for (r in l) {
                val a = r.startTime.toEpochMilli(); val b = r.endTime.toEpochMilli(); val kc = r.energy.inKilocalories
                if (b <= a) { val h = ((a - f0) / 3_600_000L).toInt(); if (h in 0..23) hourly[h] += kc; continue }
                var t = a
                while (t < b) {
                    val h = ((t - f0) / 3_600_000L).toInt(); val hEnd = f0 + (h + 1) * 3_600_000L
                    val e = minOf(b, hEnd)
                    if (h in 0..23) hourly[h] += kc * (e - t) / (b - a).toDouble()
                    t = e
                }
            }
            val fullHours = ((coverEnd - f0) / 3_600_000L).toInt().coerceIn(0, 24)
            val low = (0 until fullHours).map { hourly[it] }.filter { it > 20 }.sorted().take(3)
            val bmrHour = if (low.size >= 3) low.average().coerceIn(bmrDay / 24 * 0.7, bmrDay / 24 * 1.1) else bmrDay / 24
            (l.sumOf { it.energy.inKilocalories } - bmrHour * coveredMin / 60.0).takeIf { it > 0 }
        }
        val activeBest = listOfNotNull(actSum, fromTotal).maxOrNull()
        val e = Extra(
            activeBest,
            tot.takeIf { it.isNotEmpty() }?.sumOf { it.energy.inKilocalories },
            dist.takeIf { it.isNotEmpty() }?.sumOf { it.distance.inMeters },
            rhr.maxByOrNull { it.time }?.beatsPerMinute?.toInt(),
            resp.maxByOrNull { it.time }?.rate,
            vo2.maxByOrNull { it.time }?.vo2MillilitersPerMinuteKilogram,
            fl.takeIf { it.isNotEmpty() }?.sumOf { it.floors }?.toInt(),
        )
        synchronized(extraByDate) { extraByDate[date] = e }
        val msg = "⌚ Fitbit $date: kalori aktif ${e.activeKcal?.toInt() ?: "-"} (catatan aktif ${actSum?.toInt() ?: "-"}, total−BMR ${fromTotal?.toInt() ?: "-"}), total ${e.totalKcal?.toInt() ?: "-"} kkal, " +
            "jarak ${e.distM?.let { "%.2f km".format(it / 1000) } ?: "-"}, detak istirahat ${e.restingHr ?: "-"}, napas ${e.resp?.let { "%.1f".format(it) } ?: "-"}, " +
            "VO₂max ${e.vo2?.let { "%.0f".format(it) } ?: "-"}, lantai ${e.floors ?: "-"}"
        if (lastExtraLog[date] != msg) { lastExtraLog[date] = msg; AppLog.d(msg) }
        return e
    }
    private val lastExtraLog = HashMap<LocalDate, String>()

    /** SpO₂ / HRV Fitbit untuk satu hari (termasuk tidur malam sebelumnya): Health Connect, dilengkapi Google Health */
    suspend fun vitalsFitbit(ctx: Context, kind: String, from: Long, to: Long): List<Ycbt.Vital> {
        val ghFrom = from - 6 * 3_600_000L
        var hc = emptyList<Ycbt.Vital>()
        try { hc = if (kind == "spo2") spo2(ctx, ghFrom, to) else hrv(ctx, ghFrom, to) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) {}
        val gh = try { GHealth.vitals(ctx, kind, ghFrom, to) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { emptyList() }
        return if (gh.size > hc.size) gh else hc
    }

    suspend fun load(ctx: Context, date: LocalDate): Day? {
        if (!granted(ctx)) {
            if (!warnedPerm) { warnedPerm = true; AppLog.d("⌚ Health Connect: izin baca detak/tidur/SpO₂ belum diberikan ke aplikasi ini") }
            return null
        }
        val zone = ZoneId.systemDefault()
        val from = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val to = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val heart = heart(ctx, from, to)
        val sleep = sleep(ctx, date)
        var spo2 = spo2(ctx, from, to)
        val sess = sessions(ctx, from, to)
        var hrv = try { hrv(ctx, from, to) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { emptyList() }
        // Fitbit belum/tidak menulis SpO₂/HRV ke Health Connect → ambil langsung dari Google Health API.
        // Diukur saat tidur, jadi rentang dimulai jam 18:00 hari sebelumnya.
        val ghFrom = from - 6 * 3_600_000L
        if (spo2.isEmpty()) spo2 = try { GHealth.vitals(ctx, "spo2", ghFrom, to) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { emptyList() }
        // HRV: Health Connect hanya berisi 1 angka rangkuman semalam → utamakan data rinci Google Health
        val ghHrv = try { GHealth.vitals(ctx, "hrv", ghFrom, to) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { emptyList() }
        if (ghHrv.size > hrv.size) hrv = ghHrv
        try { extra(ctx, date) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) {}

        val msg = "⌚ Health Connect $date: HR ${heart.size} titik, tidur ${sleep.sumOf { it.durSec } / 60} mnt, " +
            "SpO2 ${spo2.size}, HRV ${hrv.size}, olahraga ${sess.size}" +
            if (sess.isNotEmpty()) " (" + sess.joinToString { "${it.label}/${it.src.substringAfterLast('.')}" } + ")" else ""
        if (lastLog[date] != msg) { lastLog[date] = msg; AppLog.d(msg) }
        return Day(heart, sleep, spo2, sess, hrv)
    }
}
