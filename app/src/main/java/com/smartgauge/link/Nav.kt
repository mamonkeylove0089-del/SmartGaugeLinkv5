package com.smartgauge.link

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min

/**
 * Route planning for the gauge (same idea as index.html): destination -> OSRM (OpenStreetMap roads) -> polyline.
 * Google Maps does not hand out its route to other apps, so the gauge draws the road-following OSRM route to the
 * same destination, and the turn type / distance still come from Google Maps' own notification.
 * All functions here block on the network: call them from a background thread.
 */
object Nav {
    class Dest(val lat: Double, val lon: Double, val label: String)
    class RouteRes(val pts: List<DoubleArray>, val meters: Double)   // pts = [lat, lon]

    const val MAXPTS = 450                                           // firmware keeps up to 600 points
    private const val UA = "SmartGaugeLink/1.0 (Android)"
    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

    fun distM(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Double {
        val k = cos(Math.toRadians(aLat))
        return hypot((bLon - aLon) * 111320.0 * k, (bLat - aLat) * 110540.0)
    }

    // ---------------------------------------------------------------- destination
    private val R_EXACT = Regex("""!3d(-?\d+\.\d+)!4d(-?\d+\.\d+)""")                                   // exact place in long Google URLs
    private val R_QUERY = Regex("""[?&](?:q|destination|query|ll|daddr)=(-?\d+\.\d+)(?:,|%2C)(-?\d+\.\d+)""")
    private val R_GEO = Regex("""geo:(-?\d+\.\d+),(-?\d+\.\d+)""")
    private val R_AT = Regex("""@(-?\d+\.\d+),(-?\d+\.\d+)""")                                          // map centre in the URL
    private val R_PLAIN = Regex("""^\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*$""")
    private val R_URL = Regex("""https?://\S+""")

    fun parseCoords(s: String, bodyMode: Boolean = false): DoubleArray? {
        val rules = if (bodyMode) listOf(R_EXACT, R_AT) else listOf(R_EXACT, R_QUERY, R_GEO, R_AT, R_PLAIN)
        for (r in rules) {
            val m = r.find(s) ?: continue
            val la = m.groupValues[1].toDoubleOrNull() ?: continue
            val lo = m.groupValues[2].toDoubleOrNull() ?: continue
            if (abs(la) <= 90 && abs(lo) <= 180) return doubleArrayOf(la, lo)
        }
        return null
    }

    private fun open(url: String, ua: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = 12000
        c.setRequestProperty("User-Agent", ua)
        c.setRequestProperty("Accept-Language", "th,en;q=0.8")
        return c
    }

    private fun httpGet(url: String): String {
        val c = open(url, UA)
        try {
            if (c.responseCode != 200) throw RuntimeException("HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect() }
    }

    /** Follow a (short) link by hand; returns the final URL and, if it has no coordinates yet, the start of the page. */
    private fun expand(url0: String): Pair<String, String> {
        var url = url0
        for (i in 0 until 8) {
            val c = open(url, BROWSER_UA)
            c.instanceFollowRedirects = false
            try {
                val code = c.responseCode
                if (code in 300..399) {
                    val loc = c.getHeaderField("Location") ?: return Pair(url, "")
                    url = if (loc.startsWith("http")) loc else URL(URL(url), loc).toString()
                    if (parseCoords(url) != null) return Pair(url, "")
                    continue
                }
                val body = try { c.inputStream.bufferedReader().use { it.readText() }.take(400_000) } catch (e: Exception) { "" }
                return Pair(url, body)
            } finally { c.disconnect() }
        }
        return Pair(url, "")
    }

    private fun placeFromUrl(u: String): String {
        val m = Regex("""/maps/place/([^/@?]+)""").find(u) ?: return ""
        return try { URLDecoder.decode(m.groupValues[1], "UTF-8").trim() } catch (e: Exception) { "" }
    }

    private fun label(name: String, c: DoubleArray) =
        if (name.isNotEmpty()) name.take(30) else String.format(java.util.Locale.US, "%.5f,%.5f", c[0], c[1])

    private fun search(q: String, nearLat: Double?, nearLon: Double?): Dest? {
        var u = "https://nominatim.openstreetmap.org/search?format=jsonv2&limit=1&accept-language=th&q=" + URLEncoder.encode(q, "UTF-8")
        if (nearLat != null && nearLon != null)
            u += "&viewbox=${nearLon - 0.7},${nearLat + 0.7},${nearLon + 0.7},${nearLat - 0.7}"
        val arr = JSONArray(httpGet(u))
        if (arr.length() == 0) return null
        val o = arr.getJSONObject(0)
        return Dest(o.getString("lat").toDouble(), o.getString("lon").toDouble(),
            o.optString("display_name", q).substringBefore(',').take(30))
    }

    /**
     * text = what the user typed / shared from Google Maps: "lat,lon", a long Google Maps URL, a short link
     * (maps.app.goo.gl/...), or just a place name. Shared text from Maps is usually "Place name\n<short link>".
     */
    fun resolve(text: String, nearLat: Double?, nearLon: Double?): Dest? {
        val url = R_URL.find(text)?.value?.trimEnd(')', '.', ',')
        val rest = text.replace(R_URL, " ")
        val firstLine = rest.lines().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: ""

        parseCoords(text)?.let { return Dest(it[0], it[1], label(firstLine, it)) }
        for (ln in text.lines()) parseCoords(ln)?.let { return Dest(it[0], it[1], label(firstLine, it)) }

        var nameFromUrl = ""
        if (url != null) {
            val ex = try { expand(url) } catch (e: Exception) { null }
            if (ex != null) {
                nameFromUrl = placeFromUrl(ex.first)
                parseCoords(ex.first)?.let { return Dest(it[0], it[1], label(firstLine.ifEmpty { nameFromUrl }, it)) }
                parseCoords(ex.second, true)?.let { return Dest(it[0], it[1], label(firstLine.ifEmpty { nameFromUrl }, it)) }
            }
        }
        val q = if (firstLine.isNotEmpty()) firstLine else nameFromUrl
        if (q.isEmpty()) return null
        return search(q, nearLat, nearLon)
    }

    // ---------------------------------------------------------------- routing
    fun osrm(fLat: Double, fLon: Double, tLat: Double, tLon: Double): RouteRes? {
        val u = "https://router.project-osrm.org/route/v1/driving/$fLon,$fLat;$tLon,$tLat?overview=full&geometries=geojson"
        val j = JSONObject(httpGet(u))
        if (j.optString("code") != "Ok") return null
        val rt = j.getJSONArray("routes").getJSONObject(0)
        val co = rt.getJSONObject("geometry").getJSONArray("coordinates")
        val pts = ArrayList<DoubleArray>(co.length())
        for (i in 0 until co.length()) {
            val c = co.getJSONArray(i)
            pts.add(doubleArrayOf(c.getDouble(1), c.getDouble(0)))
        }
        if (pts.size < 2) return null
        return RouteRes(pts, rt.optDouble("distance", 0.0))
    }

    /** Douglas-Peucker; tolerance grows until at most maxN points remain (curves stay, straight bits are thinned). */
    fun simplify(pts: List<DoubleArray>, maxN: Int): List<DoubleArray> {
        if (pts.size <= maxN) return pts
        val k = cos(Math.toRadians(pts[0][0]))
        val xs = DoubleArray(pts.size) { pts[it][1] * 111320.0 * k }
        val ys = DoubleArray(pts.size) { pts[it][0] * 110540.0 }
        var tol = 2.0
        for (round in 0 until 20) {
            val keep = BooleanArray(pts.size)
            keep[0] = true; keep[pts.size - 1] = true
            val stack = ArrayList<IntArray>()
            stack.add(intArrayOf(0, pts.size - 1))
            while (stack.isNotEmpty()) {
                val seg = stack.removeAt(stack.size - 1)
                val a = seg[0]; val b = seg[1]
                var maxD = 0.0; var idx = -1
                val dx = xs[b] - xs[a]; val dy = ys[b] - ys[a]; val l2 = dx * dx + dy * dy
                for (i in a + 1 until b) {
                    var t = if (l2 > 0) ((xs[i] - xs[a]) * dx + (ys[i] - ys[a]) * dy) / l2 else 0.0
                    t = t.coerceIn(0.0, 1.0)
                    val d = hypot(xs[i] - (xs[a] + t * dx), ys[i] - (ys[a] + t * dy))
                    if (d > maxD) { maxD = d; idx = i }
                }
                if (maxD > tol && idx > 0) { keep[idx] = true; stack.add(intArrayOf(a, idx)); stack.add(intArrayOf(idx, b)) }
            }
            val out = pts.filterIndexed { i, _ -> keep[i] }
            if (out.size <= maxN) return out
            tol *= 1.6
        }
        return listOf(pts.first(), pts.last())
    }

    /** Nearest point on the polyline: [segment index, position 0..1 in the segment, distance in metres]. */
    fun locate(route: List<DoubleArray>, lat: Double, lon: Double): DoubleArray {
        val k = cos(Math.toRadians(lat))
        var best = Double.MAX_VALUE; var bi = 0; var bt = 0.0
        for (i in 0 until route.size - 1) {
            val ax = (route[i][1] - lon) * 111320.0 * k; val ay = (route[i][0] - lat) * 110540.0
            val bx = (route[i + 1][1] - lon) * 111320.0 * k; val by = (route[i + 1][0] - lat) * 110540.0
            val dx = bx - ax; val dy = by - ay; val l2 = dx * dx + dy * dy
            val t = (if (l2 > 0) (-ax * dx - ay * dy) / l2 else 0.0).coerceIn(0.0, 1.0)
            val d = hypot(ax + t * dx, ay + t * dy)
            if (d < best) { best = d; bi = i; bt = t }
        }
        return doubleArrayOf(bi.toDouble(), bt, best)
    }

    /** The point [dist] metres ahead of the car ALONG the route (null if the car is not on the route). */
    fun pointAhead(route: List<DoubleArray>, lat: Double, lon: Double, dist: Double): DoubleArray? {
        if (route.size < 2) return null
        val loc = locate(route, lat, lon)
        if (loc[2] > 100.0) return null
        var i = loc[0].toInt()
        val t = loc[1]
        var curLat = route[i][0] + (route[i + 1][0] - route[i][0]) * t
        var curLon = route[i][1] + (route[i + 1][1] - route[i][1]) * t
        var segLen = distM(curLat, curLon, route[i + 1][0], route[i + 1][1])
        var rem = dist
        while (rem > segLen && i + 1 < route.size - 1) {
            rem -= segLen
            i++
            curLat = route[i][0]; curLon = route[i][1]
            segLen = distM(curLat, curLon, route[i + 1][0], route[i + 1][1])
        }
        val f = if (segLen > 0) min(1.0, rem / segLen) else 1.0
        return doubleArrayOf(curLat + (route[i + 1][0] - curLat) * f, curLon + (route[i + 1][1] - curLon) * f)
    }
}
