package app.pdfscan.data

import org.json.JSONArray
import org.json.JSONObject

enum class Filter(val label: String) {
    ORIGINAL("ต้นฉบับ"),
    COLOR("สี"),
    GRAY("เทา"),
    BW("ขาวดำ");

    companion object {
        fun parse(s: String?): Filter = entries.firstOrNull { it.name == s } ?: COLOR
    }
}

/**
 * Output paper size. A fixed size forces the cropped page to its exact proportions (keeping the
 * sheet's portrait/landscape orientation) and gives the PDF page its real size in points.
 * AUTO is only a capture setting: it is resolved to A4 / RECEIPT / FREE for each page.
 */
enum class Paper(val label: String, val ratio: Double?, val shortPt: Double, val longPt: Double) {
    AUTO("อัตโนมัติ", null, 0.0, 0.0),
    A4("A4", 1.41421356, 595.28, 841.89),
    RECEIPT("ใบเสร็จ 8×11\"", 11.0 / 8.0, 576.0, 792.0),
    FREE("ตามจริง", null, 0.0, 0.0);

    val fixed get() = ratio != null

    companion object {
        fun parse(s: String?): Paper = entries.firstOrNull { it.name == s } ?: FREE
    }
}

/**
 * One page. The original photo is never modified; every edit (crop corners, rotation, filter)
 * is stored here and the output image is re-rendered from the original, so edits are lossless.
 *
 * corners: 8 normalized floats (x,y for top-left, top-right, bottom-right, bottom-left),
 * or null for the whole image.
 */
data class Page(
    val id: String,
    val corners: List<Float>?,
    val rotation: Int = 0,
    val filter: Filter = Filter.COLOR,
    val rev: Int = 0,
    val paper: Paper = Paper.A4,
    /** Straighten curved/bent paper edges (not lying flat). */
    val flatten: Boolean = true,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        corners?.let { c -> put("corners", JSONArray().apply { c.forEach { put(it.toDouble()) } }) }
        put("rotation", rotation)
        put("filter", filter.name)
        put("rev", rev)
        put("paper", paper.name)
        put("flatten", flatten)
    }

    companion object {
        fun fromJson(o: JSONObject): Page {
            val c = o.optJSONArray("corners")?.let { a -> List(a.length()) { a.getDouble(it).toFloat() } }
            return Page(
                id = o.getString("id"),
                corners = c?.takeIf { it.size == 8 },
                rotation = o.optInt("rotation", 0),
                filter = Filter.parse(o.optString("filter")),
                rev = o.optInt("rev", 0),
                paper = Paper.parse(o.optString("paper")),
                flatten = o.optBoolean("flatten", true),
            )
        }
    }
}

data class Doc(
    val id: String,
    val title: String,
    val created: Long,
    val updated: Long,
    val pages: List<Page>,
    val exportUri: String? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("created", created)
        put("updated", updated)
        put("pages", JSONArray().apply { pages.forEach { put(it.toJson()) } })
        exportUri?.let { put("exportUri", it) }
    }

    companion object {
        fun fromJson(o: JSONObject): Doc {
            val arr = o.optJSONArray("pages") ?: JSONArray()
            return Doc(
                id = o.getString("id"),
                title = o.optString("title", "เอกสาร"),
                created = o.optLong("created"),
                updated = o.optLong("updated"),
                pages = List(arr.length()) { Page.fromJson(arr.getJSONObject(it)) },
                exportUri = o.optString("exportUri").takeIf { it.isNotEmpty() },
            )
        }
    }
}

/**
 * PDF flavour written on export. PDF/A (ISO 19005) is the archival standard that document
 * checkers ask for: it embeds an sRGB colour profile, XMP metadata and a file ID.
 */
enum class PdfType(val label: String, val detail: String) {
    PDFA_2B("PDF/A-2b", "มาตรฐาน ISO 19005-2 (แนะนำ) ใช้กับระบบราชการ/ยื่นเอกสารออนไลน์ส่วนใหญ่"),
    PDFA_1B("PDF/A-1b", "มาตรฐาน ISO 19005-1 สำหรับระบบเก่าที่รับเฉพาะ PDF/A-1"),
    PDF_17("PDF 1.7 ปกติ", "PDF ทั่วไป (ISO 32000-1) ไม่มีข้อมูลมาตรฐาน PDF/A");

    val pdfA get() = this != PDF_17

    companion object {
        fun parse(s: String?): PdfType = entries.firstOrNull { it.name == s } ?: PDFA_2B
    }
}

/** Output resolution of scanned pages, in dots per inch of the real paper size. */
object Dpi {
    val PRESETS = listOf(100, 150, 200, 300, 400, 600)
    const val DEFAULT = 300
    const val MIN = 72
    const val MAX = 1200
    fun clamp(v: Int) = v.coerceIn(MIN, MAX)
}
