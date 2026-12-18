package app.pdfscan.imaging

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import app.pdfscan.data.Paper
import app.pdfscan.data.PdfType
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.UUID
import kotlin.math.roundToInt
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Minimal PDF writer that embeds page JPEGs directly (DCTDecode), so files stay small
 * and images are not re-compressed. Each page is exactly the size of its image (no margins).
 * Writes PDF/A-1b, PDF/A-2b (sRGB OutputIntent + XMP identification) or plain PDF 1.7.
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

    /** Short side of pages without a known size, in points (A4 width). */
    private const val SHORT_SIDE_PT = 595.28

    /** Pixels per inch stored in a JPEG's JFIF header, or null when none is set. */
    fun jpegDpi(b: ByteArray): Int? {
        if (b.size < 18 || !isJfif(b)) return null
        val units = b[13].toInt() and 0xFF
        val x = ((b[14].toInt() and 0xFF) shl 8) or (b[15].toInt() and 0xFF)
        return when (units) {
            1 -> x
            2 -> (x * 2.54).roundToInt()
            else -> null
        }.takeIf { it != null && it > 1 }
    }

    private fun isJfif(b: ByteArray) =
        b[2] == 0xFF.toByte() && b[3] == 0xE0.toByte() &&
            String(b, 6, 5, Charsets.ISO_8859_1) == "JFIF\u0000"

    /** Writes the resolution into a JPEG's JFIF header (adds the header if missing). */
    fun setJpegDpi(file: File, dpi: Int) {
        val b = file.readBytes()
        if (b.size < 4 || b[0] != 0xFF.toByte() || b[1] != 0xD8.toByte()) return
        val d = dpi.coerceIn(1, 65535)
        if (b.size >= 18 && isJfif(b)) {
            b[13] = 1
            b[14] = (d shr 8).toByte(); b[15] = d.toByte()
            b[16] = (d shr 8).toByte(); b[17] = d.toByte()
            file.writeBytes(b)
        } else {
            val app0 = byteArrayOf(
                0xFF.toByte(), 0xE0.toByte(), 0, 16, 'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(),
                'F'.code.toByte(), 0, 1, 2, 1, (d shr 8).toByte(), d.toByte(), (d shr 8).toByte(), d.toByte(), 0, 0
            )
            file.writeBytes(b.copyOfRange(0, 2) + app0 + b.copyOfRange(2, b.size))
        }
    }

    private fun xml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun xmp(type: PdfType, title: String, subject: String, xmpDate: String, docId: String): ByteArray {
        val pdfaid = when (type) {
            PdfType.PDFA_1B -> "\n   <pdfaid:part>1</pdfaid:part>\n   <pdfaid:conformance>B</pdfaid:conformance>"
            PdfType.PDFA_2B -> "\n   <pdfaid:part>2</pdfaid:part>\n   <pdfaid:conformance>B</pdfaid:conformance>"
            PdfType.PDF_17 -> ""
        }
        val s = """<?xpacket begin="${"\uFEFF"}" id="W5M0MpCehiHzreSzNTczkc9d"?>
<x:xmpmeta xmlns:x="adobe:ns:meta/">
 <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
  <rdf:Description rdf:about=""
    xmlns:dc="http://purl.org/dc/elements/1.1/"
    xmlns:xmp="http://ns.adobe.com/xap/1.0/"
    xmlns:pdf="http://ns.adobe.com/pdf/1.3/"
    xmlns:xmpMM="http://ns.adobe.com/xap/1.0/mm/"
    xmlns:pdfaid="http://www.aiim.org/pdfa/ns/id/">
   <dc:format>application/pdf</dc:format>
   <dc:title><rdf:Alt><rdf:li xml:lang="x-default">${xml(title)}</rdf:li></rdf:Alt></dc:title>
   <dc:description><rdf:Alt><rdf:li xml:lang="x-default">${xml(subject)}</rdf:li></rdf:Alt></dc:description>
   <xmp:CreatorTool>PDF Scan</xmp:CreatorTool>
   <xmp:CreateDate>$xmpDate</xmp:CreateDate>
   <xmp:ModifyDate>$xmpDate</xmp:ModifyDate>
   <xmp:MetadataDate>$xmpDate</xmp:MetadataDate>
   <pdf:Producer>PDF Scan</pdf:Producer>
   <pdf:Keywords>${xml(subject)}</pdf:Keywords>
   <xmpMM:DocumentID>uuid:$docId</xmpMM:DocumentID>$pdfaid
  </rdf:Description>
 </rdf:RDF>
</x:xmpmeta>
<?xpacket end="w"?>"""
        return s.toByteArray(Charsets.UTF_8)
    }

    /**
     * Writes the pages as a PDF of the given type. Each page's size comes from its image's pixel
     * count and the resolution stored in the JPEG (so the PDF reports exactly that DPI); images
     * without a stored resolution fall back to their paper size.
     */
    fun write(
        out: File, jpegs: List<File>, papers: List<Paper>, title: String, subject: String,
        type: PdfType = PdfType.PDFA_2B, now: Date = Date(),
    ) {
        val n = jpegs.size
        val pdfA = type.pdfA
        val firstPage = 6
        val total = firstPage - 1 + 3 * n
        val offsets = LongArray(total + 1)
        val safeSubject = subject.replace(Regex("[^\\x20-\\x7E]|[()\\\\]"), "")
        val tz = SimpleDateFormat("Z", Locale.US).format(now) // +0700
        val pdfDate = "D:" + SimpleDateFormat("yyyyMMddHHmmss", Locale.US).format(now) +
            tz.substring(0, 3) + "'" + tz.substring(3) + "'"
        val xmpDate = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(now) +
            tz.substring(0, 3) + ":" + tz.substring(3)
        val docId = UUID.nameUUIDFromBytes((subject + now.time).toByteArray()).toString()
        val fileId = MessageDigest.getInstance("MD5").digest((docId + title).toByteArray(Charsets.UTF_8))
            .joinToString("") { String.format(Locale.US, "%02X", it) }

        Counting(BufferedOutputStream(FileOutputStream(out), 1 shl 16)).use { os ->
            fun obj(id: Int) {
                offsets[id] = os.count
                os.w("$id 0 obj\n")
            }

            fun stream(id: Int, dict: String, data: ByteArray) {
                obj(id)
                os.w("<< $dict /Length ${data.size} >>\nstream\n")
                os.write(data)
                os.w("\nendstream\nendobj\n")
            }
            os.w(if (type == PdfType.PDFA_1B) "%PDF-1.4\n" else "%PDF-1.7\n")
            os.write(byteArrayOf(0x25, 0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), 0x0A))

            obj(1)
            val intents = if (pdfA) {
                " /OutputIntents [<< /Type /OutputIntent /S /GTS_PDFA1 /OutputConditionIdentifier (sRGB IEC61966-2.1) " +
                    "/RegistryName (http://www.color.org) /Info (sRGB IEC61966-2.1) /DestOutputProfile 5 0 R >>]"
            } else ""
            os.w("<< /Type /Catalog /Pages 2 0 R /Metadata 4 0 R$intents >>\nendobj\n")
            obj(2)
            os.w("<< /Type /Pages /Kids [" + (0 until n).joinToString(" ") { "${firstPage + 3 * it} 0 R" } + "] /Count $n >>\nendobj\n")
            obj(3)
            os.w(
                "<< /Title ${utf16Hex(title)} /Subject ($safeSubject) /Keywords ($safeSubject) /Creator (PDF Scan) " +
                    "/Producer (PDF Scan) /CreationDate ($pdfDate) /ModDate ($pdfDate) >>\nendobj\n"
            )
            stream(4, "/Type /Metadata /Subtype /XML", xmp(type, title, safeSubject, xmpDate, docId))
            if (pdfA) stream(5, "/N 3", SrgbIcc.bytes) else {
                obj(5); os.w("null\nendobj\n")
            }

            jpegs.forEachIndexed { i, f ->
                val bytes = f.readBytes()
                val info = jpegInfo(bytes)
                val pageId = firstPage + 3 * i
                val contentId = pageId + 1
                val imageId = pageId + 2
                val dpi = jpegDpi(bytes)
                val ratio = max(info.width, info.height).toDouble() / min(info.width, info.height)
                val std = papers.getOrNull(i)?.takeIf { it.ratio != null && abs(ratio - it.ratio) < 0.05 }
                val (pw, ph) = if (dpi != null) {
                    info.width * 72.0 / dpi to info.height * 72.0 / dpi
                } else if (std != null) {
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
                stream(contentId, "", content.toByteArray(Charsets.ISO_8859_1))
                val cs = when (info.components) {
                    1 -> "/DeviceGray"
                    4 -> "/DeviceCMYK"
                    else -> "/DeviceRGB"
                }
                stream(
                    imageId,
                    "/Type /XObject /Subtype /Image /Width ${info.width} /Height ${info.height} " +
                        "/ColorSpace $cs /BitsPerComponent 8 /Filter /DCTDecode",
                    bytes
                )
            }

            val xref = os.count
            val sb = StringBuilder("xref\n0 ${total + 1}\n0000000000 65535 f \n")
            for (id in 1..total) sb.append(String.format(Locale.US, "%010d 00000 n \n", offsets[id]))
            sb.append("trailer\n<< /Size ${total + 1} /Root 1 0 R /Info 3 0 R /ID [<$fileId> <$fileId>] >>\nstartxref\n$xref\n%%EOF\n")
            os.w(sb.toString())
        }
    }
}
