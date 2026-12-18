package app.pdfscan.data

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import app.pdfscan.imaging.Images
import app.pdfscan.imaging.PdfWriter
import app.pdfscan.imaging.Scanner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * Documents live in filesDir/docs/<id>/ :
 *   doc.json            page list + edit settings
 *   o_<page>.jpg        untouched original photo (source for lossless re-edits)
 *   p_<page>_<rev>.jpg  rendered page used for display and PDF
 */
class DocStore(private val ctx: Context) {
    private val root = File(ctx.filesDir, "docs").apply { mkdirs() }
    private val mutex = Mutex()

    /** Single worker thread: pages are processed strictly in capture order. */
    private val proc = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _docs = MutableStateFlow(loadAll())
    val docs: StateFlow<List<Doc>> = _docs.asStateFlow()

    /** Page ids currently being re-rendered. */
    val busy = MutableStateFlow<Set<String>>(emptySet())

    /** Number of captured pages waiting to be processed. */
    val pending = MutableStateFlow(0)

    fun newId(): String = UUID.randomUUID().toString()
    fun dir(id: String) = File(root, id)
    fun original(docId: String, pageId: String) = File(dir(docId), "o_$pageId.jpg")
    fun processed(docId: String, p: Page) = File(dir(docId), "p_${p.id}_${p.rev}.jpg")
    fun get(id: String): Doc? = _docs.value.find { it.id == id }
    fun docFlow(id: String): Flow<Doc?> = docs.map { l -> l.find { it.id == id } }.distinctUntilChanged()

    private fun loadAll(): List<Doc> =
        (root.listFiles() ?: emptyArray()).mapNotNull { d ->
            try {
                Doc.fromJson(JSONObject(File(d, "doc.json").readText()))
            } catch (_: Exception) {
                null
            }
        }.sortedByDescending { it.updated }

    private fun writeJson(d: Doc) {
        val dir = dir(d.id).apply { mkdirs() }
        val tmp = File(dir, "doc.json.tmp")
        tmp.writeText(d.toJson().toString())
        tmp.renameTo(File(dir, "doc.json"))
    }

    private suspend fun mutate(id: String, f: (Doc) -> Doc?): Doc? = mutex.withLock {
        val cur = _docs.value.find { it.id == id } ?: return@withLock null
        val nd = f(cur)?.copy(updated = System.currentTimeMillis()) ?: return@withLock cur
        writeJson(nd)
        _docs.value = (_docs.value.filter { it.id != id } + nd).sortedByDescending { it.updated }
        nd
    }

    private fun defaultTitle() =
        "สแกน " + SimpleDateFormat("yyyy-MM-dd HH.mm", Locale.US).format(Date())

    suspend fun ensureDoc(id: String, title: String? = null): Doc = mutex.withLock {
        _docs.value.find { it.id == id } ?: run {
            val now = System.currentTimeMillis()
            val d = Doc(id, title ?: defaultTitle(), now, now, emptyList())
            writeJson(d)
            _docs.value = listOf(d) + _docs.value
            d
        }
    }

    // ------------------------------------------------------------------ pages

    /** Queue a captured/imported image; it is processed in the background in order. */
    fun enqueuePage(
        docId: String, file: File, filter: Filter, detect: Boolean,
        corners: List<Float>? = null, paper: Paper = Paper.AUTO,
    ) {
        pending.update { it + 1 }
        scope.launch(proc) {
            try {
                addPage(docId, file, filter, detect, corners, paper)
            } catch (t: Throwable) {
                Log.e("DocStore", "addPage failed", t)
            } finally {
                pending.update { it - 1 }
            }
        }
    }

    private suspend fun addPage(
        docId: String, src: File, filter: Filter, detect: Boolean,
        preset: List<Float>? = null, paper: Paper = Paper.AUTO,
    ): Page =
        withContext(proc) {
            ensureDoc(docId)
            val id = newId()
            val o = original(docId, id)
            if (!src.renameTo(o)) {
                src.copyTo(o, overwrite = true); src.delete()
            }
            Scanner.normalizeOriginal(o.path)
            val corners = preset ?: if (detect) Scanner.detectFile(o.path) else null
            val resolved = if (paper == Paper.AUTO) Scanner.classifyPaper(o.path, corners) else paper
            var page = Page(id, corners, 0, filter, 0, resolved)
            // Scanned paper is turned upright automatically (landscape sheets, upside-down shots).
            val rotation = Scanner.render(o.path, page, processed(docId, page).path, autoRotate = corners != null)
            page = page.copy(rotation = rotation)
            mutate(docId) { it.copy(pages = it.pages + page) }
            page
        }

    /** Applies an edit to the latest version of a page and re-renders it from the original. */
    suspend fun updatePage(docId: String, pageId: String, t: (Page) -> Page) = withContext(proc) {
        val cur = get(docId)?.pages?.find { it.id == pageId } ?: return@withContext
        val np = t(cur).copy(id = cur.id, rev = cur.rev + 1)
        if (np.copy(rev = cur.rev) == cur) return@withContext
        busy.update { it + pageId }
        try {
            Scanner.render(original(docId, pageId).path, np, processed(docId, np).path)
            mutate(docId) { d -> d.copy(pages = d.pages.map { if (it.id == pageId) np else it }) }
            processed(docId, cur).delete()
        } finally {
            busy.update { it - pageId }
        }
    }

    suspend fun applyFilterAll(docId: String, f: Filter) {
        get(docId)?.pages?.forEach { p -> updatePage(docId, p.id) { it.copy(filter = f) } }
    }

    suspend fun deletePage(docId: String, pageId: String) {
        val d = mutate(docId) { d -> d.copy(pages = d.pages.filter { it.id != pageId }) } ?: return
        withContext(Dispatchers.IO) {
            dir(d.id).listFiles()?.filter { it.name.contains(pageId) }?.forEach { it.delete() }
        }
    }

    suspend fun reorder(docId: String, ids: List<String>) {
        mutate(docId) { d ->
            val byId = d.pages.associateBy { it.id }
            val ordered = ids.mapNotNull { byId[it] }
            d.copy(pages = ordered + d.pages.filter { it.id !in ids })
        }
    }

    suspend fun rename(docId: String, title: String) {
        mutate(docId) { it.copy(title = title.trim().ifEmpty { it.title }) }
    }

    suspend fun deleteDoc(docId: String) {
        mutex.withLock { _docs.value = _docs.value.filter { it.id != docId } }
        withContext(Dispatchers.IO) { dir(docId).deleteRecursively() }
    }

    suspend fun detectOriginal(docId: String, pageId: String): List<Float>? =
        withContext(Dispatchers.Default) { Scanner.detectFile(original(docId, pageId).path) }

    // ------------------------------------------------------------------ import

    suspend fun importImages(docId: String, uris: List<Uri>, filter: Filter, paper: Paper = Paper.AUTO) {
        ensureDoc(docId)
        for (u in uris) {
            val f = File(ctx.cacheDir, "g_${System.nanoTime()}.jpg")
            val ok = withContext(Dispatchers.IO) { Images.uriToJpeg(ctx, u, f) }
            if (ok) enqueuePage(docId, f, filter, detect = true, paper = paper)
        }
    }

    /**
     * Opens a PDF. If it was made by this app and its source images are still here,
     * the original document is reopened (fully editable). Otherwise pages are rendered to images.
     */
    suspend fun importPdf(uri: Uri): String = withContext(proc) {
        val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: error("เปิดไฟล์ไม่ได้")
        val m = Regex("pdfscan:([0-9a-f-]{36})").find(String(bytes, Charsets.ISO_8859_1))
        m?.groupValues?.get(1)?.let { id -> if (get(id) != null) return@withContext id }

        val name = queryName(uri)?.removeSuffix(".pdf")?.removeSuffix(".PDF")
        val id = newId()
        ensureDoc(id, name)
        val tmp = File(ctx.cacheDir, "import.pdf").apply { writeBytes(bytes) }
        val pfd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = PdfRenderer(pfd)
        try {
            for (i in 0 until renderer.pageCount) {
                val pg = renderer.openPage(i)
                try {
                    val s = 3000f / max(pg.width, pg.height)
                    val bm = Bitmap.createBitmap(
                        max(1, (pg.width * s).toInt()), max(1, (pg.height * s).toInt()), Bitmap.Config.ARGB_8888
                    )
                    bm.eraseColor(Color.WHITE)
                    pg.render(bm, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    val f = File(ctx.cacheDir, "imp_${System.nanoTime()}.jpg")
                    f.outputStream().use { bm.compress(Bitmap.CompressFormat.JPEG, 93, it) }
                    bm.recycle()
                    addPage(id, f, Filter.ORIGINAL, detect = false, paper = Paper.FREE)
                } finally {
                    pg.close()
                }
            }
        } finally {
            renderer.close(); pfd.close(); tmp.delete()
        }
        id
    }

    private fun queryName(uri: Uri): String? = try {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    } catch (_: Exception) {
        null
    }

    // ------------------------------------------------------------------ export

    private fun safeName(s: String) = s.replace(Regex("[\\\\/:*?\"<>|\\n\\r]"), "_").trim().ifEmpty { "scan" }

    private fun renderedDpi(f: File): Int? = try {
        val head = ByteArray(32)
        val n = f.inputStream().use { it.read(head) }
        PdfWriter.jpegDpi(head.copyOf(maxOf(n, 0)))
    } catch (_: Exception) {
        null
    }

    /** Builds the PDF in cache (used for sharing). Waits for queued pages first. */
    suspend fun buildPdf(docId: String): File = withContext(proc) {
        val d = get(docId) ?: error("ไม่พบเอกสาร")
        require(d.pages.isNotEmpty()) { "ยังไม่มีหน้าเอกสาร" }
        val dpi = OutputSettings.dpi
        val files = d.pages.map { p ->
            processed(docId, p).also {
                // Pages rendered at another resolution (setting changed since) are rendered again.
                if (!it.exists() || renderedDpi(it) != dpi) Scanner.render(original(docId, p.id).path, p, it.path, dpi = dpi)
            }
        }
        val dir = File(ctx.cacheDir, "share").apply { deleteRecursively(); mkdirs() }
        val out = File(dir, safeName(d.title) + ".pdf")
        PdfWriter.write(out, files, d.pages.map { it.paper }, d.title, "pdfscan:${d.id}", OutputSettings.pdfType)
        out
    }

    /** Saves the PDF to Downloads/PDFScan (overwrites the previous save of this document). */
    suspend fun saveToDevice(docId: String): String {
        val pdf = buildPdf(docId)
        val d = get(docId) ?: error("ไม่พบเอกสาร")
        val fileName = safeName(d.title) + ".pdf"
        return withContext(Dispatchers.IO) {
            if (Build.VERSION.SDK_INT >= 29) {
                val cr = ctx.contentResolver
                val oldUri = d.exportUri?.let(Uri::parse)
                val overwritten = oldUri != null && runCatching {
                    cr.openOutputStream(oldUri, "wt")!!.use { o -> pdf.inputStream().use { it.copyTo(o) } }
                    runCatching {
                        cr.update(oldUri, ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, fileName) }, null, null)
                    }
                    true
                }.getOrDefault(false)
                val uri: Uri = if (overwritten) oldUri!! else {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                        put(MediaStore.MediaColumns.MIME_TYPE, "application/pdf")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/PDFScan")
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    val nu = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("บันทึกไม่ได้")
                    cr.openOutputStream(nu)!!.use { o -> pdf.inputStream().use { it.copyTo(o) } }
                    cr.update(nu, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                    nu
                }
                val saved = uri.toString()
                mutate(docId) { it.copy(exportUri = saved) }
                "Download/PDFScan/$fileName"
            } else {
                val dir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS), "PDFScan").apply { mkdirs() }
                val f = File(dir, fileName)
                pdf.copyTo(f, overwrite = true)
                f.path
            }
        }
    }
}
