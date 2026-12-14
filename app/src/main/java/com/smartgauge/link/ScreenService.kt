package com.smartgauge.link

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import java.io.ByteArrayOutputStream

/**
 * Captures the phone screen (MediaProjection), cuts a 320x240 (full gauge screen) window out of it,
 * compresses it to JPEG and hands it to GaugeService, which streams it to the gauge's PHONE page.
 */
class ScreenService : Service() {
    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        @Volatile var instance: ScreenService? = null
        @Volatile var cropPos = 0.32f          // 0 = top of the screen ... 1 = bottom
        private const val OUT_W = 320
        private const val OUT_H = 240          // whole gauge screen (the gauge hides its tab bar in PHONE mode)
        private const val MIN_INTERVAL_MS = 700L
    }

    private var projection: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var last = 0L
    private var w = 0
    private var h = 0

    override fun onBind(i: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    private fun dataOf(i: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        else i.getParcelableExtra(EXTRA_DATA)

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        val data = if (i != null) dataOf(i) else null
        if (i == null || data == null) { stopSelf(); return START_NOT_STICKY }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("gauge", "SmartGauge Link", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "gauge")
            .setContentTitle("SmartGauge Link")
            .setContentText("กำลังส่งภาพหน้าจอไปเกจ")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else startForeground(2, n)
        begin(i.getIntExtra(EXTRA_CODE, 0), data)
        return START_NOT_STICKY
    }

    private fun begin(code: Int, data: Intent) {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val p = try { mpm.getMediaProjection(code, data) } catch (e: Exception) { null }
        if (p == null) { Bus.log("เริ่มจับภาพหน้าจอไม่ได้"); stopSelf(); return }
        projection = p
        val dm = resources.displayMetrics
        w = 540
        h = (540f * dm.heightPixels / dm.widthPixels).toInt()
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, Handler(Looper.getMainLooper()))
        val t = HandlerThread("mirror").also { it.start() }
        thread = t
        val hd = Handler(t.looper)
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader = r
        r.setOnImageAvailableListener({ rd -> onFrame(rd) }, hd)
        vd = p.createVirtualDisplay("gauge-mirror", w, h, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, hd)
        instance = this
        Bus.log("เริ่มส่งภาพหน้าจอไปเกจ (${w}x$h)")
        Bus.poke()
    }

    private fun compress(b: Bitmap, q: Int): ByteArray {
        val o = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.JPEG, q, o)
        return o.toByteArray()
    }

    private fun onFrame(r: ImageReader) {
        val img = try { r.acquireLatestImage() } catch (e: Exception) { null } ?: return
        try {
            val now = SystemClock.elapsedRealtime()
            val g = GaugeService.instance
            if (g == null || now - last < MIN_INTERVAL_MS || !g.canSendFrame()) return
            last = now
            val pl = img.planes[0]
            val rowPx = pl.rowStride / pl.pixelStride
            val full = Bitmap.createBitmap(rowPx, h, Bitmap.Config.ARGB_8888)
            full.copyPixelsFromBuffer(pl.buffer)
            val cropH = (w * OUT_H.toFloat() / OUT_W).toInt().coerceAtMost(h)
            val y0 = ((h - cropH) * cropPos.coerceIn(0f, 1f)).toInt()
            val crop = Bitmap.createBitmap(full, 0, y0, w, cropH)
            val scaled = Bitmap.createScaledBitmap(crop, OUT_W, OUT_H, true)
            var jpg = compress(scaled, 55)
            if (jpg.size > 25000) jpg = compress(scaled, 40)
            if (jpg.size > 25000) jpg = compress(scaled, 28)
            full.recycle(); crop.recycle(); scaled.recycle()
            if (jpg.size <= 25000) g.sendFrame(jpg)
        } catch (e: Exception) {
            Bus.log("จับภาพผิดพลาด: ${e.message}")
        } finally {
            img.close()
        }
    }

    override fun onDestroy() {
        instance = null
        try { vd?.release() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        thread?.quitSafely()
        Bus.log("หยุดส่งภาพหน้าจอแล้ว")
        Bus.poke()
        super.onDestroy()
    }
}
