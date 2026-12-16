package com.hananel.sederli

import android.Manifest
import android.app.Activity
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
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
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : ComponentActivity() {

    private lateinit var web: WebView
    private val io = Executors.newSingleThreadExecutor()      // long analysis
    private val work = Executors.newSingleThreadExecutor()    // moves, undo, lists
    private val net = Executors.newSingleThreadExecutor()     // update check
    val videos: MutableSet<Long> = java.util.Collections.synchronizedSet(HashSet<Long>())
    private val cancel = AtomicBoolean(false)
    private val movesLock = Any()
    private lateinit var compressor: Compressor

    // the system approval that is waiting: kind + its data
    @Volatile private var pendingKind: String? = null
    @Volatile private var pendingData: Any? = null

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            js("onPermission(${hasPerm()})")
        }

    private val notifLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            js("onNotif($ok)")
        }

    private val senderLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
            val ok = r.resultCode == Activity.RESULT_OK
            val kind = pendingKind
            val data = pendingData
            pendingKind = null
            pendingData = null
            @Suppress("UNCHECKED_CAST")
            when (kind) {
                "trash" -> js("onTrashed($ok, ${JSONArray(data as List<Long>)})")
                "restore" -> js("onRestored($ok, ${JSONArray(data as List<Long>)})")
                "purge" -> js("onPurged($ok, ${JSONArray(data as List<Long>)})")
                "move" -> if (ok) work.execute { doMove(data as List<Pair<Long, String>>) } else js("onMoved(false, 0)")
                "undo" -> if (ok) work.execute { doUndo(data as List<Pair<Long, String>>) } else js("onUndone(false, [])")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.parseColor("#F7F1EA")
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.parseColor("#F7F1EA")
        compressor = Compressor(this)
        web = WebView(this)
        setContentView(web)

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/thumb/", WebViewAssetLoader.PathHandler { path -> thumb(path) })
            .build()

        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.textZoom = prefs().getInt("zoom", 100)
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
        ScanWorker.schedule(this)
    }

    fun js(code: String) = runOnUiThread { web.evaluateJavascript(code, null) }
    fun prefs() = getSharedPreferences("s", MODE_PRIVATE)

    private fun perms(): Array<String> =
        if (Build.VERSION.SDK_INT >= 33)
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)

    private fun hasPerm(): Boolean =
        ContextCompat.checkSelfPermission(this, perms()[0]) == PackageManager.PERMISSION_GRANTED

    fun uriOf(id: Long): Uri = ContentUris.withAppendedId(
        if (id in videos) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        else MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id
    )

    private fun soft(b: Bitmap): Bitmap =
        if (b.config == Bitmap.Config.HARDWARE) b.copy(Bitmap.Config.ARGB_8888, false) else b

    private fun launch(kind: String, data: Any, pi: android.app.PendingIntent) {
        pendingKind = kind
        pendingData = data
        runOnUiThread { senderLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build()) }
    }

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
            launch("move", list, MediaStore.createWriteRequest(contentResolver, list.map { uriOf(it.first) }))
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
            if (setPath(id, "Pictures/סדר לי/$album/")) ok++
            else if (!had) moves.remove(key)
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
            launch("undo", list, MediaStore.createWriteRequest(contentResolver, list.map { uriOf(it.first) }))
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

    // ---------- trash, restore, empty (system asks the user first) ----------
    private fun ids(json: String): List<Long> {
        val arr = JSONArray(json)
        return (0 until arr.length()).map { arr.getLong(it) }
    }

    private fun requestTrash(json: String, value: Boolean, kind: String, cb: String) {
        val list = ids(json)
        if (list.isEmpty()) return
        try {
            launch(kind, list, MediaStore.createTrashRequest(contentResolver, list.map { uriOf(it) }, value))
        } catch (e: Exception) {
            js("$cb(false, [])")
        }
    }

    private fun requestPurge(json: String) {
        val list = ids(json)
        if (list.isEmpty()) return
        try {
            launch("purge", list, MediaStore.createDeleteRequest(contentResolver, list.map { uriOf(it) }))
        } catch (e: Exception) {
            js("onPurged(false, [])")
        }
    }

    // everything that is in the phone's trash right now
    private fun trashed(): String {
        val arr = JSONArray()
        for (vid in listOf(false, true)) {
            val col = if (vid) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val args = Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_ONLY)
                putString(android.content.ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "${MediaStore.MediaColumns.DATE_EXPIRES} DESC")
            }
            val proj = arrayOf(
                MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_EXPIRES, MediaStore.MediaColumns.DURATION
            )
            try {
                contentResolver.query(col, proj, args, null)?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        if (vid) videos.add(id)
                        arr.put(JSONObject().put("id", id).put("v", if (vid) 1 else 0).put("n", c.getString(1) ?: "")
                            .put("s", c.getLong(2)).put("d", c.getLong(3)).put("x", c.getLong(4) * 1000)
                            .put("du", if (c.isNull(5)) 0 else c.getLong(5)))
                    }
                }
            } catch (e: Exception) { }
        }
        return arr.toString()
    }

    // ---------- updates ----------
    private fun checkUpdate() = net.execute {
        try {
            val c = URL("https://github.com/ANANEL8351/seder-li/releases/latest").openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 8000
            c.readTimeout = 8000
            val loc = c.getHeaderField("Location") ?: ""
            c.disconnect()
            val n = Regex("/tag/v(\\d+)").find(loc)?.groupValues?.get(1)?.toInt() ?: 0
            js("onUpdate($n)")
        } catch (e: Exception) {
            js("onUpdate(0)")
        }
    }

    // In-app update: download the new apk and hand it to the system installer as an update of
    // this same app (same signature), so everything stays. The phone shows one "Update" dialog.
    private var updReceiver: android.content.BroadcastReceiver? = null
    private fun selfUpdate() = net.execute {
        try {
            val pi = packageManager.packageInstaller
            val params = android.content.pm.PackageInstaller.SessionParams(android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setAppPackageName(packageName)
            val sid = pi.createSession(params)
            val session = pi.openSession(sid)
            val c = URL("https://github.com/ANANEL8351/seder-li/releases/latest/download/seder-li.apk").openConnection() as HttpURLConnection
            c.instanceFollowRedirects = true
            c.connectTimeout = 15000
            c.readTimeout = 30000
            val total = c.contentLengthLong
            c.inputStream.use { inp ->
                session.openWrite("seder-li.apk", 0, if (total > 0) total else -1).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var got = 0L; var last = -1
                    while (true) {
                        val n = inp.read(buf); if (n < 0) break
                        out.write(buf, 0, n); got += n
                        if (total > 0) { val p = (got * 100 / total).toInt(); if (p != last) { last = p; js("onUpdProgress($p)") } }
                    }
                    session.fsync(out)
                }
            }
            c.disconnect()
            runOnUiThread {
                val action = "$packageName.UPDATE_STATUS"
                updReceiver?.let { try { unregisterReceiver(it) } catch (e: Exception) { } }
                val rcv = object : android.content.BroadcastReceiver() {
                    override fun onReceive(ctx: android.content.Context, i: Intent) {
                        when (i.getIntExtra(android.content.pm.PackageInstaller.EXTRA_STATUS, -99)) {
                            android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                                @Suppress("DEPRECATION")
                                val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                                if (confirm != null) { confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(confirm) }
                                js("onUpdAsk()")
                            }
                            android.content.pm.PackageInstaller.STATUS_SUCCESS -> js("onUpdDone(true)")
                            else -> js("onUpdDone(false)")
                        }
                    }
                }
                updReceiver = rcv
                val f = android.content.IntentFilter(action)
                if (Build.VERSION.SDK_INT >= 33) registerReceiver(rcv, f, android.content.Context.RECEIVER_NOT_EXPORTED)
                else registerReceiver(rcv, f)
                val pend = android.app.PendingIntent.getBroadcast(this, sid,
                    Intent(action).setPackage(packageName),
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_MUTABLE)
                try { session.commit(pend.intentSender); session.close() }
                catch (e: Exception) { js("onUpdDone(false)") }
            }
        } catch (e: Exception) {
            js("onUpdDone(false)")
        }
    }

    @Suppress("DEPRECATION")
    private fun versionInfo(): String {
        val pi = packageManager.getPackageInfo(packageName, 0)
        return JSONObject().put("code", pi.versionCode).put("name", pi.versionName).toString()
    }

    inner class Bridge {
        @JavascriptInterface fun hasPermission(): Boolean = hasPerm()
        @JavascriptInterface fun requestPermission() { runOnUiThread { permLauncher.launch(perms()) } }
        @JavascriptInterface fun scan(): String = this@MainActivity.scan()
        @JavascriptInterface fun analyze(ids: String) { io.execute { this@MainActivity.analyze(ids) } }
        @JavascriptInterface fun stop() { cancel.set(true) }
        @JavascriptInterface fun move(json: String) { requestMove(json) }
        @JavascriptInterface fun moved(): String = loadMoves().toString()
        @JavascriptInterface fun undoMove(json: String) { requestUndo(json) }
        @JavascriptInterface fun trash(json: String) { requestTrash(json, true, "trash", "onTrashed") }
        @JavascriptInterface fun restore(json: String) { requestTrash(json, false, "restore", "onRestored") }
        @JavascriptInterface fun purge(json: String) { requestPurge(json) }
        @JavascriptInterface fun trashed(): String = this@MainActivity.trashed()
        @JavascriptInterface fun haptic() {
            runOnUiThread { web.performHapticFeedback(HapticFeedbackConstants.CONFIRM) }
        }
        // phone storage
        @JavascriptInterface fun storage(): String {
            val s = StatFs(Environment.getDataDirectory().path)
            return JSONObject().put("total", s.totalBytes).put("free", s.availableBytes).toString()
        }
        @JavascriptInterface fun share(text: String) {
            runOnUiThread {
                val i = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                startActivity(Intent.createChooser(i, null))
            }
        }
        // settings
        @JavascriptInterface fun setZoom(pct: Int) {
            prefs().edit().putInt("zoom", pct).apply()
            runOnUiThread { web.settings.textZoom = pct }
        }
        @JavascriptInterface fun remind(): Boolean = prefs().getBoolean("remind", true)
        @JavascriptInterface fun setRemind(on: Boolean) { prefs().edit().putBoolean("remind", on).apply() }
        @JavascriptInterface fun canNotify(): Boolean =
            Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        @JavascriptInterface fun askNotify() {
            if (Build.VERSION.SDK_INT >= 33) runOnUiThread { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
            else js("onNotif(true)")
        }
        // updates
        @JavascriptInterface fun version(): String = versionInfo()
        @JavascriptInterface fun checkUpdate() { this@MainActivity.checkUpdate() }
        @JavascriptInterface fun selfUpdate() { this@MainActivity.selfUpdate() }
        @JavascriptInterface fun openUrl(url: String) {
            runOnUiThread { try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Exception) { } }
        }
        // videos
        @JavascriptInterface fun compress(json: String) { runOnUiThread { compressor.run(ids(json)) } }
        @JavascriptInterface fun cancelCompress() { compressor.cancel() }
        @JavascriptInterface fun play(id: Long) {
            runOnUiThread {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uriOf(id), "video/*")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                } catch (e: Exception) { }
            }
        }
    }
}
