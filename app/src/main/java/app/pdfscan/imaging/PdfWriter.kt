package app.pdfscan.imaging

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import app.pdfscan.data.Paper
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Minimal PDF writer that embeds page JPEGs directly (DCTDecode), so files stay small
 * and images are not re-compressed. Each page is exactly the size of its image (no margins).
 */
object PdfWriter {
    class JpegInfo(val width: Int, val height: Int, val components: Int)

    fun jpegInfo(b: ByteArray): JpegInfo {
        fun u16(i: Int) = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
        var i = 2
        while (i + 9 < b.size) {
            if (b[i] != 0xFF.toByte()) {
                i++; continue
            }
            val marker = b[i + 1].toInt() and 0xFF
            if (marker == 0xFF) {
                i++; continue
            }
            if (marker in 0xD0..0xD9 || marker == 0x01) {
                i += 2; continue
            }
            val len = u16(i + 2)
            if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                return JpegInfo(width = u16(i + 7), height = u16(i + 5), components = b[i + 9].toInt() and 0xFF)
            }
            i += 2 + len
        }
        error("ไฟล์ JPEG ไม่ถูกต้อง")
    }

    private class Counting(private val out: OutputStream) : OutputStream() {
        var count = 0L
        override fun write(b: Int) {
            out.write(b); count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len); count += len
        }

        override fun flush() = out.flush()
        override fun close() = out.close()
        fun w(s: String) = write(s.toByteArray(Charsets.ISO_8859_1))
    }

    private fun num(v: Double) = String.format(Locale.US, "%.2f", v)

    private fun utf16Hex(s: String): String {
        val sb = StringBuilder("<FEFF")
        for (ch in s) sb.append(String.format(Locale.US, "%04X", ch.code))
        return sb.append('>').toString()
    }

    /** Short side of every page in points (A4 width). */
    private const val SHORT_SIDE_PT = 595.28

    fun write(out: File, jpegs: List<File>, papers: List<Paper>, title: String, subject: String) {
        val n = jpegs.size
        val total = 3 + 3 * n
        val offsets = LongArray(total + 1)
        Counting(BufferedOutputStream(FileOutputStream(out), 1 shl 16)).use { os ->
            fun obj(id: Int) {
                offsets[id] = os.count
                os.w("$id 0 obj\n")
            }
            os.w("%PDF-1.4\n")
            os.write(byteArrayOf(0x25, 0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), 0x0A))

            obj(1); os.w("<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")
            obj(2)
            os.w("<< /Type /Pages /Kids [" + (0 until n).joinToString(" ") { "${4 + 3 * it} 0 R" } + "] /Count $n >>\nendobj\n")
            obj(3)
            val safeSubject = subject.replace(Regex("[()\\\\]"), "")
            os.w("<< /Title ${utf16Hex(title)} /Subject ($safeSubject) /Keywords ($safeSubject) /Creator (PDF Scan) /Producer (PDF Scan) >>\nendobj\n")

            jpegs.forEachIndexed { i, f ->
                val bytes = f.readBytes()
                val info = jpegInfo(bytes)
                val pageId = 4 + 3 * i
                val contentId = pageId + 1
                val imageId = pageId + 2
                val ratio = max(info.width, info.height).toDouble() / min(info.width, info.height)
                val std = papers.getOrNull(i)?.takeIf { it.ratio != null && abs(ratio - it.ratio) < 0.05 }
                val (pw, ph) = if (std != null) {
                    // Real paper size; landscape sheets get a landscape page.
                    if (info.width <= info.height) std.shortPt to std.longPt else std.longPt to std.shortPt
                } else if (info.width <= info.height) {
                    SHORT_SIDE_PT to SHORT_SIDE_PT * info.height / info.width
                } else {
                    SHORT_SIDE_PT * info.width / info.height to SHORT_SIDE_PT
                }
                obj(pageId)
                os.w(
                    "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ${num(pw)} ${num(ph)}] " +
                        "/Resources << /XObject << /Im0 $imageId 0 R >> /ProcSet [/PDF /ImageB /ImageC] >> " +
                        "/Contents $contentId 0 R >>\nendobj\n"
                )
                val content = "q ${num(pw)} 0 0 ${num(ph)} 0 0 cm /Im0 Do Q"
                obj(contentId)
                os.w("<< /Length ${content.length} >>\nstream\n$content\nendstream\nendobj\n")
                val cs = when (info.components) {
                    1 -> "/DeviceGray"
                    4 -> "/DeviceCMYK"
                    else -> "/DeviceRGB"
                }
                obj(imageId)
                os.w(
                    "<< /Type /XObject /Subtype /Image /Width ${info.width} /Height ${info.height} " +
                        "/ColorSpace $cs /BitsPerComponent 8 /Filter /DCTDecode /Length ${bytes.size} >>\nstream\n"
                )
                os.write(bytes)
                os.w("\nendstream\nendobj\n")
            }

            val xref = os.count
            val sb = StringBuilder("xref\n0 ${total + 1}\n0000000000 65535 f \n")
            for (id in 1..total) sb.append(String.format(Locale.US, "%010d 00000 n \n", offsets[id]))
            sb.append("trailer\n<< /Size ${total + 1} /Root 1 0 R /Info 3 0 R >>\nstartxref\n$xref\n%%EOF\n")
            os.w(sb.toString())
        }
    }
}
