package id.bram.cincinlangkah

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/** Catatan makan dari foto: Gemini memperkirakan kalori & gizi, pengguna bisa koreksi lalu simpan. */
object Food {
    private val zone = ZoneId.systemDefault()
    fun dayRange(d: LocalDate) = d.atStartOfDay(zone).toInstant().toEpochMilli() to d.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

    fun eaten(ctx: Context, d: LocalDate): List<Db.Food> { val (a, b) = dayRange(d); return Db.get(ctx).foods(a, b) }

    /** kalori keluar sejauh ini: total Fitbit, atau BMR (sebanding jam berjalan) + kalori aktif */
    fun burned(ctx: Context, d: LocalDate, activeKcal: Double): Double {
        WatchData.extraFor(d)?.totalKcal?.takeIf { it > 0 }?.let { return it }
        val cfg = Program.cfg(ctx)
        val w = Db.get(ctx).latestWeight(Long.MAX_VALUE)?.second ?: cfg.w0
        val bmr = Program.bmr(w, cfg.heightCm, Program.age(cfg.birth, d), cfg.male)
        val frac = if (d == LocalDate.now()) java.time.LocalTime.now().toSecondOfDay() / 86400.0 else if (d.isBefore(LocalDate.now())) 1.0 else 0.0
        return bmr * frac + activeKcal
    }

    /** ringkasan untuk AI pelatih */
    fun summary(ctx: Context, d: LocalDate): String? {
        val l = eaten(ctx, d).takeIf { it.isNotEmpty() } ?: return null
        val t = DateTimeFormatter.ofPattern("HH:mm")
        return "Makan tercatat (perkiraan dari foto): " + l.joinToString("; ") {
            "${Instant.ofEpochMilli(it.ts).atZone(zone).format(t)} ${it.name} ${it.kcal} kkal"
        } + ". Total ${l.sumOf { it.kcal }} kkal, protein ${l.sumOf { it.prot }.roundToInt()} g, karbo ${l.sumOf { it.carb }.roundToInt()} g, lemak ${l.sumOf { it.fat }.roundToInt()} g."
    }
}

class FoodActivity : AppCompatActivity() {

    companion object {
        fun open(ctx: Context, date: LocalDate = LocalDate.now(), camera: Boolean = false) {
            ctx.startActivity(Intent(ctx, FoodActivity::class.java).putExtra("date", date.toString()).putExtra("camera", camera))
        }
    }

    private val night by lazy { Look.nightNow() }
    private val pal by lazy { Pal(night) }
    private fun px(v: Int) = (v * resources.displayMetrics.density).roundToInt()
    private val orange = Color.parseColor("#FF9F1C")
    private lateinit var date: LocalDate
    private lateinit var root: LinearLayout
    private lateinit var summary: LinearLayout
    private lateinit var resultBox: LinearLayout
    private lateinit var listBox: LinearLayout
    private var photoFile: File? = null
    private var jpeg: ByteArray? = null

    private val takePic = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (ok) photoFile?.let { f -> load(Uri.fromFile(f)) }
    }
    private val pickPic = registerForActivityResult(ActivityResultContracts.GetContent()) { uri -> uri?.let { load(it) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        date = intent.getStringExtra("date")?.let { LocalDate.parse(it) } ?: LocalDate.now()
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(16), px(8), px(16), px(28)); setBackgroundColor(pal.bg) }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(TextView(this).apply { text = "←"; textSize = 24f; setTextColor(pal.fg); setPadding(px(4), px(4), px(16), px(8)); setOnClickListener { finish() } })
        head.addView(TextView(this).apply {
            text = "🍽 Makan · " + if (date == LocalDate.now()) "hari ini" else date.format(DateTimeFormatter.ofPattern("EEE, d MMM", Locale("id", "ID")))
            textSize = 22f; typeface = Typeface.DEFAULT_BOLD; setTextColor(pal.fg)
        })
        root.addView(head)
        summary = card(); root.addView(summary, lp())

        val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun b(t: String, f: () -> Unit) = Button(this).apply {
            text = t; isAllCaps = false; textSize = 14f; setTextColor(Color.WHITE)
            background = GradientDrawable().apply { cornerRadius = px(14).toFloat(); setColor(orange) }
            setOnClickListener { f() }
        }
        btns.addView(b("📷 Foto") { camera() }, LinearLayout.LayoutParams(0, px(48), 1f).apply { marginEnd = px(8) })
        btns.addView(b("🖼 Galeri") { pickPic.launch("image/*") }, LinearLayout.LayoutParams(0, px(48), 1f).apply { marginEnd = px(8) })
        btns.addView(b("✍ Ketik") { typeOnly() }, LinearLayout.LayoutParams(0, px(48), 1f))
        root.addView(btns, lp())

        resultBox = card().apply { visibility = View.GONE }
        root.addView(resultBox, lp())
        root.addView(TextView(this).apply { text = "Tercatat"; textSize = 16f; typeface = Typeface.DEFAULT_BOLD; setTextColor(pal.fg); setPadding(px(4), px(10), 0, px(4)) })
        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(listBox)
        root.addView(TextView(this).apply {
            text = "Perkiraan dari foto bisa meleset ±20–30% (minyak, santan, gula tidak kelihatan). Koreksi angkanya kalau tahu porsi sebenarnya."
            textSize = 11f; setTextColor(pal.muted); setPadding(px(4), px(10), px(4), 0)
        })
        setContentView(ScrollView(this).apply { addView(root); setBackgroundColor(pal.bg) })
        Look.install(this, pal)
        refresh()
        if (!Ai.enabled(this)) Toast.makeText(this, "Atur AI (Gemini) dulu di Pengaturan", Toast.LENGTH_LONG).show()
        else if (intent.getBooleanExtra("camera", false) && savedInstanceState == null) camera()
    }

    private fun lp() = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(10) }
    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(px(16), px(14), px(16), px(14))
        background = GradientDrawable().apply { cornerRadius = px(20).toFloat(); setColor(pal.card); if (!night) setStroke(px(1), pal.grid) }
    }
    private fun tv(t: String, size: Float, col: Int = pal.fg, bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = size; setTextColor(col); if (bold) typeface = Typeface.DEFAULT_BOLD
    }
    private fun n(v: Double) = "%,d".format(v.roundToInt()).replace(',', '.')

    private fun camera() {
        if (!Ai.enabled(this)) { Toast.makeText(this, "Atur AI (Gemini) dulu di Pengaturan", Toast.LENGTH_LONG).show(); return }
        val dir = File(cacheDir, "food").apply { mkdirs() }
        val f = File(dir, "foto.jpg"); photoFile = f
        takePic.launch(FileProvider.getUriForFile(this, "$packageName.files", f))
    }

    private fun typeOnly() {
        val et = EditText(this).apply { hint = "mis. 2 potong martabak manis, kopi susu"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE }
        AlertDialog.Builder(this).setTitle("Apa yang dimakan?").setView(et)
            .setPositiveButton("Hitung") { _, _ -> if (et.text.isNotBlank()) { jpeg = null; analyze(et.text.toString()) } }
            .setNegativeButton("Batal", null).show()
    }

    /** baca & kecilkan foto (sisi terpanjang 1024 px) */
    private fun load(uri: Uri) {
        lifecycleScope.launch {
            val bytes = withContext(Dispatchers.IO) {
                try {
                    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
                    var ss = 1; while (maxOf(o.outWidth, o.outHeight) / ss > 2048) ss *= 2
                    val bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = ss }) } ?: return@withContext null
                    val sc = 1024f / maxOf(bmp.width, bmp.height)
                    val small = if (sc < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * sc).toInt(), (bmp.height * sc).toInt(), true) else bmp
                    ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, 82, it) }.toByteArray()
                } catch (e: Exception) { null }
            }
            if (bytes == null) { Toast.makeText(this@FoodActivity, "Foto tidak bisa dibaca", Toast.LENGTH_SHORT).show(); return@launch }
            jpeg = bytes
            analyze("")
        }
    }

    private class Item(val name: String, val portion: String, var kcal: Double, val prot: Double, val carb: Double, val fat: Double, val base: Double)

    private fun analyze(note: String) {
        resultBox.visibility = View.VISIBLE
        resultBox.removeAllViews()
        jpeg?.let { b -> resultBox.addView(ImageView(this).apply {
            setImageBitmap(BitmapFactory.decodeByteArray(b, 0, b.size)); adjustViewBounds = true; scaleType = ImageView.ScaleType.CENTER_CROP
        }, LinearLayout.LayoutParams(MATCH_PARENT, px(180)).apply { bottomMargin = px(10) }) }
        resultBox.addView(tv("✨ ${Ai.name(this)} sedang menghitung…", 14f, pal.muted))
        lifecycleScope.launch {
            try {
                val raw = Ai.food(this@FoodActivity, jpeg, note)
                val js = JSONObject(raw.substringAfter("```json").substringAfter("```").substringBeforeLast("```").trim().let { t ->
                    if (t.startsWith("{")) t else raw.substring(raw.indexOf('{'), raw.lastIndexOf('}') + 1) })
                val arr = js.optJSONArray("items") ?: JSONArray()
                val items = (0 until arr.length()).map { arr.getJSONObject(it) }.map {
                    Item(it.optString("nama"), it.optString("porsi"), it.optDouble("kkal", 0.0), it.optDouble("protein", 0.0),
                        it.optDouble("karbo", 0.0), it.optDouble("lemak", 0.0), it.optDouble("kkal", 0.0))
                }
                showResult(items, js.optString("catatan"), note)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
                resultBox.removeViewAt(resultBox.childCount - 1)
                resultBox.addView(tv("✖ Gagal: ${Ai.explain(e.message ?: "")}", 14f, Color.parseColor("#E74C3C")))
                resultBox.addView(Button(this@FoodActivity).apply { text = "Coba lagi"; isAllCaps = false; setOnClickListener { analyze(note) } })
            }
        }
    }

    private fun showResult(items: List<Item>, catatan: String, note: String) {
        resultBox.removeViewAt(resultBox.childCount - 1)
        if (items.isEmpty()) {
            resultBox.addView(tv("Tidak ada makanan yang dikenali. ${catatan}", 14f, pal.muted)); return
        }
        var mult = 1.0
        val total = tv("", 26f, pal.fg, true)
        val macro = tv("", 12.5f, pal.muted)
        val kcalFields = ArrayList<EditText>()
        fun upd() {
            val k = items.sumOf { it.kcal } * mult
            total.text = "${n(k)} kkal"
            macro.text = "protein ${n(items.sumOf { it.prot } * mult)} g · karbo ${n(items.sumOf { it.carb } * mult)} g · lemak ${n(items.sumOf { it.fat } * mult)} g"
        }
        resultBox.addView(total); resultBox.addView(macro)
        for (it in items) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, px(6), 0, 0) }
            row.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(tv(it.name, 14.5f))
                if (it.portion.isNotBlank()) addView(tv(it.portion, 11.5f, pal.muted))
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            val et = EditText(this).apply {
                setText(it.kcal.roundToInt().toString()); inputType = InputType.TYPE_CLASS_NUMBER; textSize = 15f; gravity = Gravity.END
                setTextColor(pal.fg)
                addTextChangedListener(object : android.text.TextWatcher {
                    override fun afterTextChanged(s: android.text.Editable?) { it.kcal = s.toString().toDoubleOrNull() ?: 0.0; upd() }
                    override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                })
            }
            kcalFields += et
            row.addView(et, LinearLayout.LayoutParams(px(80), WRAP_CONTENT))
            row.addView(tv(" kkal", 12f, pal.muted))
            resultBox.addView(row)
        }
        // porsi keseluruhan
        val porsi = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, px(10), 0, px(4)) }
        porsi.addView(tv("Porsi dimakan: ", 13f, pal.muted))
        val chips = ArrayList<TextView>()
        for ((lbl, m) in listOf("½" to 0.5, "¾" to 0.75, "1" to 1.0, "1½" to 1.5, "2" to 2.0)) {
            val c = tv(lbl, 14f).apply {
                setPadding(px(12), px(5), px(12), px(5)); gravity = Gravity.CENTER
                setOnClickListener { _ -> mult = m; chips.forEach { x -> x.background = chipBg(x === this) }; upd() }
                background = chipBg(m == 1.0)
            }
            chips += c
            porsi.addView(c, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = px(6) })
        }
        resultBox.addView(porsi)
        if (catatan.isNotBlank()) resultBox.addView(tv("💬 $catatan", 12.5f, pal.muted).apply { setPadding(0, px(4), 0, px(4)) })
        // koreksi lewat keterangan
        val fix = EditText(this).apply { hint = "Koreksi, mis. \"itu ikan, bukan ayam\" / \"nasi setengah\""; textSize = 13.5f; setTextColor(pal.fg); setText(note) }
        resultBox.addView(fix)
        val act = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, px(8), 0, 0) }
        act.addView(Button(this).apply { text = "↻ Hitung ulang"; isAllCaps = false; setOnClickListener { analyze(fix.text.toString()) } },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = px(8) })
        act.addView(Button(this).apply {
            text = "✓ Simpan"; isAllCaps = false; setTextColor(Color.WHITE)
            background = GradientDrawable().apply { cornerRadius = px(12).toFloat(); setColor(Color.parseColor("#2ECC71")) }
            setOnClickListener {
                val ts = if (date == LocalDate.now()) System.currentTimeMillis() else date.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                val arr = JSONArray(); items.forEach { i -> arr.put(JSONObject().put("nama", i.name).put("porsi", i.portion).put("kkal", (i.kcal * mult).roundToInt())) }
                Db.get(this@FoodActivity).putFood(Db.Food(ts, items.joinToString(", ") { i -> i.name } + if (mult != 1.0) " (×${mult.toString().removeSuffix(".0")})" else "",
                    (items.sumOf { i -> i.kcal } * mult).roundToInt(), items.sumOf { i -> i.prot } * mult, items.sumOf { i -> i.carb } * mult, items.sumOf { i -> i.fat } * mult, arr.toString()))
                AppLog.d("🍽 Makan dicatat: ${(items.sumOf { i -> i.kcal } * mult).roundToInt()} kkal")
                resultBox.visibility = View.GONE; jpeg = null
                refresh()
            }
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        resultBox.addView(act)
        upd()
    }

    private fun chipBg(on: Boolean) = GradientDrawable().apply {
        cornerRadius = px(14).toFloat()
        if (on) setColor(androidx.core.graphics.ColorUtils.blendARGB(pal.card, orange, 0.35f)) else setStroke(px(1), pal.grid)
    }

    private fun refresh() {
        val list = Food.eaten(this, date)
        val inK = list.sumOf { it.kcal }.toDouble()
        lifecycleScope.launch {
            var active = 0.0
            try { if (WatchData.extraFor(date) == null) WatchData.extra(this@FoodActivity, date) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) {}
            try { active = withContext(Dispatchers.IO) { Report.build(this@FoodActivity, date, null).kcal } } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) {}
            val out = Food.burned(this@FoodActivity, date, active)
            summary.removeAllViews()
            val row = LinearLayout(this@FoodActivity).apply { orientation = LinearLayout.HORIZONTAL }
            fun col(lbl: String, v: String, c: Int) = LinearLayout(this@FoodActivity).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                addView(tv(v, 22f, c, true).apply { gravity = Gravity.CENTER })
                addView(tv(lbl, 12f, pal.muted).apply { gravity = Gravity.CENTER })
            }
            val diff = inK - out
            row.addView(col("masuk", n(inK), orange), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            row.addView(col("keluar" + if (WatchData.extraFor(date)?.totalKcal != null) " (Fitbit)" else "", n(out), Color.parseColor("#2ECC71")), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            row.addView(col(if (diff <= 0) "defisit" else "surplus", n(kotlin.math.abs(diff)), if (diff <= 0) Color.parseColor("#3498DB") else Color.parseColor("#E74C3C")),
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            summary.addView(row)
            if (list.isNotEmpty()) summary.addView(tv("protein ${n(list.sumOf { it.prot })} g · karbo ${n(list.sumOf { it.carb })} g · lemak ${n(list.sumOf { it.fat })} g", 12.5f, pal.muted).apply {
                gravity = Gravity.CENTER; setPadding(0, px(8), 0, 0) })
            Program.today(this@FoodActivity, date)?.let { p -> summary.addView(tv("Target program: makan ±${p.intake} kkal, protein ${p.protein} g", 12f, pal.muted).apply { gravity = Gravity.CENTER }) }
            if (date == LocalDate.now()) summary.addView(tv("Keluar = sejauh ini hari ini; akan terus bertambah sampai malam.", 11f, pal.muted).apply { gravity = Gravity.CENTER; setPadding(0, px(4), 0, 0) })
        }
        listBox.removeAllViews()
        if (list.isEmpty()) listBox.addView(tv("Belum ada. Foto makananmu sebelum dimakan 📷", 13.5f, pal.muted).apply { setPadding(px(4), px(4), 0, 0) })
        val t = DateTimeFormatter.ofPattern("HH:mm")
        for (f in list.reversed()) {
            val c = card().apply {
                setOnLongClickListener {
                    AlertDialog.Builder(this@FoodActivity).setMessage("Hapus \"${f.name}\"?")
                        .setPositiveButton("Hapus") { _, _ -> Db.get(this@FoodActivity).deleteFood(f.ts); refresh() }
                        .setNegativeButton("Batal", null).show(); true
                }
            }
            val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            top.addView(tv(Instant.ofEpochMilli(f.ts).atZone(ZoneId.systemDefault()).format(t), 12.5f, pal.muted), LinearLayout.LayoutParams(px(46), WRAP_CONTENT))
            top.addView(tv(f.name, 14.5f).apply { maxLines = 2 }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            top.addView(tv("${f.kcal} kkal", 15f, orange, true))
            c.addView(top)
            c.addView(tv("P ${n(f.prot)} g · K ${n(f.carb)} g · L ${n(f.fat)} g · tahan lama untuk hapus", 11f, pal.muted).apply { setPadding(px(46), px(2), 0, 0) })
            listBox.addView(c, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(6) })
        }
    }
}
