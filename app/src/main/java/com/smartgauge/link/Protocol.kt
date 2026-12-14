package com.smartgauge.link

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/** Same packets as index.html (packPos / packInstr / packClear) and the firmware's handlePacket(). */
object Protocol {
    val ICON_TXT = arrayOf("Straight", "Turn left", "Turn right", "Bear left", "Bear right", "U-turn", "Arrive", "Roundabout")

    private fun buf(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)

    fun pos(lat: Double, lon: Double, kmh: Float?, hdg: Float?, acc: Float?): ByteArray {
        val b = buf(14)
        b.put(0x01)
        b.putInt(Math.round(lat * 1e6).toInt())
        b.putInt(Math.round(lon * 1e6).toInt())
        val sp = if (kmh == null || kmh.isNaN()) 0xFFFF else min(0xFFFE, Math.round(kmh * 10))
        val hd = if (hdg == null || hdg.isNaN()) 0xFFFF else Math.round((((hdg % 360f) + 360f) % 360f) * 10) % 3600
        b.putShort(sp.toShort())
        b.putShort(hd.toShort())
        b.put((if (acc == null || acc.isNaN()) 255 else min(254, Math.round(acc))).toByte())
        return b.array()
    }

    fun ascii(s: String, max: Int): String {
        val o = StringBuilder()
        for (ch in s) if (ch.code in 32..126) o.append(ch)
        return o.toString().trim().take(max)
    }

    fun instr(icon: Int, lat: Double, lon: Double, text: String): ByteArray {
        val t = ascii(text, 27)
        val b = buf(11 + t.length)
        b.put(0x04)
        b.put(icon.toByte())
        b.putInt(Math.round(lat * 1e6).toInt())
        b.putInt(Math.round(lon * 1e6).toInt())
        b.put(t.length.toByte())
        for (c in t) b.put(c.code.toByte())
        return b.array()
    }

    fun clear() = byteArrayOf(0x05)

    // route polyline: 0x02 ROUTE_START total(u16)   0x03 ROUTE_CHUNK idx(u16) count(u8) count x (lat,lon int32 1e-6 deg)
    fun routeStart(total: Int): ByteArray { val b = buf(3); b.put(0x02); b.putShort(total.toShort()); return b.array() }
    fun routeChunk(idx: Int, pts: List<DoubleArray>, from: Int, n: Int): ByteArray {
        val b = buf(4 + n * 8)
        b.put(0x03); b.putShort(idx.toShort()); b.put(n.toByte())
        for (k in 0 until n) {
            b.putInt(Math.round(pts[from + k][0] * 1e6).toInt())
            b.putInt(Math.round(pts[from + k][1] * 1e6).toInt())
        }
        return b.array()
    }

    // phone screen mirror (JPEG split in chunks)
    fun imgStart(size: Int): ByteArray { val b = buf(5); b.put(0x06); b.putInt(size); return b.array() }
    fun imgChunk(offset: Int, src: ByteArray, from: Int, len: Int): ByteArray {
        val b = buf(3 + len); b.put(0x07); b.putShort(offset.toShort()); b.put(src, from, len); return b.array()
    }
    fun imgEnd() = byteArrayOf(0x08)
}
