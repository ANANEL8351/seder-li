package com.hananel.sederli

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.Calendar
import java.util.concurrent.TimeUnit

/**
 * Once a month, on a Sunday morning (never Shabbat or a holiday), a quick look at the gallery.
 * If there is a lot to free, one gentle notification. It never deletes anything.
 */
class ScanWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {

    companion object {
        fun schedule(ctx: Context) {
            val req = PeriodicWorkRequestBuilder<ScanWorker>(3, TimeUnit.HOURS).build()
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("monthly", ExistingPeriodicWorkPolicy.KEEP, req)
        }

        // Israeli holidays (yom tov) by Hebrew date
        fun isHoliday(cal: Calendar): Boolean = try {
            val h = android.icu.util.HebrewCalendar()
            h.timeInMillis = cal.timeInMillis
            val m = h.get(android.icu.util.Calendar.MONTH)
            val d = h.get(android.icu.util.Calendar.DAY_OF_MONTH)
            (m == android.icu.util.HebrewCalendar.TISHREI && d in listOf(1, 2, 10, 15, 22)) ||
                (m == android.icu.util.HebrewCalendar.NISAN && d in listOf(15, 21)) ||
                (m == android.icu.util.HebrewCalendar.SIVAN && d == 6)
        } catch (e: Exception) { false }
    }

    override fun doWork(): Result {
        val p = applicationContext.getSharedPreferences("s", Context.MODE_PRIVATE)
        if (!p.getBoolean("remind", true)) return Result.success()
        if ((p.getString("code", "") ?: "").isEmpty()) return Result.success()
        val now = Calendar.getInstance()
        val hour = now.get(Calendar.HOUR_OF_DAY)
        if (now.get(Calendar.DAY_OF_WEEK) != Calendar.SUNDAY || hour < 9 || hour >= 13) return Result.success()
        if (isHoliday(now)) return Result.success()
        if (System.currentTimeMillis() - p.getLong("lastNote", 0) < 25L * 24 * 3600 * 1000) return Result.success()
        if (!NotificationManagerCompat.from(applicationContext).areNotificationsEnabled()) return Result.success()

        val bytes = quickCount()
        if (bytes < 300L * 1024 * 1024) return Result.success()
        notify(bytes)
        p.edit().putLong("lastNote", System.currentTimeMillis()).apply()
        return Result.success()
    }

    // old screenshots, old WhatsApp/Telegram/downloads, heavy videos – metadata only, very quick
    private fun quickCount(): Long {
        val cr = applicationContext.contentResolver
        val month = System.currentTimeMillis() / 1000 - 30L * 24 * 3600
        var total = 0L
        val path = MediaStore.MediaColumns.RELATIVE_PATH
        val sel = "${MediaStore.MediaColumns.DATE_ADDED} < ? AND (" +
            "$path LIKE '%Screenshot%' OR $path LIKE '%WhatsApp%' OR $path LIKE '%Telegram%' OR $path LIKE 'Download%')"
        for (col in listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)) {
            try {
                cr.query(col, arrayOf(MediaStore.MediaColumns.SIZE), sel, arrayOf(month.toString()), null)?.use { c ->
                    while (c.moveToNext()) total += c.getLong(0)
                }
            } catch (e: Exception) { }
        }
        try {
            cr.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.MediaColumns.SIZE),
                "${MediaStore.MediaColumns.SIZE} > ? AND $path NOT LIKE '%WhatsApp%'", arrayOf((80L * 1000 * 1000).toString()), null)?.use { c ->
                while (c.moveToNext()) total += c.getLong(0)
            }
        } catch (e: Exception) { }
        return total
    }

    private fun notify(bytes: Long) {
        val ctx = applicationContext
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("monthly", "תזכורת חודשית", NotificationManager.IMPORTANCE_DEFAULT))
        val size = if (bytes >= 1_000_000_000) String.format("%.1f ג'יגה", bytes / 1e9) else "${bytes / 1_000_000} מגה"
        val pi = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(ctx, "monthly")
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setContentTitle("סדר לי")
            .setContentText("מצאתי בערך $size שאפשר לפנות. שום דבר לא יימחק בלי אישור שלך.")
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        try { NotificationManagerCompat.from(ctx).notify(1, n) } catch (e: SecurityException) { }
    }
}
