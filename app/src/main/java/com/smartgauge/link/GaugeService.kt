package com.smartgauge.link

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import java.util.ArrayDeque
import java.util.UUID
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Foreground service: phone GPS -> BLE -> gauge, keeps running while Google Maps is on screen.
 * Also forwards turn instructions (MapsNotificationListener -> sendInstr).
 */
@SuppressLint("MissingPermission")
class GaugeService : Service() {
    companion object {
        val SVC: UUID = UUID.fromString("7a1c0001-5b8e-4f6a-9a53-3c6f2b1d0e01")
        val RXC: UUID = UUID.fromString("7a1c0002-5b8e-4f6a-9a53-3c6f2b1d0e01")
        @Volatile var instance: GaugeService? = null
        @Volatile var pendingDest: String? = null      // destination typed / shared before the service was running
        private const val CH = "gauge"
    }

    private val main = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private var rx: BluetoothGattCharacteristic? = null
    @Volatile private var connected = false
    private var stopped = false
    private val q = ArrayDeque<ByteArray>()
    private var busy = false
    private var busySince = 0L
    private var inflightEnd = false
    @Volatile private var frameBusy = false
    private var frameStart = 0L
    @Volatile private var mtuNow = 23
    private var lastLoc: Location? = null
    private var lastBearing = 0f
    private var lastInstrPkt: ByteArray? = null
    // route to the destination (OSRM road geometry), drawn on the gauge's MAP page
    @Volatile private var route: List<DoubleArray> = emptyList()
    @Volatile private var dest: Nav.Dest? = null
    @Volatile private var routing = false
    @Volatile private var needRoute = false
    @Volatile private var routeSetAt = 0L
    private var offCount = 0
    private var lastReroute = 0L
    private lateinit var lm: LocationManager

    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, f: Int, id: Int) = START_STICKY

    override fun onCreate() {
        super.onCreate()
        instance = this
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "SmartGauge Link", NotificationManager.IMPORTANCE_LOW))
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CH)
            .setContentTitle("SmartGauge Link")
            .setContentText("กำลังส่ง GPS ไปยังเกจ")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentIntent(pi).setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else startForeground(1, n)

        lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, locL, Looper.getMainLooper())
            Bus.gps = "รอสัญญาณ GPS..."
        } catch (e: Exception) { Bus.log("เปิด GPS ไม่ได้: ${e.message}"); Bus.gps = "ไม่มีสิทธิ์/GPS ปิด" }
        startScan()
        Bus.log("เริ่มบริการแล้ว")
        pendingDest?.let { pendingDest = null; setDestination(it) }
    }

    override fun onDestroy() {
        stopped = true
        instance = null
        try { lm.removeUpdates(locL) } catch (_: Exception) {}
        stopScan()
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null; rx = null; connected = false
        Bus.ble = "หยุดแล้ว"; Bus.gps = "-"
        Bus.log("หยุดบริการแล้ว")
        super.onDestroy()
    }

    // ---------------------------------------------------------------- GPS
    private val locL = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            lastLoc = l
            if (l.hasBearing() && l.hasSpeed() && l.speed > 1f) lastBearing = l.bearing
            val kmh = if (l.hasSpeed()) l.speed * 3.6f else null
            val hdg = if (l.hasBearing()) l.bearing else null
            val acc = if (l.hasAccuracy()) l.accuracy else null
            Bus.gps = "±${acc?.roundToInt() ?: "?"} ม.  ${kmh?.roundToInt() ?: "--"} km/h"
            enqueue(Protocol.pos(l.latitude, l.longitude, kmh, hdg, acc), true)
            if (dest != null && !routing) {
                if (needRoute) Thread { computeRoute() }.start()
                else if (route.size >= 2) checkReroute(l)
            }
            Bus.poke()
        }
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) { Bus.gps = "GPS ปิดอยู่" ; Bus.poke() }
        @Deprecated("old API") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
    }

    // ---------------------------------------------------------------- BLE
    private var scanning = false
    private val scanCb = object : ScanCallback() {
        override fun onScanResult(type: Int, r: ScanResult) {
            if (gatt != null) return
            stopScan()
            Bus.ble = "พบเกจ กำลังเชื่อมต่อ..."; Bus.poke()
            gatt = r.device.connectGatt(this@GaugeService, false, gattCb, BluetoothDevice.TRANSPORT_LE)
        }
        override fun onScanFailed(code: Int) {
            scanning = false
            Bus.log("สแกนล้มเหลว (code $code)")
            main.postDelayed({ startScan() }, 3000)
        }
    }

    private fun startScan() {
        if (stopped || scanning || gatt != null) return
        val ad = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (ad == null || !ad.isEnabled) {
            Bus.ble = "Bluetooth ปิดอยู่"; Bus.poke()
            main.postDelayed({ startScan() }, 3000); return
        }
        try {
            val f = ScanFilter.Builder().setServiceUuid(ParcelUuid(SVC)).build()
            val s = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
            ad.bluetoothLeScanner.startScan(listOf(f), s, scanCb)
            scanning = true
            Bus.ble = "กำลังค้นหาเกจ SmartGauge..."; Bus.poke()
        } catch (e: Exception) {
            Bus.log("สแกนไม่ได้: ${e.message}")
            main.postDelayed({ startScan() }, 3000)
        }
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        try {
            (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter.bluetoothLeScanner.stopScan(scanCb)
        } catch (_: Exception) {}
    }

    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Bus.ble = "เชื่อมต่อแล้ว กำลังตั้งค่า..."; Bus.poke()
                if (!g.requestMtu(185)) g.discoverServices()   // 185: INSTR packet is up to 38 bytes
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connected = false; rx = null; frameBusy = false
                synchronized(q) { q.clear(); busy = false }
                try { g.close() } catch (_: Exception) {}
                gatt = null
                Bus.ble = "หลุด - กำลังค้นหาใหม่..."; Bus.log("การเชื่อมต่อกับเกจหลุด (status $status)")
                if (!stopped) main.postDelayed({ startScan() }, 1500)
            }
        }
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            mtuNow = mtu
            Bus.log("MTU = $mtu")
            g.discoverServices()
        }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val c = g.getService(SVC)?.getCharacteristic(RXC)
            if (c == null) { Bus.log("ไม่พบ service ของเกจ"); g.disconnect(); return }
            rx = c; connected = true
            g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
            Bus.ble = "เชื่อมต่อกับ SmartGauge แล้ว"; Bus.log("เชื่อมต่อกับเกจสำเร็จ")
            if (route.size >= 2) pushRoute(route)           // gauge (re)connected: send the route again
            lastInstrPkt?.let { enqueue(it, false) }
            Bus.poke()
        }
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (inflightEnd) frameBusy = false
            synchronized(q) { busy = false }
            pump()
        }
    }

    /** isPos = true: position packet goes to the front and replaces an older queued position. */
    private fun enqueue(b: ByteArray, isPos: Boolean) {
        if (!connected) return
        synchronized(q) {
            if (isPos) {
                val f = q.peekFirst()
                if (f != null && f.isNotEmpty() && f[0] == 1.toByte()) q.pollFirst()
                q.addFirst(b)
            } else q.add(b)
        }
        pump()
    }

    @Suppress("DEPRECATION")
    private fun pump() {
        val g = gatt ?: return
        val c = rx ?: return
        var b: ByteArray? = null
        synchronized(q) {
            if (busy && SystemClock.elapsedRealtime() - busySince > 1500) busy = false   // lost callback
            if (busy) return
            b = q.pollFirst()
            if (b != null) { busy = true; busySince = SystemClock.elapsedRealtime() }
        }
        val data = b ?: return
        inflightEnd = data[0] == 0x08.toByte()
        val wt = if (data[0] == 0x07.toByte()) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                 else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        val ok = if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, data, wt) == BluetoothStatusCodes.SUCCESS
        } else {
            c.writeType = wt
            c.value = data
            g.writeCharacteristic(c)
        }
        if (!ok) synchronized(q) { busy = false }
    }

    // ---------------------------------------------------------------- screen mirror (ScreenService)
    fun canSendFrame(): Boolean {
        if (frameBusy && SystemClock.elapsedRealtime() - frameStart > 8000) frameBusy = false
        return connected && !frameBusy
    }

    fun sendFrame(jpg: ByteArray) {
        if (!canSendFrame()) return
        frameBusy = true
        frameStart = SystemClock.elapsedRealtime()
        enqueue(Protocol.imgStart(jpg.size), false)
        val cs = (mtuNow - 6).coerceIn(14, 170)
        var off = 0
        while (off < jpg.size) {
            val n = minOf(cs, jpg.size - off)
            enqueue(Protocol.imgChunk(off, jpg, off, n), false)
            off += n
        }
        enqueue(Protocol.imgEnd(), false)
    }

    // ---------------------------------------------------------------- route to the destination
    /** text = place name, "lat,lon", a Google Maps link, or text shared from Google Maps. */
    fun setDestination(text: String) {
        Bus.route = "กำลังหาปลายทาง..."; Bus.poke()
        Thread {
            try {
                val l = lastLoc
                val d = Nav.resolve(text, l?.latitude, l?.longitude)
                if (d == null) {
                    Bus.log("หาปลายทางไม่เจอ ลองพิมพ์ชื่อสถานที่ หรือวางลิงก์ยาวจาก Google Maps")
                    Bus.route = "หาปลายทางไม่เจอ"; Bus.poke()
                    return@Thread
                }
                dest = d
                Bus.log("ปลายทาง: ${d.label} (${d.lat}, ${d.lon})")
                computeRoute()
            } catch (e: Exception) {
                Bus.log("หาปลายทางไม่สำเร็จ: ${e.message}")
                Bus.route = "ผิดพลาด (ต่ออินเทอร์เน็ตอยู่ไหม?)"; Bus.poke()
            }
        }.start()
    }

    private fun computeRoute() {
        val d = dest ?: return
        val l = lastLoc
        if (l == null) { needRoute = true; Bus.route = "รอ GPS แล้วจะคำนวณเส้นทางให้"; Bus.poke(); return }
        if (routing) return
        routing = true
        try {
            val r = Nav.osrm(l.latitude, l.longitude, d.lat, d.lon)
            if (r == null) { Bus.log("หาเส้นทางไม่ได้"); Bus.route = "หาเส้นทางไม่ได้"; return }
            route = Nav.simplify(r.pts, Nav.MAXPTS)
            routeSetAt = SystemClock.elapsedRealtime()
            offCount = 0; needRoute = false
            Bus.route = "${d.label}  ${Math.round(r.meters / 100.0) / 10.0} กม. (${route.size} จุด)"
            Bus.log("เส้นทางไป ${d.label}: ${Math.round(r.meters / 100.0) / 10.0} กม., ${route.size} จุด")
            pushRoute(route)
        } catch (e: Exception) {
            Bus.log("คำนวณเส้นทางไม่สำเร็จ: ${e.message}")
            Bus.route = "ผิดพลาด (ต่ออินเทอร์เน็ตอยู่ไหม?)"
        } finally {
            routing = false
            Bus.poke()
        }
    }

    private fun pushRoute(pts: List<DoubleArray>) {
        enqueue(Protocol.routeStart(pts.size), false)
        val per = ((mtuNow - 3 - 4) / 8).coerceIn(1, 20)          // points per packet, fits the negotiated MTU
        var i = 0
        while (i < pts.size) {
            val n = minOf(per, pts.size - i)
            enqueue(Protocol.routeChunk(i, pts, i, n), false)
            i += n
        }
    }

    private fun checkReroute(l: Location) {
        val end = route.last()
        if (Nav.distM(l.latitude, l.longitude, end[0], end[1]) < 25) return      // arrived
        val off = Nav.locate(route, l.latitude, l.longitude)[2]
        offCount = if (off > 70) offCount + 1 else 0
        val now = SystemClock.elapsedRealtime()
        if (offCount >= 4 && now - lastReroute > 15000) {
            lastReroute = now; offCount = 0
            Bus.log("ออกนอกเส้นทาง (${off.roundToInt()} ม.) คำนวณเส้นทางใหม่")
            Thread { computeRoute() }.start()
        }
    }

    fun clearRoute() {
        route = emptyList(); dest = null; needRoute = false
        Bus.route = "ไม่มี"; Bus.poke()
        lastInstrPkt = null
        enqueue(Protocol.clear(), false)
    }

    // ---------------------------------------------------------------- called by MapsNotificationListener
    /**
     * Google Maps only gives us "200 m" as text. We place the turn point [distM] metres ahead of the car ALONG the
     * route drawn on the gauge (or, with no route, straight ahead along the heading). The gauge counts the distance
     * down by itself until the next notification update.
     */
    fun sendInstr(icon: Int, distM: Float, text: String) {
        val l = lastLoc ?: return
        val p = if (route.size >= 2) Nav.pointAhead(route, l.latitude, l.longitude, distM.toDouble()) else null
        val lat: Double
        val lon: Double
        if (p != null) {
            lat = p[0]; lon = p[1]
        } else {
            val br = Math.toRadians(lastBearing.toDouble())
            lat = l.latitude + distM * cos(br) / 111320.0
            lon = l.longitude + distM * sin(br) / (111320.0 * cos(Math.toRadians(l.latitude)))
        }
        val pkt = Protocol.instr(icon, lat, lon, text)
        lastInstrPkt = pkt
        enqueue(pkt, false)
    }

    /** Google Maps stopped navigating. */
    fun sendClear() {
        lastInstrPkt = null
        if (route.isNotEmpty() && SystemClock.elapsedRealtime() - routeSetAt < 20000) {
            // a new route was set a moment ago (old navigation ending): keep it, the gauge's CLEAR also wipes the route
            enqueue(Protocol.clear(), false)
            pushRoute(route)
            return
        }
        route = emptyList(); dest = null; needRoute = false
        Bus.route = "ไม่มี"; Bus.poke()
        enqueue(Protocol.clear(), false)
    }
}
