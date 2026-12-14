package com.smartgauge.link

import android.os.Handler
import android.os.Looper
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/** Shared status + log, so the service / listener can talk to the screen. */
object Bus {
    @Volatile var ble = "ยังไม่เริ่ม"
    @Volatile var gps = "-"
    @Volatile var nav = "รอข้อความจาก Google Maps"
    @Volatile var route = "ไม่มี"
    @Volatile var listener: (() -> Unit)? = null

    private val logs = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val main = Handler(Looper.getMainLooper())

    fun log(m: String) {
        synchronized(logs) {
            logs.addFirst(fmt.format(Date()) + " " + m)
            while (logs.size > 80) logs.removeLast()
        }
        poke()
    }
    fun text(): String = synchronized(logs) { logs.joinToString("\n") }
    fun poke() { main.post { listener?.invoke() } }
}
