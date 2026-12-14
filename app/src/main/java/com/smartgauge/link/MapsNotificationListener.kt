package com.smartgauge.link

import android.app.Notification
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlin.math.roundToInt

/** Reads Google Maps' navigation notification (distance + street + maneuver text) and forwards it to the gauge. */
class MapsNotificationListener : NotificationListenerService() {
    companion object {
        private const val MAPS = "com.google.android.apps.maps"
        private val DIST = Regex("""(\d+(?:[.,]\d+)?)\s*(km(?![a-zA-Z])|mi(?![a-zA-Z])|ft(?![a-zA-Z])|m(?![a-zA-Z])|กม\.?|ม\.?)""", RegexOption.IGNORE_CASE)
    }
    private val main = Handler(Looper.getMainLooper())
    private var lastSig = ""
    private var lastRaw = ""
    private var lastSent = 0L
    private val clearTask = Runnable {
        GaugeService.instance?.sendClear()
        lastSig = ""
        Bus.nav = "Google Maps หยุดนำทาง"; Bus.poke()
    }

    private fun parseDist(s: String): Pair<Float, IntRange>? {
        val m = DIST.find(s) ?: return null
        var num = m.groupValues[1]
        num = if (Regex("""\d,\d{3}\b""").containsMatchIn(num)) num.replace(",", "") else num.replace(',', '.')
        val v = num.toFloatOrNull() ?: return null
        val metres = when (m.groupValues[2].lowercase().trimEnd('.')) {
            "km", "กม" -> v * 1000f
            "mi" -> v * 1609.34f
            "ft" -> v * 0.3048f
            else -> v
        }
        return Pair(metres, m.range)
    }

    private fun classify(t: String): Int = when {
        listOf("arrive", "destination", "ถึง", "ปลายทาง").any { t.contains(it) } -> 6
        listOf("u-turn", "u turn", "กลับรถ").any { t.contains(it) } -> 5
        listOf("roundabout", "traffic circle", "วงเวียน").any { t.contains(it) } -> 7
        listOf("slight left", "bear left", "keep left", "เฉียงซ้าย", "ชิดซ้าย").any { t.contains(it) } -> 3
        listOf("slight right", "bear right", "keep right", "เฉียงขวา", "ชิดขวา").any { t.contains(it) } -> 4
        listOf("left", "ซ้าย").any { t.contains(it) } -> 1
        listOf("right", "ขวา").any { t.contains(it) } -> 2
        else -> 0
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName != MAPS) return
        val n = sbn.notification ?: return
        val e = n.extras
        val title = e.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val text = e.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        val sub = e.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString() ?: ""
        val raw = "T=[$title] X=[$text] S=[$sub]"
        if (raw != lastRaw) { lastRaw = raw; Bus.log("Maps: $raw") }

        val ongoing = (n.flags and Notification.FLAG_ONGOING_EVENT) != 0
        val d = parseDist(title) ?: parseDist(text)
        if (!ongoing || d == null) return
        main.removeCallbacks(clearTask)

        val icon = classify("$title $text".lowercase())
        val rest = (title + " " + text).replace(DIST, " ")
        val street = Protocol.ascii(rest, 20)
        val label = Protocol.ICON_TXT[icon] + (if (street.isNotEmpty() && icon != 6) " $street" else "")

        val now = System.currentTimeMillis()
        val sig = "$icon|$label"
        if (sig != lastSig || now - lastSent > 3000) {
            lastSig = sig; lastSent = now
            GaugeService.instance?.sendInstr(icon, d.first, label)
        }
        Bus.nav = "${Protocol.ICON_TXT[icon]} ในอีก ${d.first.roundToInt()} ม."
        Bus.poke()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.packageName != MAPS) return
        if ((sbn.notification.flags and Notification.FLAG_ONGOING_EVENT) == 0) return
        // Maps sometimes removes+re-posts while updating: only clear if no new post arrives within 4 s
        main.removeCallbacks(clearTask)
        main.postDelayed(clearTask, 4000)
    }
}
