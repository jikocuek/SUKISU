package com.lapis.app

import android.app.Activity
import android.app.WallpaperManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lapis: pengelola "modul" tampilan TANPA root.
 * Modul = berkas JSON berisi daftar setting sistem (daftar putih) + wallpaper gradasi.
 * Setting ditulis lewat izin WRITE_SECURE_SETTINGS yang diberikan sekali via ADB.
 * Nilai lama disimpan, jadi modul bisa dimatikan dan setting kembali seperti semula.
 */
class MainActivity : Activity() {
    private lateinit var web: WebView

    private val sp by lazy { getSharedPreferences("lapis", MODE_PRIVATE) }

    // Hanya key ini yang boleh disentuh modul (impor dari orang lain pun tidak bisa keluar dari daftar ini).
    private val allowed = listOf(
        "global:window_animation_scale",
        "global:transition_animation_scale",
        "global:animator_duration_scale",
        "system:font_scale",
        "system:min_refresh_rate",
        "system:peak_refresh_rate",
        "secure:ui_night_mode",
        "secure:theme_customization_overlay_packages"
    )

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        web = WebView(this)
        web.setBackgroundColor(Color.BLACK)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.webViewClient = WebViewClient()
        web.addJavascriptInterface(Bridge(), "Native")
        web.loadUrl("file:///android_asset/index.html")
        setContentView(web)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        finish()
    }

    // ---------- izin & setting ----------
    private fun canWrite(): Boolean =
        checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED

    private fun getSet(table: String, key: String): String? {
        val cr = contentResolver
        return when (table) {
            "global" -> Settings.Global.getString(cr, key)
            "secure" -> Settings.Secure.getString(cr, key)
            else -> Settings.System.getString(cr, key)
        }
    }

    private fun putSet(table: String, key: String, v: String?): Boolean {
        val cr = contentResolver
        return when (table) {
            "global" -> Settings.Global.putString(cr, key, v)
            "secure" -> Settings.Secure.putString(cr, key, v)
            else -> Settings.System.putString(cr, key, v)
        }
    }

    // ---------- daftar modul ----------
    private fun allModules(): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        try {
            val names = assets.list("modules") ?: arrayOf<String>()
            for (n in names) {
                if (!n.endsWith(".json")) continue
                val t = assets.open("modules/$n").bufferedReader().use { it.readText() }
                out.add(JSONObject(t).put("builtin", true))
            }
        } catch (e: Exception) { }
        try {
            val a = JSONArray(sp.getString("user", "[]") ?: "[]")
            for (i in 0 until a.length()) out.add(a.getJSONObject(i).put("builtin", false))
        } catch (e: Exception) { }
        return out
    }

    private fun state(): JSONObject = try {
        JSONObject(sp.getString("on", "{}") ?: "{}")
    } catch (e: Exception) {
        JSONObject()
    }

    private fun saveState(o: JSONObject) {
        sp.edit().putString("on", o.toString()).apply()
    }

    // ---------- wallpaper gradasi ----------
    private fun setWall(w: JSONObject) {
        val arr = w.getJSONArray("colors")
        val cols = IntArray(arr.length())
        for (i in 0 until arr.length()) cols[i] = Color.parseColor(arr.getString(i))
        if (cols.size < 2) return
        val dm = resources.displayMetrics
        val bw = dm.widthPixels
        val bh = dm.heightPixels
        val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val ang = Math.toRadians(w.optDouble("angle", 135.0))
        val cx = bw / 2f
        val cy = bh / 2f
        val r = Math.hypot(bw.toDouble(), bh.toDouble()).toFloat() / 2f
        val dx = (Math.cos(ang) * r).toFloat()
        val dy = (Math.sin(ang) * r).toFloat()
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = LinearGradient(cx - dx, cy - dy, cx + dx, cy + dy, cols, null, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, bw.toFloat(), bh.toFloat(), p)
        val g = w.optJSONArray("glow")
        if (g != null) {
            for (i in 0 until g.length()) {
                val o = g.getJSONObject(i)
                val col = Color.parseColor(o.getString("color"))
                val rr = (o.optDouble("r", 0.5) * bw).toFloat()
                val gx = (o.optDouble("x", 0.5) * bw).toFloat()
                val gy = (o.optDouble("y", 0.5) * bh).toFloat()
                val inner = Color.argb(150, Color.red(col), Color.green(col), Color.blue(col))
                val outer = Color.argb(0, Color.red(col), Color.green(col), Color.blue(col))
                val gp = Paint(Paint.ANTI_ALIAS_FLAG)
                gp.shader = RadialGradient(gx, gy, rr, intArrayOf(inner, outer), null, Shader.TileMode.CLAMP)
                c.drawCircle(gx, gy, rr, gp)
            }
        }
        WallpaperManager.getInstance(this).setBitmap(bmp)
    }

    // ---------- aktif / nonaktif ----------
    private fun doEnable(id: String): String {
        if (!canWrite()) return "ERR:Izin belum diberikan. Buka tab Setup."
        val m = allModules().firstOrNull { it.optString("id") == id } ?: return "ERR:Modul tidak ditemukan"
        val on = state()
        if (on.has(id)) return "ERR:Modul sudah aktif"
        val backup = JSONArray()
        var ok = 0
        var skip = 0
        val set = m.optJSONArray("set") ?: JSONArray()
        for (i in 0 until set.length()) {
            val e = set.getJSONObject(i)
            val t = e.optString("table")
            val k = e.optString("key")
            val v = e.optString("value")
            if (!allowed.contains("$t:$k")) { skip++; continue }
            try {
                val old = getSet(t, k)
                if (putSet(t, k, v)) {
                    backup.put(JSONObject().put("t", t).put("k", k).put("o", old ?: JSONObject.NULL))
                    ok++
                } else skip++
            } catch (x: Exception) { skip++ }
        }
        val w = m.optJSONObject("wallpaper")
        if (w != null) {
            try { setWall(w); ok++ } catch (x: Exception) { skip++ }
        }
        if (ok == 0) return "ERR:Tidak ada yang berhasil diterapkan ($skip dilewati)"
        on.put(id, backup)
        saveState(on)
        return "OK:$ok diterapkan, $skip dilewati"
    }

    private fun doDisable(id: String): String {
        if (!canWrite()) return "ERR:Izin belum diberikan. Buka tab Setup."
        val on = state()
        val b = on.optJSONArray(id) ?: return "ERR:Modul tidak aktif"
        for (i in b.length() - 1 downTo 0) {
            val e = b.getJSONObject(i)
            try {
                putSet(e.getString("t"), e.getString("k"), if (e.isNull("o")) null else e.getString("o"))
            } catch (x: Exception) { }
        }
        on.remove(id)
        saveState(on)
        return "OK:Dimatikan, setting dikembalikan (wallpaper tidak ikut dikembalikan)"
    }

    private fun done(cb: Int, r: String) {
        web.post { web.evaluateJavascript("window.onRes&&onRes($cb,${JSONObject.quote(r)})", null) }
    }

    inner class Bridge {
        @JavascriptInterface
        fun status(): String = JSONObject()
            .put("granted", canWrite())
            .put("pkg", packageName)
            .put("sdk", Build.VERSION.SDK_INT)
            .toString()

        @JavascriptInterface
        fun allowedKeys(): String = allowed.joinToString("\n")

        @JavascriptInterface
        fun list(): String {
            val on = state()
            val a = JSONArray()
            for (m in allModules()) {
                val id = m.optString("id")
                a.put(
                    JSONObject()
                        .put("id", id)
                        .put("name", m.optString("name", id))
                        .put("author", m.optString("author"))
                        .put("desc", m.optString("desc"))
                        .put("builtin", m.optBoolean("builtin"))
                        .put("on", on.has(id))
                        .put("tags", m.optJSONArray("tags") ?: JSONArray())
                )
            }
            return a.toString()
        }

        @JavascriptInterface
        fun enable(id: String, cb: Int) {
            Thread { done(cb, try { doEnable(id) } catch (e: Exception) { "ERR:Gagal (${e.message})" }) }.start()
        }

        @JavascriptInterface
        fun disable(id: String, cb: Int) {
            Thread { done(cb, try { doDisable(id) } catch (e: Exception) { "ERR:Gagal (${e.message})" }) }.start()
        }

        @JavascriptInterface
        fun addModule(json: String): String {
            val m = try { JSONObject(json) } catch (e: Exception) { return "ERR:JSON tidak valid" }
            val id = m.optString("id")
            if (!Regex("[a-z0-9_-]{1,32}").matches(id)) return "ERR:id harus a-z 0-9 _ - (maks 32 karakter)"
            if (allModules().any { it.optString("id") == id && it.optBoolean("builtin") }) return "ERR:id dipakai modul bawaan"
            if (m.optString("name").isEmpty()) return "ERR:name wajib diisi"
            val old = try { JSONArray(sp.getString("user", "[]") ?: "[]") } catch (e: Exception) { JSONArray() }
            val n = JSONArray()
            for (i in 0 until old.length()) {
                val o = old.getJSONObject(i)
                if (o.optString("id") != id) n.put(o)
            }
            n.put(m)
            sp.edit().putString("user", n.toString()).apply()
            return "OK:Modul ditambahkan"
        }

        @JavascriptInterface
        fun removeModule(id: String): String {
            if (state().has(id)) {
                val r = doDisable(id)
                if (r.startsWith("ERR")) return r
            }
            val old = try { JSONArray(sp.getString("user", "[]") ?: "[]") } catch (e: Exception) { JSONArray() }
            val n = JSONArray()
            for (i in 0 until old.length()) {
                val o = old.getJSONObject(i)
                if (o.optString("id") != id) n.put(o)
            }
            sp.edit().putString("user", n.toString()).apply()
            return "OK:Modul dihapus"
        }

        @JavascriptInterface
        fun copy(t: String) {
            runOnUiThread {
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("adb", t))
                    Toast.makeText(this@MainActivity, "Tersalin", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) { }
            }
        }
    }
}
