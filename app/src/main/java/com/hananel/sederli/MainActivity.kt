package com.hananel.sederli

import android.Manifest
import android.app.Activity
import android.content.ContentUris
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Size
import android.view.HapticFeedbackConstants
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewAssetLoader
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : ComponentActivity() {

    private lateinit var web: WebView
    private val io = Executors.newSingleThreadExecutor()
    private val videos = HashSet<Long>()
    private val cancel = AtomicBoolean(false)
    @Volatile private var pendingMove: List<Pair<Long, String>>? = null
    @Volatile private var pendingTrash: List<Long>? = null
    @Volatile private var pendingUndo: List<Pair<Long, String>>? = null
    private val movesLock = Any()

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            js("onPermission(${hasPerm()})")
        }

    private val senderLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
            val ok = r.resultCode == Activity.RESULT_OK
            val trash = pendingTrash
            val move = pendingMove
            val undo = pendingUndo
            pendingTrash = null
            pendingMove = null
            pendingUndo = null
            if (trash != null) {
                js("onTrashed($ok, ${JSONArray(trash)})")
            } else if (move != null) {
                if (ok) io.execute { doMove(move) } else js("onMoved(false, 0)")
            } else if (undo != null) {
                if (ok) io.execute { doUndo(undo) } else js("onUndone(false, [])")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.parseColor("#F7F1EA")
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.parseColor("#F7F1EA")
        web = WebView(this)
        setContentView(web)

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/thumb/", WebViewAssetLoader.PathHandler { path -> thumb(path) })
            .build()

        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)
        }
        web.addJavascriptInterface(Bridge(), "Android")
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("window.goBack ? goBack() : false") { r ->
                    if (r != "true") finish()
                }
            }
        })
    }

    private fun js(code: String) = runOnUiThread { web.evaluateJavascript(code, null) }

    private fun perms(): Array<String> =
        if (Build.VERSION.SDK_INT >= 33)
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)

    private fun hasPerm(): Boolean =
        ContextCompat.checkSelfPermission(this, perms()[0]) == PackageManager.PERMISSION_GRANTED

    private fun uriOf(id: Long): Uri = ContentUris.withAppendedId(
        if (id in videos) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        else MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id
    )

    private fun soft(b: Bitmap): Bitmap =
        if (b.config == Bitmap.Config.HARDWARE) b.copy(Bitmap.Config.ARGB_8888, false) else b

    // ---------- thumbnails ----------
    private fun thumb(path: String): WebResourceResponse? = try {
        val parts = path.substringBefore('?').split('-')
        val id = parts[0].toLong()
        val size = if (parts.size > 1) parts[1].toInt() else 256
        val bmp = contentResolver.loadThumbnail(uriOf(id), Size(size, size), null)
        val out = ByteArrayOutputStream()
        soft(bmp).compress(Bitmap.CompressFormat.JPEG, 82, out)
        WebResourceResponse("image/jpeg", null, ByteArrayInputStream(out.toByteArray())).apply {
            responseHeaders = mapOf("Cache-Control" to "max-age=86400")
        }
    } catch (e: Exception) {
        null
    }

    // ---------- scan ----------
    private fun scan(): String {
        val arr = JSONArray()
        videos.clear()
        for (vid in listOf(false, true)) {
            val col = if (vid) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val proj = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_TAKEN,
                MediaStore.MediaColumns.DATE_ADDED,
                MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.WIDTH,
                MediaStore.MediaColumns.HEIGHT,
                MediaStore.MediaColumns.DURATION,
                MediaStore.MediaColumns.IS_FAVORITE
            )
            try {
                contentResolver.query(col, proj, null, null, "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        if (vid) videos.add(id)
                        val taken = c.getLong(3)
                        val added = c.getLong(4) * 1000
                        arr.put(
                            JSONObject()
                                .put("id", id)
                                .put("v", if (vid) 1 else 0)
                                .put("n", c.getString(1) ?: "")
                                .put("s", c.getLong(2))
                                .put("d", if (taken > 0) taken else added)
                                .put("b", c.getString(5) ?: "")
                                .put("p", c.getString(6) ?: "")
                                .put("w", c.getInt(7))
                                .put("h", c.getInt(8))
                                .put("du", if (c.isNull(9)) 0 else c.getLong(9))
                                .put("f", if (c.isNull(10)) 0 else c.getInt(10))
                        )
                    }
                }
            } catch (e: Exception) { }
        }
        return arr.toString()
    }

    // ---------- analysis (on the phone only) ----------
    private fun analyze(idsJson: String) {
        cancel.set(false)
        val ids = JSONArray(idsJson)
        val cacheFile = File(filesDir, "analysis.json")
        val cache = try { JSONObject(cacheFile.readText()) } catch (e: Exception) { JSONObject() }
        val labeler = ImageLabeling.getClient(
            ImageLabelerOptions.Builder().setConfidenceThreshold(0.6f).build()
        )
        val total = ids.length()
        var batch = JSONArray()
        var fresh = 0
        for (i in 0 until total) {
            if (cancel.get()) break
            val id = ids.getLong(i)
            val key = id.toString()
            var r = cache.optJSONObject(key)
            if (r == null || (!r.has("lu") && !r.has("err"))) {
                r = JSONObject().put("id", id)
                try {
                    val bmp = soft(contentResolver.loadThumbnail(uriOf(id), Size(256, 256), null))
                    val st = stats(bmp)
                    r.put("h", dhash(bmp)).put("bl", st[0]).put("lu", st[1]).put("sd", st[2])
                    val labels = Tasks.await(labeler.process(InputImage.fromBitmap(bmp, 0)))
                    r.put("l", JSONArray(labels.take(6).map { it.text }))
                } catch (e: Exception) {
                    r.put("err", 1)
                }
                cache.put(key, r)
                fresh++
                if (fresh % 200 == 0) try { cacheFile.writeText(cache.toString()) } catch (e: Exception) { }
            }
            batch.put(r)
            if (batch.length() >= 40 || i == total - 1) {
                val b = batch
                batch = JSONArray()
                js("onAnalyzed($b, ${i + 1}, $total)")
            }
        }
        try { cacheFile.writeText(cache.toString()) } catch (e: Exception) { }
        labeler.close()
        js("onAnalyzeDone()")
    }

    private fun lum(p: Int) = (Color.red(p) * 299 + Color.green(p) * 587 + Color.blue(p) * 114) / 1000

    private fun dhash(src: Bitmap): String {
        val b = Bitmap.createScaledBitmap(src, 9, 8, true)
        var h = 0L
        var bit = 0
        for (y in 0 until 8) for (x in 0 until 8) {
            if (lum(b.getPixel(x, y)) > lum(b.getPixel(x + 1, y))) h = h or (1L shl bit)
            bit++
        }
        return java.lang.Long.toHexString(h).padStart(16, '0')
    }

    // [sharpness (Laplacian variance), mean luminance 0-255, luminance spread]
    private fun stats(src: Bitmap): IntArray {
        val w = 128
        val h = (src.height * 128 / src.width.coerceAtLeast(1)).coerceIn(32, 256)
        val b = Bitmap.createScaledBitmap(src, w, h, true)
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)
        val g = IntArray(w * h) { lum(px[it]) }
        var ls = 0.0
        var lq = 0.0
        for (v in g) { ls += v; lq += v.toDouble() * v }
        val lu = ls / g.size
        val sd = Math.sqrt((lq / g.size - lu * lu).coerceAtLeast(0.0))
        var sum = 0.0
        var sq = 0.0
        var n = 0
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            val l = 4 * g[i] - g[i - 1] - g[i + 1] - g[i - w] - g[i + w]
            sum += l
            sq += l.toDouble() * l
            n++
        }
        if (n == 0) return intArrayOf(0, lu.toInt(), sd.toInt())
        val mean = sum / n
        return intArrayOf((sq / n - mean * mean).toInt(), lu.toInt(), sd.toInt())
    }

    // ---------- move into albums (system asks the user first) ----------
    private fun requestMove(json: String) {
        val arr = JSONArray(json)
        val list = ArrayList<Pair<Long, String>>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            list.add(o.getLong("id") to o.getString("a"))
        }
        if (list.isEmpty()) { js("onMoved(true, 0)"); return }
        try {
            val pi = MediaStore.createWriteRequest(contentResolver, list.map { uriOf(it.first) })
            pendingMove = list
            runOnUiThread { senderLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build()) }
        } catch (e: Exception) {
            js("onMoved(false, 0)")
        }
    }

    // where each photo was before we moved it, so "בטל סידור" can put it back
    private fun movesFile() = File(filesDir, "moves.json")
    private fun loadMoves(): JSONObject = synchronized(movesLock) {
        try { JSONObject(movesFile().readText()) } catch (e: Exception) { JSONObject() }
    }
    private fun saveMoves(m: JSONObject) = synchronized(movesLock) {
        try { movesFile().writeText(m.toString()) } catch (e: Exception) { }
    }

    private fun currentPath(id: Long): String? = try {
        contentResolver.query(uriOf(id), arrayOf(MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    } catch (e: Exception) { null }

    private fun doMove(list: List<Pair<Long, String>>) {
        var ok = 0
        val moves = loadMoves()
        for ((id, album) in list) {
            val key = id.toString()
            val had = moves.has(key)
            if (!had) {
                val cur = currentPath(id)
                if (cur != null && !cur.contains("סדר לי/")) moves.put(key, cur)
            }
            try {
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/סדר לי/$album/")
                }
                if (contentResolver.update(uriOf(id), cv, null, null) > 0) ok++
                else if (!had) moves.remove(key)
            } catch (e: Exception) {
                if (!had) moves.remove(key)
            }
        }
        saveMoves(moves)
        js("onMoved(true, $ok)")
    }

    // ---------- undo: move photos back to where they were ----------
    private fun requestUndo(json: String) {
        val arr = JSONArray(json)
        val list = ArrayList<Pair<Long, String>>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            list.add(o.getLong("id") to o.getString("to"))
        }
        if (list.isEmpty()) { js("onUndone(true, [])"); return }
        try {
            val pi = MediaStore.createWriteRequest(contentResolver, list.map { uriOf(it.first) })
            pendingUndo = list
            runOnUiThread { senderLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build()) }
        } catch (e: Exception) {
            js("onUndone(false, [])")
        }
    }

    private fun setPath(id: Long, path: String): Boolean = try {
        val cv = ContentValues().apply { put(MediaStore.MediaColumns.RELATIVE_PATH, path) }
        contentResolver.update(uriOf(id), cv, null, null) > 0
    } catch (e: Exception) { false }

    private fun doUndo(list: List<Pair<Long, String>>) {
        val moves = loadMoves()
        val done = JSONArray()
        for ((id, to0) in list) {
            val to = if (to0.endsWith("/")) to0 else "$to0/"
            var dest = to
            var ok = setPath(id, to)
            if (!ok) {
                // some places (like WhatsApp's own folder) can't be written back to
                dest = "Pictures/" + to.trimEnd('/').substringAfterLast('/') + "/"
                ok = setPath(id, dest)
            }
            if (ok) {
                moves.remove(id.toString())
                done.put(JSONObject().put("id", id).put("p", dest))
            }
        }
        saveMoves(moves)
        js("onUndone(true, $done)")
    }

    // ---------- trash (system asks the user first, 30 days to restore) ----------
    private fun requestTrash(json: String) {
        val arr = JSONArray(json)
        val ids = (0 until arr.length()).map { arr.getLong(it) }
        if (ids.isEmpty()) return
        try {
            val pi = MediaStore.createTrashRequest(contentResolver, ids.map { uriOf(it) }, true)
            pendingTrash = ids
            runOnUiThread { senderLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build()) }
        } catch (e: Exception) {
            js("onTrashed(false, [])")
        }
    }

    inner class Bridge {
        @JavascriptInterface fun hasPermission(): Boolean = hasPerm()
        @JavascriptInterface fun requestPermission() { runOnUiThread { permLauncher.launch(perms()) } }
        @JavascriptInterface fun scan(): String = this@MainActivity.scan()
        @JavascriptInterface fun analyze(ids: String) { io.execute { this@MainActivity.analyze(ids) } }
        @JavascriptInterface fun stop() { cancel.set(true) }
        @JavascriptInterface fun move(json: String) { requestMove(json) }
        @JavascriptInterface fun trash(json: String) { requestTrash(json) }
        @JavascriptInterface fun moved(): String = loadMoves().toString()
        @JavascriptInterface fun undoMove(json: String) { requestUndo(json) }
        @JavascriptInterface fun haptic() {
            runOnUiThread { web.performHapticFeedback(HapticFeedbackConstants.CONFIRM) }
        }
    }
}
