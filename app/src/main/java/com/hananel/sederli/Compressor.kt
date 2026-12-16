package com.hananel.sederli

import android.content.ContentUris
import android.content.ContentValues
import android.media.MediaMetadataRetriever
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * Makes heavy videos smaller, one after another, on the phone.
 * The original is NOT touched here: a smaller copy is added next to it,
 * and the app then asks (with the system dialog) to move the original to the trash.
 * Reports to the page: onCompressProgress(index, total, percent), onCompressed(results).
 */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class Compressor(private val a: MainActivity) {

    private val main = Handler(Looper.getMainLooper())
    private val bg = Executors.newSingleThreadExecutor()
    private var transformer: Transformer? = null
    @Volatile private var stopped = false
    private var queue: List<Long> = emptyList()
    private var idx = 0
    private var results = JSONArray()

    fun cancel() {
        stopped = true
        main.post { try { transformer?.cancel() } catch (e: Exception) { } ; finish() }
    }

    fun run(ids: List<Long>) {
        stopped = false
        queue = ids
        idx = 0
        results = JSONArray()
        next()
    }

    private fun finish() {
        val r = results
        results = JSONArray()
        queue = emptyList()
        a.js("onCompressed($r)")
    }

    private class Info(val size: Long, val dur: Long, val name: String, val path: String, val taken: Long)

    private fun info(id: Long): Info? = try {
        a.contentResolver.query(
            a.uriOf(id),
            arrayOf(
                MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DURATION, MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DATE_TAKEN
            ), null, null, null
        )?.use { c ->
            if (c.moveToFirst()) Info(c.getLong(0), c.getLong(1), c.getString(2) ?: "video.mp4", c.getString(3) ?: "", c.getLong(4)) else null
        }
    } catch (e: Exception) { null }

    private fun shortSide(id: Long): Int = try {
        val m = MediaMetadataRetriever()
        m.setDataSource(a, a.uriOf(id))
        val w = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toInt() ?: 1080
        val h = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toInt() ?: 1080
        m.release()
        minOf(w, h)
    } catch (e: Exception) { 1080 }

    private fun next() {
        if (stopped) return
        if (idx >= queue.size) { finish(); return }
        val id = queue[idx]
        val inf = info(id)
        if (inf == null || inf.dur <= 0) {
            results.put(JSONObject().put("id", id).put("err", 1)); idx++; next(); return
        }
        val short = shortSide(id)
        val target = when {
            short >= 1000 -> 6_000_000
            short >= 700 -> 3_500_000
            else -> 2_000_000
        }
        val srcRate = inf.size * 8000 / inf.dur
        if (srcRate < target * 1.4) {
            // already small – not worth it
            results.put(JSONObject().put("id", id).put("skip", 1).put("b", inf.size)); idx++; next(); return
        }
        val out = File(a.cacheDir, "c_$id.mp4")
        out.delete()
        val t = Transformer.Builder(a)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .setEncoderFactory(
                DefaultEncoderFactory.Builder(a)
                    .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(target).build())
                    .build()
            )
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    transformer = null
                    bg.execute { saveCopy(id, inf, out) }
                }

                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    transformer = null
                    out.delete()
                    results.put(JSONObject().put("id", id).put("err", 1))
                    idx++
                    main.post { next() }
                }
            })
            .build()
        transformer = t
        try {
            t.start(EditedMediaItem.Builder(MediaItem.fromUri(a.uriOf(id))).build(), out.absolutePath)
        } catch (e: Exception) {
            results.put(JSONObject().put("id", id).put("err", 1)); idx++; main.post { next() }; return
        }
        poll(t)
    }

    private fun poll(t: Transformer) {
        if (stopped || t !== transformer) return
        val ph = ProgressHolder()
        val st = try { t.getProgress(ph) } catch (e: Exception) { Transformer.PROGRESS_STATE_NOT_STARTED }
        if (st == Transformer.PROGRESS_STATE_AVAILABLE) a.js("onCompressProgress($idx, ${queue.size}, ${ph.progress})")
        main.postDelayed({ poll(t) }, 500)
    }

    // put the smaller copy into the gallery, in the same folder and with the same date
    private fun saveCopy(id: Long, inf: Info, out: File) {
        try {
            if (stopped) { out.delete(); return }
            val newSize = out.length()
            if (newSize <= 0 || newSize > inf.size * 0.85) {
                out.delete()
                results.put(JSONObject().put("id", id).put("skip", 1).put("b", inf.size))
            } else {
                val ok = inf.path.startsWith("DCIM/") || inf.path.startsWith("Movies/") || inf.path.startsWith("Pictures/")
                val base = inf.name.substringBeforeLast('.')
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, "$base-מכווץ.mp4")
                    put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, if (ok) inf.path else "Movies/סדר לי/")
                    if (inf.taken > 0) put(MediaStore.MediaColumns.DATE_TAKEN, inf.taken)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val col = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val uri = a.contentResolver.insert(col, cv) ?: throw Exception("insert")
                a.contentResolver.openOutputStream(uri)?.use { os -> out.inputStream().use { it.copyTo(os) } }
                a.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                val nid = ContentUris.parseId(uri)
                a.videos.add(nid)
                out.delete()
                results.put(JSONObject().put("id", id).put("nid", nid).put("b", inf.size).put("a", newSize))
            }
        } catch (e: Exception) {
            out.delete()
            results.put(JSONObject().put("id", id).put("err", 1))
        }
        idx++
        main.post { next() }
    }
}
