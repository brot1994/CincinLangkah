package id.bram.cincinlangkah

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Cadangan & pindah data antar aplikasi (Lige Pantau ⇄ Cincin Langkah).
 * Berkas .zip berisi: data.db (semua catatan) + prefs.json (setelan, data kalibrasi tensi, dll).
 * Impor menggabungkan, tidak menghapus: catatan yang sudah ada tetap, yang belum ada ditambahkan.
 */
object Backup {
    private const val DB = "data.db"

    /** setelan yang khusus milik aplikasi tujuan — tidak ditimpa saat impor */
    private val KEEP_CFG = setOf("hapus_di_cincin", "ring_addr_set", "has_ring", "bridge_done", "hc_watch_asked", "hc_hrv_asked",
        "last_sync", "battery", "band_battery")
    /** setelan yang memang mau diambil dari sumber walau tujuan sudah punya */
    private val TAKE_CFG = setOf("band_addr", "berat", "goal", "goal_kcal", "goal_ex")

    fun fileName(ctx: Context): String {
        val app = if (BuildConfig.BAND_ONLY) "LigePantau" else "CincinLangkah"
        return "$app-cadangan-" + java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(java.util.Date()) + ".zip"
    }

    /** tulis cadangan ke [uri] (dari pemilih berkas); hasil = ringkasan */
    fun export(ctx: Context, uri: Uri): String {
        val db = Db.get(ctx)
        // pastikan isi WAL sudah tertulis ke berkas utama
        try { db.writableDatabase.rawQuery("PRAGMA wal_checkpoint(FULL)", null).use { it.moveToFirst() } } catch (_: Exception) {}
        val dbFile = ctx.getDatabasePath(DB)
        val prefsJson = JSONObject()
        val dir = File(ctx.applicationInfo.dataDir, "shared_prefs")
        for (f in dir.listFiles() ?: emptyArray()) {
            if (!f.name.endsWith(".xml")) continue
            val name = f.name.removeSuffix(".xml")
            val o = JSONObject()
            for ((k, v) in ctx.getSharedPreferences(name, Context.MODE_PRIVATE).all) {
                val e = JSONObject()
                when (v) {
                    is String -> e.put("t", "s").put("v", v)
                    is Int -> e.put("t", "i").put("v", v)
                    is Long -> e.put("t", "l").put("v", v)
                    is Float -> e.put("t", "f").put("v", v.toDouble())
                    is Boolean -> e.put("t", "b").put("v", v)
                    is Set<*> -> e.put("t", "set").put("v", JSONArray(v.map { it.toString() }))
                    else -> continue
                }
                o.put(k, e)
            }
            prefsJson.put(name, o)
        }
        ctx.contentResolver.openOutputStream(uri)?.use { os ->
            ZipOutputStream(os).use { z ->
                z.putNextEntry(ZipEntry(DB)); dbFile.inputStream().use { it.copyTo(z) }; z.closeEntry()
                z.putNextEntry(ZipEntry("prefs.json")); z.write(prefsJson.toString().toByteArray()); z.closeEntry()
                z.putNextEntry(ZipEntry("info.txt"))
                z.write(("Dari: ${ctx.packageName} v${BuildConfig.VERSION_NAME}\n").toByteArray()); z.closeEntry()
            }
        } ?: throw IllegalStateException("berkas tujuan tidak bisa dibuka")
        val n = counts(db.readableDatabase)
        AppLog.d("📤 Ekspor data: ${n.entries.joinToString { "${it.key}=${it.value}" }}")
        return "Tersimpan ${n.values.sum()} catatan (${dbFile.length() / 1024} KB)."
    }

    private fun counts(d: SQLiteDatabase): Map<String, Int> {
        val out = LinkedHashMap<String, Int>()
        d.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'android_%' AND name NOT LIKE 'sqlite_%'", null).use { c ->
            while (c.moveToNext()) {
                val t = c.getString(0)
                d.rawQuery("SELECT COUNT(*) FROM \"$t\"", null).use { k -> if (k.moveToFirst()) out[t] = k.getInt(0) }
            }
        }
        return out
    }

    private fun columns(d: SQLiteDatabase, schema: String, t: String): List<String> {
        val l = ArrayList<String>()
        d.rawQuery("PRAGMA $schema.table_info(\"$t\")", null).use { c -> while (c.moveToNext()) l += c.getString(1) }
        return l
    }

    /** gabungkan cadangan dari [uri] ke data aplikasi ini; hasil = ringkasan */
    fun import(ctx: Context, uri: Uri): String {
        val tmp = File(ctx.cacheDir, "impor").apply { deleteRecursively(); mkdirs() }
        val srcDb = File(tmp, "src.db")
        var prefsTxt: String? = null
        ctx.contentResolver.openInputStream(uri)?.use { ins ->
            ZipInputStream(ins).use { z ->
                var e = z.nextEntry
                while (e != null) {
                    when (e.name) {
                        DB -> srcDb.outputStream().use { z.copyTo(it) }
                        "prefs.json" -> prefsTxt = z.readBytes().decodeToString()
                    }
                    e = z.nextEntry
                }
            }
        } ?: throw IllegalStateException("berkas tidak bisa dibuka")
        if (!srcDb.exists() || srcDb.length() == 0L) throw IllegalStateException("berkas ini bukan cadangan Lige Pantau / Cincin Langkah")

        // 1) catatan: INSERT OR IGNORE per tabel, kolom yang sama saja
        val d = Db.get(ctx).writableDatabase
        val added = LinkedHashMap<String, Int>()
        d.execSQL("ATTACH DATABASE ? AS src", arrayOf(srcDb.absolutePath))
        try {
            val tables = ArrayList<String>()
            d.rawQuery("SELECT name FROM src.sqlite_master WHERE type='table' AND name NOT LIKE 'android_%' AND name NOT LIKE 'sqlite_%'", null)
                .use { c -> while (c.moveToNext()) tables += c.getString(0) }
            d.beginTransaction()
            try {
                for (t in tables) {
                    val mine = columns(d, "main", t)
                    if (mine.isEmpty()) continue   // tabel tidak dikenal aplikasi ini
                    val cols = columns(d, "src", t).filter { it in mine }.joinToString(",") { "\"$it\"" }
                    if (cols.isEmpty()) continue
                    val before = d.rawQuery("SELECT COUNT(*) FROM main.\"$t\"", null).use { it.moveToFirst(); it.getInt(0) }
                    d.execSQL("INSERT OR IGNORE INTO main.\"$t\" ($cols) SELECT $cols FROM src.\"$t\"")
                    val after = d.rawQuery("SELECT COUNT(*) FROM main.\"$t\"", null).use { it.moveToFirst(); it.getInt(0) }
                    if (after > before) added[t] = after - before
                }
                d.setTransactionSuccessful()
            } finally { d.endTransaction() }
        } finally { d.execSQL("DETACH DATABASE src") }

        // 2) setelan
        var prefsDone = 0
        prefsTxt?.let { txt ->
            val all = JSONObject(txt)
            for (name in all.keys()) {
                val o = all.getJSONObject(name)
                val sp = ctx.getSharedPreferences(name, Context.MODE_PRIVATE)
                val ed = sp.edit()
                for (k in o.keys()) {
                    val e = o.getJSONObject(k)
                    if (name == "bpcal" && k == "pairs") {
                        // data kalibrasi tensi: gabungkan berdasarkan waktu
                        val mine = JSONArray(sp.getString("pairs", "[]"))
                        val have = (0 until mine.length()).map { mine.getJSONObject(it).getLong("t") }.toHashSet()
                        val src = JSONArray(e.getString("v"))
                        val merged = (0 until mine.length()).map { mine.getJSONObject(it) } +
                            (0 until src.length()).map { src.getJSONObject(it) }.filter { it.getLong("t") !in have }
                        ed.putString("pairs", JSONArray(merged.sortedBy { it.getLong("t") }).toString()); prefsDone++
                        continue
                    }
                    if (name == "cfg" && k in KEEP_CFG) continue
                    val take = !sp.contains(k) || (name == "cfg" && k in TAKE_CFG)
                    if (!take) continue
                    when (e.getString("t")) {
                        "s" -> ed.putString(k, e.getString("v"))
                        "i" -> ed.putInt(k, e.getInt("v"))
                        "l" -> ed.putLong(k, e.getLong("v"))
                        "f" -> ed.putFloat(k, e.getDouble("v").toFloat())
                        "b" -> ed.putBoolean(k, e.getBoolean("v"))
                        "set" -> { val a = e.getJSONArray("v"); ed.putStringSet(k, (0 until a.length()).map { a.getString(it) }.toSet()) }
                    }
                    prefsDone++
                }
                ed.apply()
            }
        }
        tmp.deleteRecursively()
        AppLog.d("📥 Impor data: ${added.entries.joinToString { "${it.key}+${it.value}" }.ifEmpty { "tidak ada catatan baru" }}, setelan $prefsDone")
        val total = added.values.sum()
        return if (total == 0) "Tidak ada catatan baru (semua sudah ada). Setelan diperbarui: $prefsDone."
            else "Ditambahkan $total catatan: " + added.entries.joinToString { "${label(it.key)} ${it.value}" } + ". Setelan: $prefsDone."
    }

    private fun label(t: String) = when (t) {
        "band_hr" -> "detak gelang"; "band_steps" -> "langkah gelang"; "band_sleep" -> "tidur gelang"
        "heart" -> "detak cincin"; "sleep_seg" -> "tidur cincin"; "ring_sport" -> "langkah cincin"; "ring_all" -> "data cincin"
        "vital" -> "tanda vital"; "exercise" -> "olahraga"; "weight" -> "berat"; "phone" -> "langkah HP"
        else -> t
    }
}
