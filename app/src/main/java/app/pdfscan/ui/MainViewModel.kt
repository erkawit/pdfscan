package app.pdfscan.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.pdfscan.App
import app.pdfscan.data.Filter
import app.pdfscan.data.OutputSettings
import app.pdfscan.data.Page
import app.pdfscan.data.Paper
import app.pdfscan.data.PdfType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import java.io.File

sealed interface Screen {
    data object Home : Screen
    data class Camera(val docId: String?) : Screen
    data class Editor(val docId: String) : Screen
    data class Viewer(val docId: String, val index: Int) : Screen
    data class Crop(val docId: String, val pageId: String) : Screen
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    val store = (app as App).store
    private val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)

    val stack = mutableStateListOf<Screen>(Screen.Home)
    val toasts = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val shareFile = MutableSharedFlow<File>(extraBufferCapacity = 1)

    /** Message shown in a blocking progress overlay, or null. */
    var working by mutableStateOf<String?>(null)
        private set

    var defaultFilter by mutableStateOf(Filter.parse(prefs.getString("filter", Filter.COLOR.name)))
        private set
    var defaultPaper by mutableStateOf(Paper.parse(prefs.getString("paper2", Paper.AUTO.name)))
        private set

    /** Show the edge check after every shot (off = shoot sheet after sheet without stopping). */
    var reviewShots by mutableStateOf(prefs.getBoolean("review", true))
        private set

    /** Output resolution of pages (dots per inch of the real paper). */
    var dpi by mutableStateOf(OutputSettings.dpi)
        private set
    var pdfType by mutableStateOf(OutputSettings.pdfType)
        private set

    fun setOutput(newDpi: Int, type: PdfType) {
        OutputSettings.dpi = newDpi
        OutputSettings.pdfType = type
        dpi = OutputSettings.dpi
        pdfType = type
    }

    fun toggleReview(v: Boolean) {
        reviewShots = v; prefs.edit().putBoolean("review", v).apply()
    }

    fun chooseFilter(f: Filter) {
        defaultFilter = f; prefs.edit().putString("filter", f.name).apply()
    }

    fun choosePaper(p: Paper) {
        defaultPaper = p; prefs.edit().putString("paper2", p.name).apply()
    }

    fun push(s: Screen) {
        stack.add(s)
    }

    fun pop() {
        if (stack.size > 1) stack.removeAt(stack.lastIndex)
    }

    fun replaceTop(s: Screen) {
        stack[stack.lastIndex] = s
    }

    fun toast(msg: String) {
        toasts.tryEmit(msg)
    }

    private fun act(progress: String? = null, block: suspend () -> Unit) = viewModelScope.launch {
        if (progress != null) working = progress
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            toast("เกิดข้อผิดพลาด: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            if (progress != null) working = null
        }
    }

    fun openPdf(uri: Uri) = act("กำลังเปิด PDF…") {
        val id = store.importPdf(uri)
        while (stack.size > 1) stack.removeAt(stack.lastIndex)
        push(Screen.Editor(id))
    }

    fun share(docId: String) = act("กำลังสร้าง PDF…") { shareFile.emit(store.buildPdf(docId)) }

    fun saveToDevice(docId: String) = act("กำลังบันทึก PDF…") {
        val path = store.saveToDevice(docId)
        toast("บันทึกแล้ว: $path")
    }

    fun importImages(docId: String, uris: List<Uri>) = act { store.importImages(docId, uris, defaultFilter, defaultPaper) }
    fun updatePage(docId: String, pageId: String, t: (Page) -> Page) = act { store.updatePage(docId, pageId, t) }
    fun applyFilterAll(docId: String, f: Filter) = act {
        chooseFilter(f); store.applyFilterAll(docId, f)
    }

    fun deletePage(docId: String, pageId: String) = act { store.deletePage(docId, pageId) }
    fun reorder(docId: String, ids: List<String>) = act { store.reorder(docId, ids) }
    fun rename(docId: String, title: String) = act { store.rename(docId, title) }
    fun deleteDoc(docId: String) = act { store.deleteDoc(docId) }
}
