package id.bram.cincinlangkah

import android.app.Activity
import android.content.Context
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.math.roundToInt
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume

/**
 * Google Health API (pengganti Fitbit Web API): untuk info yang tidak ada di Health Connect,
 * mis. baterai Fitbit & waktu sinkron terakhir. Login lewat akun Google (kunci OAuth jenis Android).
 */
object GHealth {
    private const val BASE = "https://health.googleapis.com/v4"
    private val SCOPES = listOf(
        "https://www.googleapis.com/auth/googlehealth.settings.readonly",
        "https://www.googleapis.com/auth/googlehealth.activity_and_fitness.readonly",
        "https://www.googleapis.com/auth/googlehealth.sleep.readonly",
        "https://www.googleapis.com/auth/googlehealth.health_metrics_and_measurements.readonly",
    )

    class Device(val type: String, val battery: Int?, val batteryStatus: String?, val lastSync: Long?, val version: String?)

    private fun p(ctx: Context) = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)
    fun enabled(ctx: Context) = p(ctx).getBoolean("gh_on", false)

    private fun request() = AuthorizationRequest.builder().setRequestedScopes(SCOPES.map { Scope(it) }).build()

    /** dari tombol: minta izin (menampilkan layar login Google kalau perlu) */
    fun connect(act: Activity, launcher: ActivityResultLauncher<IntentSenderRequest>, done: (String) -> Unit) {
        p(act).edit().putBoolean("gh_on", true).apply()
        Identity.getAuthorizationClient(act).authorize(request())
            .addOnSuccessListener { r ->
                if (r.hasResolution()) {
                    val pi = r.pendingIntent
                    if (pi != null) launcher.launch(IntentSenderRequest.Builder(pi.intentSender).build()) else done("Gagal: tidak ada layar login")
                } else done(if (r.accessToken != null) "Tersambung ✔" else "Gagal: token kosong")
            }
            .addOnFailureListener { e -> AppLog.d("🔗 Google Health: gagal minta izin: ${e.message}"); done("Gagal: ${e.message}") }
    }

    /** hasil layar login */
    fun onResult(act: Activity, data: android.content.Intent?): String = try {
        val r: AuthorizationResult = Identity.getAuthorizationClient(act).getAuthorizationResultFromIntent(data)
        if (r.accessToken != null) { p(act).edit().putBoolean("gh_need_login", false).apply(); "Tersambung ✔" } else "Gagal: token kosong"
    } catch (e: Exception) { AppLog.d("🔗 Google Health: login dibatalkan/gagal: ${e.message}"); "Gagal: ${e.message}" }

    /** token tanpa layar (kalau izin masih berlaku); null kalau perlu login ulang */
    private suspend fun token(ctx: Context): String? = suspendCancellableCoroutine { cont ->
        Identity.getAuthorizationClient(ctx).authorize(request())
            .addOnSuccessListener { r ->
                if (r.hasResolution() || r.accessToken == null) { p(ctx).edit().putBoolean("gh_need_login", true).apply(); cont.resume(null) }
                else { p(ctx).edit().putBoolean("gh_need_login", false).apply(); cont.resume(r.accessToken) }
            }
            .addOnFailureListener { e -> AppLog.d("🔗 Google Health: token gagal: ${e.message}"); cont.resume(null) }
    }

    fun needLogin(ctx: Context) = enabled(ctx) && p(ctx).getBoolean("gh_need_login", false)

    private fun get(url: String, tok: String): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 20_000
        c.setRequestProperty("Authorization", "Bearer $tok")
        c.setRequestProperty("Accept", "application/json")
        val code = c.responseCode
        val body = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        c.disconnect()
        return code to body
    }

    private fun parseTime(s: String?): Long? = try { s?.let { java.time.Instant.parse(it).toEpochMilli() } } catch (_: Exception) { null }

    /** baca perangkat Fitbit (baterai & sinkron terakhir), simpan ke setelan; dibatasi tiap [minGapMs] */
    suspend fun refreshDevices(ctx: Context, minGapMs: Long = 10 * 60_000L): Device? {
        if (!enabled(ctx)) return null
        val now = System.currentTimeMillis()
        if (now - p(ctx).getLong("gh_checked", 0) < minGapMs) return cached(ctx)
        p(ctx).edit().putLong("gh_checked", now).apply()
        val tok = token(ctx) ?: return cached(ctx)
        return withContext(Dispatchers.IO) {
            try {
                val (code, body) = get("$BASE/users/me/pairedDevices", tok)
                if (code !in 200..299) { AppLog.d("🔗 Google Health perangkat: HTTP $code ${body.take(300)}"); return@withContext cached(ctx) }
                val arr = JSONObject(body).optJSONArray("pairedDevices")
                val list = (0 until (arr?.length() ?: 0)).map { arr!!.getJSONObject(it) }.map { o ->
                    Device(o.optString("deviceType"), o.optInt("batteryLevel", -1).takeIf { it >= 0 },
                        o.optString("batteryStatus").takeIf { it.isNotEmpty() }, parseTime(o.optString("lastSyncTime").takeIf { it.isNotEmpty() }),
                        o.optString("deviceVersion").takeIf { it.isNotEmpty() })
                }
                AppLog.d("🔗 Google Health perangkat: " + list.joinToString { "${it.version ?: it.type} baterai ${it.battery ?: it.batteryStatus}%" }.ifEmpty { "tidak ada" })
                val d = list.filter { it.type != "SCALE" }.maxByOrNull { it.lastSync ?: 0 } ?: return@withContext null
                p(ctx).edit().putInt("gh_batt", d.battery ?: -1).putLong("gh_sync", d.lastSync ?: 0)
                    .putString("gh_dev", d.version ?: "Fitbit").apply()
                d
            } catch (e: Exception) { AppLog.d("🔗 Google Health error: ${e.message}"); cached(ctx) }
        }
    }

    private val vitalCache = HashMap<String, kotlin.Pair<Long, List<Ycbt.Vital>>>()
    private val loggedRaw = HashSet<String>()

    /** cari angka di objek JSON (rekursif) yang namanya cocok */
    private fun findNum(o: Any?, keyOk: (String) -> Boolean): Double? {
        when (o) {
            is JSONObject -> {
                for (k in o.keys()) { val v = o.opt(k); if (v is Number && keyOk(k)) return v.toDouble() }
                for (k in o.keys()) findNum(o.opt(k), keyOk)?.let { return it }
            }
            is org.json.JSONArray -> for (i in 0 until o.length()) findNum(o.opt(i), keyOk)?.let { return it }
        }
        return null
    }
    private fun findTime(o: Any?): Long? {
        when (o) {
            is JSONObject -> {
                for (k in listOf("physicalTime", "startTime", "time")) o.optString(k).takeIf { it.isNotEmpty() }?.let { s -> parseTime(s)?.let { return it } }
                for (k in o.keys()) findTime(o.opt(k))?.let { return it }
            }
        }
        return null
    }

    /**
     * SpO₂ / HRV dari Google Health API (Fitbit tidak selalu menulisnya ke Health Connect).
     * kind: "spo2" → oxygen-saturation, "hrv" → heart-rate-variability. Hasil disimpan 15 menit.
     */
    suspend fun vitals(ctx: Context, kind: String, from: Long, to: Long): List<Ycbt.Vital> {
        if (!enabled(ctx) || needLogin(ctx)) return emptyList()
        val key = "$kind@$from"
        val now = System.currentTimeMillis()
        synchronized(vitalCache) { vitalCache[key]?.let { (t, l) -> if (now - t < 15 * 60_000L || to < now - 86_400_000L) return l } }
        val tok = token(ctx) ?: return emptyList()
        val type = if (kind == "spo2") "oxygen-saturation" else "heart-rate-variability"
        val out = withContext(Dispatchers.IO) {
            val res = ArrayList<Ycbt.Vital>()
            try {
                var page: String? = null; var n = 0
                do {
                    // filter gaya AIP-160: {tipe_snake}.sample_time.physical_time
                    val f = type.replace('-', '_') + ".sample_time.physical_time"
                    val sec = { ms: Long -> java.time.Instant.ofEpochMilli(ms / 1000 * 1000).toString() }
                    val filter = "$f >= \"${sec(from)}\" AND $f < \"${sec(to)}\""
                    val url = "$BASE/users/me/dataTypes/$type/dataPoints?filter=" + java.net.URLEncoder.encode(filter, "UTF-8").replace("+", "%20") +
                        (page?.let { "&pageToken=" + java.net.URLEncoder.encode(it, "UTF-8") } ?: "")
                    val (code, body) = get(url, tok)
                    if (code !in 200..299) { AppLog.d("🔗 Google Health $type: HTTP $code ${body.replace(Regex("\\s+"), " ").take(300)}"); break }
                    val js = JSONObject(body)
                    val arr = js.optJSONArray("dataPoints")
                    if (arr != null && arr.length() > 0 && loggedRaw.add(type)) AppLog.d("🔗 Google Health $type contoh: ${arr.getJSONObject(0).toString().take(300)}")
                    for (i in 0 until (arr?.length() ?: 0)) {
                        val o = arr!!.getJSONObject(i)
                        val t = findTime(o) ?: continue
                        val v = if (kind == "spo2") findNum(o) { it.equals("percentage", true) || it.contains("percent", true) }
                                else findNum(o) { it.contains("rmssd", true) || it.contains("millis", true) || it.contains("Milliseconds") }
                        if (v != null && v > 0) res += Ycbt.Vital(t, kind, v.roundToInt())
                    }
                    page = js.optString("nextPageToken").takeIf { it.isNotEmpty() }
                } while (page != null && ++n < 10)
            } catch (e: Exception) { AppLog.d("🔗 Google Health $type error: ${e.message}") }
            res
        }
        synchronized(vitalCache) { vitalCache[key] = now to out }
        AppLog.d("🔗 Google Health $type: ${out.size} titik" + (if (out.isNotEmpty()) " (rata² ${out.map { it.v1 }.average().roundToInt()})" else ""))
        return out
    }

    // ---------------- suhu kulit (variasi dari baseline, per malam) ----------------
    private fun stP(ctx: Context) = ctx.getSharedPreferences("skin_temp2", Context.MODE_PRIVATE)

    /** tanggal dari objek JSON {"year":..,"month":..,"day":..} atau string "YYYY-MM-DD" */
    private fun findDate(o: Any?): java.time.LocalDate? {
        when (o) {
            is JSONObject -> {
                if (o.has("year") && o.has("month") && o.has("day")) return try {
                    java.time.LocalDate.of(o.getInt("year"), o.getInt("month"), o.getInt("day")) } catch (_: Exception) { null }
                o.optString("date").takeIf { it.length == 10 }?.let { s -> try { return java.time.LocalDate.parse(s) } catch (_: Exception) {} }
                for (k in o.keys()) findDate(o.opt(k))?.let { return it }
            }
        }
        return null
    }

    /** suhu kulit tersimpan (°C selisih dari baseline), tanpa jaringan */
    fun skinTempCached(ctx: Context): Map<java.time.LocalDate, Double> =
        stP(ctx).all.mapNotNull { (k, v) -> try { java.time.LocalDate.parse(k) to (v as Float).toDouble() } catch (_: Exception) { null } }.toMap()

    /** ambil variasi suhu kulit 30 hari terakhir dari Google Health (paling sering tiap 30 menit) */
    suspend fun refreshSkinTemp(ctx: Context, force: Boolean = false): Map<java.time.LocalDate, Double> {
        if (!enabled(ctx) || needLogin(ctx)) return skinTempCached(ctx)
        val now = System.currentTimeMillis()
        val p = p(ctx)
        if (!force && now - p.getLong("st2_checked", 0) < 30 * 60_000L) return skinTempCached(ctx)
        p.edit().putLong("st2_checked", now).apply()
        val tok = token(ctx) ?: return skinTempCached(ctx)
        withContext(Dispatchers.IO) {
            try {
                val type = "daily-sleep-temperature-derivations"
                val f = "daily_sleep_temperature_derivations.date"
                val since = java.time.LocalDate.now().minusDays(30)
                val filter = "$f >= \"$since\""
                val url = "$BASE/users/me/dataTypes/$type/dataPoints?filter=" + java.net.URLEncoder.encode(filter, "UTF-8").replace("+", "%20")
                val (code, body) = get(url, tok)
                if (code !in 200..299) { AppLog.d("🔗 Google Health suhu kulit: HTTP $code ${body.replace(Regex("\\s+"), " ").take(300)}"); return@withContext }
                val arr = JSONObject(body).optJSONArray("dataPoints")
                if (arr != null && arr.length() > 0 && loggedRaw.add(type)) AppLog.d("🔗 Google Health suhu kulit contoh: ${arr.getJSONObject(arr.length() - 1).toString().take(700)}")
                val e = stP(ctx).edit(); var n = 0
                for (i in 0 until (arr?.length() ?: 0)) {
                    val o = arr!!.getJSONObject(i)
                    val d = findDate(o) ?: continue
                    // utamakan suhu malam − baseline; kolom "relativeNightlyStddev…" adalah simpangan baku (bukan selisih) → abaikan
                    val noStd = { k: String -> !k.contains("std", true) && !k.contains("dev30", true) }
                    val base = findNum(o) { k -> k.contains("baseline", true) && noStd(k) }
                    val night = findNum(o) { k -> k.contains("nightly", true) && !k.contains("baseline", true) && !k.contains("relative", true) && noStd(k) }
                    val v = (if (base != null && night != null) night - base else null)
                        ?: findNum(o) { k -> listOf("deviation", "variation", "delta", "difference").any { k.contains(it, true) } && noStd(k) }
                        ?: continue
                    if (v in -5.0..5.0) { e.putFloat(d.toString(), v.toFloat()); n++ }
                }
                e.apply()
                AppLog.d("🔗 Google Health suhu kulit: $n malam")
            } catch (e: Exception) { AppLog.d("🔗 Google Health suhu kulit error: ${e.message}") }
        }
        return skinTempCached(ctx)
    }

    /** teks ringkas, mis. "+0,3 °C" */
    fun fmtSkin(v: Double) = (if (v >= 0) "+" else "−") + "%.1f".format(java.util.Locale("id", "ID"), kotlin.math.abs(v)) + " °C"

    /** peringatan bila suhu kulit naik ≥0,5 °C dua malam terakhir berturut-turut (tanda awal sakit/kelelahan) */
    fun skinWarning(ctx: Context, today: java.time.LocalDate): String? {
        val m = skinTempCached(ctx)
        val a = m[today] ?: return null; val b = m[today.minusDays(1)]
        return when {
            a >= 1.0 -> "🌡 Suhu kulit semalam ${fmtSkin(a)} dari biasanya — cukup tinggi. Perhatikan tanda demam/flu, banyak minum, kurangi beban hari ini."
            a >= 0.5 && b != null && b >= 0.5 -> "🌡 Suhu kulit naik 2 malam berturut-turut (${fmtSkin(b)}, ${fmtSkin(a)}) — bisa tanda mau sakit, kelelahan, atau kamar terlalu panas."
            else -> null
        }
    }

    fun cached(ctx: Context): Device? {
        val b = p(ctx).getInt("gh_batt", -1); val s = p(ctx).getLong("gh_sync", 0)
        if (b < 0 && s == 0L) return null
        return Device("TRACKER", b.takeIf { it >= 0 }, null, s.takeIf { it > 0 }, p(ctx).getString("gh_dev", null))
    }

    fun disconnect(ctx: Context) {
        p(ctx).edit().putBoolean("gh_on", false).remove("gh_batt").remove("gh_sync").remove("gh_dev").remove("gh_need_login").apply()
    }
}
