package id.bram.cincinlangkah

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Komentar AI opsional: Gemini (ada free tier) atau Claude (berbayar), dengan API key milik pengguna. */
object Ai {
    const val OFF = "off"; const val GEMINI = "gemini"; const val CLAUDE = "claude"
    const val DEF_GEMINI = "gemini-flash-latest"
    const val DEF_CLAUDE = "claude-haiku-5-5"
    /** cadangan kalau model utama sedang penuh (503/429) */
    private val FALLBACK_GEMINI = listOf("gemini-flash-lite-latest", "gemini-2.5-flash")
    @Volatile var lastModel = ""
    private val noThinkCfg = java.util.Collections.synchronizedSet(HashSet<String>())
    @Volatile private var readTimeoutMs = 60_000

    /** Penjelasan singkat untuk pesan error yang umum. */
    fun explain(msg: String): String = when {
        msg.contains("503") || msg.contains("high demand", true) || msg.contains("overloaded", true) ->
            "Server AI sedang penuh — API key-mu SUDAH BENAR, cuma servernya sibuk. Coba lagi beberapa menit lagi; " +
                "aplikasi juga otomatis mencoba ulang & pindah ke model cadangan."
        msg.contains("429") -> "Kuota gratis per menit/hari sedang habis. Tunggu sebentar (atau besok untuk kuota harian)."
        msg.contains("401") || msg.contains("403") || msg.contains("API key", true) || msg.contains("API_KEY", true) ->
            "API key ditolak — kemungkinan salah salin. Salin ulang dengan tombol Copy key di AI Studio."
        msg.contains("404") || msg.contains("not found", true) -> "Nama model tidak dikenal. Kosongkan kolom Model supaya kembali ke default."
        msg.contains("Unable to resolve host", true) || msg.contains("timeout", true) -> "Tidak ada koneksi internet / timeout."
        else -> "Pesan lengkap tercatat juga di Pengaturan & log (dashboard) — bisa dibagikan."
    }

    private fun p(ctx: Context) = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)
    fun provider(ctx: Context) = p(ctx).getString("ai_provider", OFF) ?: OFF
    fun key(ctx: Context, prov: String = provider(ctx)) = p(ctx).getString("ai_key_$prov", "") ?: ""
    fun model(ctx: Context, prov: String = provider(ctx)) =
        p(ctx).getString("ai_model_$prov", null)?.takeIf { it.isNotBlank() } ?: if (prov == CLAUDE) DEF_CLAUDE else DEF_GEMINI
    fun enabled(ctx: Context) = provider(ctx) != OFF && key(ctx).isNotBlank()
    fun name(ctx: Context) = when (provider(ctx)) { GEMINI -> "Gemini"; CLAUDE -> "Claude"; else -> "AI" }

    fun save(ctx: Context, prov: String, key: String?, model: String?) {
        val e = p(ctx).edit().putString("ai_provider", prov)
        if (key != null) e.putString("ai_key_$prov", key.trim())
        if (model != null) e.putString("ai_model_$prov", model.trim())
        e.apply()
    }

    val SYSTEM get() = if (!BuildConfig.BAND_ONLY) SYSTEM_BASE else SYSTEM_BASE
        .replace("\"Cincin Langkah\"", "\"Lige Pantau\"")
        .replace("cincin pintar R11M (HRV/tensi/SpO2 diukur beberapa kali per malam, bukan kontinu), step counter HP, dan kadang jam/gelang.",
            "gelang Lige H59 (detak jantung tiap 5 menit, HRV & stres tiap 30 menit), step counter HP, dan kadang jam lain.")
        .replace("Ingat data cincin bisa bolong", "Ingat data gelang bisa bolong")

    private val SYSTEM_BASE = """
Kamu adalah pelatih kesehatan pribadi di aplikasi "Cincin Langkah", gayanya seperti pelatih di aplikasi Whoop: jujur, hangat, to the point.
Data berasal dari cincin pintar R11M (HRV/tensi/SpO2 diukur beberapa kali per malam, bukan kontinu), step counter HP, dan kadang jam/gelang.
Aturan:
- Bahasa Indonesia santai (pakai "kamu"), tanpa basa-basi pembuka.
- Bandingkan dengan pola normal penggunanya sendiri, sebut angka penting.
- Beri 2–4 saran konkret yang bisa dilakukan HARI INI (jam, menit, porsi), sesuaikan dengan program turun berat & jadwal olahraganya bila ada.
- Jangan mendiagnosis. Kalau ada tanda yang mengkhawatirkan (SpO2 malam < 90%, detak istirahat naik tajam beberapa hari, dsb.) sarankan cek ke dokter dengan tenang.
- Jangan menyarankan makan di bawah target kalori programnya.
- Ingat data cincin bisa bolong; kalau data kurang, katakan saja.
- Format: teks biasa, boleh emoji di awal poin, tanpa tabel, tanpa markdown tebal/judul.
""".trimIndent()

    /** Kirim pesan; history = pasangan (user, assistant) sebelumnya. */
    suspend fun ask(ctx: Context, user: String, history: List<Pair<String, String>> = emptyList(), maxTokens: Int = 700): String =
        withContext(Dispatchers.IO) {
            val prov = provider(ctx); val k = key(ctx); val m = model(ctx)
            require(prov != OFF && k.isNotBlank()) { "AI belum diatur" }
            // kalau model utama baru saja lambat/penuh, 3 jam ke depan langsung pakai model cadangan
            val slow = p(ctx).getLong("ai_slow_until", 0L) > System.currentTimeMillis()
            val models = if (prov == GEMINI) (if (slow) FALLBACK_GEMINI + m else listOf(m) + FALLBACK_GEMINI).distinct() else listOf(m)
            var last: Exception? = null
            for (model in models) {
                // coba ulang dengan jeda kalau server sibuk
                for (attempt in 0..2) {
                    try {
                        // model utama diberi 40 dtk; cadangan (lebih cepat) 60 dtk
                        readTimeoutMs = if (model == models.first() && models.size > 1) 40_000 else 60_000
                        val t = if (prov == GEMINI) gemini(k, model, user, history, maxTokens) else claude(k, model, user, history, maxTokens)
                        lastModel = model
                        return@withContext t
                    } catch (e: Exception) {
                        last = e
                        AppLog.d("✨ AI gagal ($model, coba ${attempt + 1}): ${e.message}")
                        val m2 = e.message ?: ""
                        if (prov == GEMINI && model == m && (m2.contains("timeout", true) || m2.contains("HTTP 503") || e is java.net.SocketTimeoutException))
                            p(ctx).edit().putLong("ai_slow_until", System.currentTimeMillis() + 3 * 3_600_000L).apply()
                        // model lambat (timeout): jangan diulang, langsung pindah ke model cadangan yang lebih cepat
                        if (m2.contains("timeout", true) || e is java.net.SocketTimeoutException) break
                        val busy = m2.contains("HTTP 503") || m2.contains("HTTP 429") || m2.contains("HTTP 529") || m2.contains("HTTP 500")
                        if (!busy) break
                        if (attempt < 2) kotlinx.coroutines.delay(if (attempt == 0) 3_000L else 8_000L)
                    }
                }
                val msg = last?.message ?: ""
                if (!(msg.contains("HTTP 503") || msg.contains("HTTP 429") || msg.contains("HTTP 404") || msg.contains("Respons kosong") ||
                        msg.contains("timeout", true) || last is java.net.SocketTimeoutException)) break // key salah dsb: jangan ganti model
            }
            throw last ?: RuntimeException("gagal")
        }

    private const val FOOD_SYS = """Kamu ahli gizi Indonesia. Tugasmu memperkirakan kandungan gizi makanan/minuman dari foto dan/atau keterangan.
Kenali makanan Indonesia (nasi, lauk, sambal, gorengan, kuah santan, es teh manis, kopi susu, dll.).
Perkirakan porsi dari ukuran piring/sendok di foto. Ingat minyak goreng, santan dan gula yang tidak terlihat.
Jawab HANYA JSON dengan bentuk:
{"items":[{"nama":"Nasi putih","porsi":"1 piring ±150 g","kkal":195,"protein":4,"karbo":43,"lemak":0.5}],"catatan":"satu kalimat singkat"}
Angka = perkiraan terbaik (bukan rentang). Kalau foto bukan makanan, kembalikan items kosong dan jelaskan di catatan."""

    /** Perkirakan gizi makanan dari foto (JPEG) dan/atau keterangan teks. Hasil: teks JSON. */
    suspend fun food(ctx: Context, jpeg: ByteArray?, note: String): String = withContext(Dispatchers.IO) {
        val prov = provider(ctx); val k = key(ctx)
        require(prov != OFF && k.isNotBlank()) { "AI belum diatur (Pengaturan → AI)" }
        val ask = "Perkirakan gizi makanan ini." + (if (note.isNotBlank()) " Keterangan dari pengguna: $note" else "")
        val b64 = jpeg?.let { android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) }
        readTimeoutMs = 60_000
        if (prov == GEMINI) {
            val models = (listOf(model(ctx)) + FALLBACK_GEMINI).distinct()
            var last: Exception? = null
            for (m in models) {
                try {
                    val parts = JSONArray()
                    if (b64 != null) parts.put(JSONObject().put("inline_data", JSONObject().put("mime_type", "image/jpeg").put("data", b64)))
                    parts.put(JSONObject().put("text", ask))
                    val body = JSONObject()
                        .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", FOOD_SYS))))
                        .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
                        .put("generationConfig", JSONObject().put("temperature", 0.2).put("maxOutputTokens", 2048).put("responseMimeType", "application/json"))
                    val url = "https://generativelanguage.googleapis.com/v1beta/models/${URLEncoder.encode(m, "UTF-8")}:generateContent"
                    val r = JSONObject(post(url, mapOf("x-goog-api-key" to k), body.toString()))
                    val ps = r.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
                        ?: throw RuntimeException("Respons kosong")
                    val t = (0 until ps.length()).map { ps.getJSONObject(it) }.filter { !it.optBoolean("thought") }.joinToString("") { it.optString("text") }.trim()
                    if (t.isEmpty()) throw RuntimeException("Respons kosong")
                    lastModel = m
                    AppLog.d("🍽 $m menilai makanan")
                    return@withContext t
                } catch (e: Exception) {
                    last = e; AppLog.d("🍽 AI makanan gagal ($m): ${e.message}")
                    val msg = e.message ?: ""
                    if (!(msg.contains("HTTP 5") || msg.contains("HTTP 429") || msg.contains("HTTP 404") || msg.contains("kosong") || e is java.net.SocketTimeoutException)) break
                }
            }
            throw last ?: RuntimeException("gagal")
        } else {
            val content = JSONArray()
            if (b64 != null) content.put(JSONObject().put("type", "image").put("source", JSONObject().put("type", "base64").put("media_type", "image/jpeg").put("data", b64)))
            content.put(JSONObject().put("type", "text").put("text", ask))
            val body = JSONObject().put("model", model(ctx)).put("max_tokens", 1500).put("system", FOOD_SYS)
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", content)))
            val r = JSONObject(post("https://api.anthropic.com/v1/messages", mapOf("x-api-key" to k, "anthropic-version" to "2023-06-01"), body.toString()))
            val c = r.getJSONArray("content")
            (0 until c.length()).map { c.getJSONObject(it) }.filter { it.optString("type") == "text" }.joinToString("") { it.getString("text") }.trim()
        }
    }

    private fun post(url: String, headers: Map<String, String>, body: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true
        c.connectTimeout = 20_000; c.readTimeout = readTimeoutMs
        c.setRequestProperty("Content-Type", "application/json")
        headers.forEach { (a, b) -> c.setRequestProperty(a, b) }
        c.outputStream.use { it.write(body.toByteArray()) }
        val code = c.responseCode
        val txt = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) {
            val msg = try { JSONObject(txt).getJSONObject("error").getString("message") } catch (_: Exception) { txt.take(200) }
            throw RuntimeException("HTTP $code: $msg")
        }
        return txt
    }

    private fun gemini(key: String, model: String, user: String, hist: List<Pair<String, String>>, maxTokens: Int): String {
        val contents = JSONArray()
        fun add(role: String, t: String) = contents.put(JSONObject().put("role", role).put("parts", JSONArray().put(JSONObject().put("text", t))))
        for ((u, a) in hist) { add("user", u); add("model", a) }
        add("user", user)
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", SYSTEM))))
            .put("contents", contents)
        val gc = JSONObject().put("temperature", 0.6).put("maxOutputTokens", 4096)
        // berpikir dibuat ringan supaya cepat (komentar harian tidak butuh penalaran panjang);
        // model yang tidak mengenal pengaturan ini otomatis dikirim ulang tanpa pengaturan tsb.
        val useThink = model !in noThinkCfg
        if (useThink) gc.put("thinkingConfig", JSONObject().put("thinkingLevel", "low"))
        body.put("generationConfig", gc)
        val url = "https://generativelanguage.googleapis.com/v1beta/models/${URLEncoder.encode(model, "UTF-8")}:generateContent"
        val t0 = System.currentTimeMillis()
        val raw = try { post(url, mapOf("x-goog-api-key" to key), body.toString()) } catch (e: RuntimeException) {
            if (useThink && e.message?.contains("HTTP 400") == true && e.message?.contains("think", true) == true) {
                noThinkCfg += model
                return gemini(key, model, user, hist, maxTokens)
            }
            throw e
        }
        val r = JSONObject(raw)
        val cand = r.optJSONArray("candidates")?.optJSONObject(0)
            ?: throw RuntimeException("Respons kosong (${r.optJSONObject("promptFeedback")?.optString("blockReason") ?: "tanpa kandidat"})")
        val parts = cand.optJSONObject("content")?.optJSONArray("parts")
        val text = if (parts == null) "" else (0 until parts.length()).map { parts.getJSONObject(it) }
            .filter { !it.optBoolean("thought") }.joinToString("") { it.optString("text") }.trim()
        if (text.isEmpty()) throw RuntimeException("Respons kosong (${cand.optString("finishReason", "?")})")
        AppLog.d("✨ $model menjawab dalam ${(System.currentTimeMillis() - t0) / 1000} dtk")
        return text
    }

    private fun claude(key: String, model: String, user: String, hist: List<Pair<String, String>>, maxTokens: Int): String {
        val msgs = JSONArray()
        for ((u, a) in hist) { msgs.put(JSONObject().put("role", "user").put("content", u)); msgs.put(JSONObject().put("role", "assistant").put("content", a)) }
        msgs.put(JSONObject().put("role", "user").put("content", user))
        val body = JSONObject().put("model", model).put("max_tokens", maxTokens).put("system", SYSTEM).put("messages", msgs)
        val r = JSONObject(post("https://api.anthropic.com/v1/messages",
            mapOf("x-api-key" to key, "anthropic-version" to "2023-06-01"), body.toString()))
        val c = r.getJSONArray("content")
        return (0 until c.length()).map { c.getJSONObject(it) }.filter { it.optString("type") == "text" }
            .joinToString("") { it.getString("text") }.trim()
    }
}
