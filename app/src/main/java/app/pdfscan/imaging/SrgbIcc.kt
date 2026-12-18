package app.pdfscan.imaging

import java.io.ByteArrayOutputStream
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * A compact ICC v2.1 sRGB display profile (IEC 61966-2-1 primaries, D50-adapted, 1024-entry
 * tone curve). PDF/A needs it as the document's OutputIntent because pages use DeviceRGB.
 * Version 2 keeps it valid for PDF/A-1 as well as PDF/A-2.
 */
object SrgbIcc {
    val bytes: ByteArray by lazy { build() }

    private class Buf {
        val o = ByteArrayOutputStream()
        val size get() = o.size()
        fun u8(v: Int) = o.write(v and 0xFF)
        fun u16(v: Int) {
            u8(v shr 8); u8(v)
        }

        fun u32(v: Long) {
            u16((v shr 16).toInt()); u16(v.toInt())
        }

        fun sig(s: String) = s.forEach { u8(it.code) }
        fun s15(v: Double) = u32((v * 65536).roundToInt().toLong() and 0xFFFFFFFFL)
        fun xyz(x: Double, y: Double, z: Double) {
            s15(x); s15(y); s15(z)
        }

        fun zeros(n: Int) = repeat(n) { u8(0) }
        fun pad4() {
            while (size % 4 != 0) u8(0)
        }
    }

    private fun desc(text: String) = Buf().apply {
        sig("desc"); zeros(4)
        u32(text.length + 1L); sig(text); u8(0)
        u32(0); u32(0) // Unicode language code and count
        u16(0); u8(0); zeros(67) // ScriptCode code, count and fixed 67-byte field
    }.o.toByteArray()

    private fun text(text: String) = Buf().apply {
        sig("text"); zeros(4); sig(text); u8(0)
    }.o.toByteArray()

    private fun xyzTag(x: Double, y: Double, z: Double) = Buf().apply {
        sig("XYZ "); zeros(4); xyz(x, y, z)
    }.o.toByteArray()

    private fun curve(): ByteArray = Buf().apply {
        val n = 1024
        sig("curv"); zeros(4); u32(n.toLong())
        for (i in 0 until n) {
            val c = i / (n - 1.0)
            val lin = if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
            u16((lin * 65535).roundToInt())
        }
    }.o.toByteArray()

    private fun build(): ByteArray {
        val trc = curve()
        // Tag table entries; the three tone curves share one data block.
        val data = linkedMapOf(
            "desc" to desc("sRGB IEC61966-2.1"),
            "cprt" to text("No copyright, use freely"),
            "wtpt" to xyzTag(0.9642, 1.0, 0.8249),
            "rXYZ" to xyzTag(0.4361, 0.2225, 0.0139),
            "gXYZ" to xyzTag(0.3851, 0.7169, 0.0971),
            "bXYZ" to xyzTag(0.1431, 0.0606, 0.7141),
            "rTRC" to trc,
        )
        val tags = data.keys.toList() + listOf("gTRC", "bTRC")
        val tableSize = 4 + 12 * tags.size
        var off = 128 + tableSize
        val offsets = HashMap<String, Int>()
        for ((k, v) in data) {
            offsets[k] = off
            off += (v.size + 3) / 4 * 4
        }
        offsets["gTRC"] = offsets.getValue("rTRC")
        offsets["bTRC"] = offsets.getValue("rTRC")
        val total = off

        val b = Buf()
        // Header (128 bytes)
        b.u32(total.toLong())
        b.zeros(4) // preferred CMM
        b.u32(0x02100000) // version 2.1
        b.sig("mntr"); b.sig("RGB "); b.sig("XYZ ")
        listOf(2024, 1, 1, 0, 0, 0).forEach { b.u16(it) } // creation date
        b.sig("acsp")
        b.zeros(4) // platform
        b.u32(0) // flags
        b.zeros(4); b.zeros(4) // device manufacturer, model
        b.zeros(8) // device attributes
        b.u32(0) // rendering intent: perceptual
        b.xyz(0.9642, 1.0, 0.8249) // PCS illuminant D50
        b.zeros(4) // creator
        b.zeros(44) // reserved
        // Tag table
        b.u32(tags.size.toLong())
        for (t in tags) {
            val sizeOf = data[t]?.size ?: trc.size
            b.sig(t); b.u32(offsets.getValue(t).toLong()); b.u32(sizeOf.toLong())
        }
        for (v in data.values) {
            b.o.write(v); b.pad4()
        }
        check(b.size == total)
        return b.o.toByteArray()
    }
}
