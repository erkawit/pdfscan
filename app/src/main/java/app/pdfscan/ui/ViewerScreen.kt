package app.pdfscan.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Rotate90DegreesCcw
import androidx.compose.material.icons.filled.Rotate90DegreesCw
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Crop
import androidx.compose.material.icons.filled.Straighten
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import app.pdfscan.data.Filter
import app.pdfscan.data.Page
import app.pdfscan.data.Paper
import java.io.File

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ViewerScreen(vm: MainViewModel, docId: String, startIndex: Int) {
    val doc by remember(docId) { vm.store.docFlow(docId) }.collectAsState(initial = vm.store.get(docId))
    val busy by vm.store.busy.collectAsState()
    val d = doc
    if (d == null || d.pages.isEmpty()) {
        LaunchedEffect(Unit) { vm.pop() }
        return
    }
    val pages = d.pages
    val pager = rememberPagerState(initialPage = startIndex.coerceIn(0, pages.size - 1)) { pages.size }
    val current: Page = pages[pager.currentPage.coerceIn(0, pages.size - 1)]
    var confirmDelete by remember { mutableStateOf(false) }

    Scaffold(
        containerColor = Color(0xFF202124),
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = { vm.pop() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "กลับ") }
                },
                title = { Text("หน้า ${pager.currentPage + 1} / ${pages.size}") },
                actions = {
                    IconButton(onClick = { confirmDelete = true }) { Icon(Icons.Outlined.Delete, "ลบหน้านี้") }
                }
            )
        },
        bottomBar = {
            Surface(tonalElevation = 3.dp) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(vertical = 8.dp)
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Filter.entries.forEach { f ->
                            FilterChip(
                                selected = current.filter == f,
                                onClick = {
                                    vm.chooseFilter(f)
                                    vm.updatePage(docId, current.id) { it.copy(filter = f) }
                                },
                                label = { Text(f.label) }
                            )
                        }
                        TextButton(onClick = { vm.applyFilterAll(docId, current.filter) }) { Text("ใช้กับทุกหน้า") }
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        ToolButton("ครอป", { Icon(Icons.Filled.Crop, null) }) {
                            vm.push(Screen.Crop(docId, current.id))
                        }
                        ToolButton(current.paper.label, { Icon(Icons.Filled.AspectRatio, null) }) {
                            val np = when (current.paper) {
                                Paper.A4 -> Paper.RECEIPT
                                Paper.RECEIPT -> Paper.FREE
                                else -> Paper.A4
                            }
                            vm.updatePage(docId, current.id) { it.copy(paper = np) }
                        }
                        ToolButton(if (current.flatten) "ดัดเรียบ: เปิด" else "ดัดเรียบ: ปิด", { Icon(Icons.Filled.Straighten, null) }) {
                            vm.updatePage(docId, current.id) { it.copy(flatten = !it.flatten) }
                        }
                        ToolButton("หมุนซ้าย", { Icon(Icons.Filled.Rotate90DegreesCcw, null) }) {
                            vm.updatePage(docId, current.id) { it.copy(rotation = (it.rotation + 270) % 360) }
                        }
                        ToolButton("หมุนขวา", { Icon(Icons.Filled.Rotate90DegreesCw, null) }) {
                            vm.updatePage(docId, current.id) { it.copy(rotation = (it.rotation + 90) % 360) }
                        }
                    }
                }
            }
        }
    ) { pad ->
        HorizontalPager(
            state = pager,
            key = { pages.getOrNull(it)?.id ?: it },
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
        ) { i ->
            val p = pages.getOrNull(i) ?: return@HorizontalPager
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                ZoomableImage(vm.store.processed(docId, p))
                if (p.id in busy) CircularProgressIndicator()
            }
        }
    }

    if (confirmDelete) {
        ConfirmDialog("ลบหน้านี้?", "ลบหน้า ${pager.currentPage + 1} ออกจากเอกสาร", "ลบ", { confirmDelete = false }) {
            vm.deletePage(docId, current.id)
        }
    }
}

@Composable
private fun ToolButton(label: String, icon: @Composable () -> Unit, onClick: () -> Unit) {
    TextButton(onClick = onClick) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            icon()
            Text(label, style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun ZoomableImage(file: File) {
    val img = rememberImage(file, 2200)
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    if (img == null) {
        CircularProgressIndicator(); return
    }
    Image(
        img, null,
        contentScale = ContentScale.Fit,
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp)
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = {
                    if (scale > 1f) {
                        scale = 1f; offset = Offset.Zero
                    } else scale = 2.5f
                })
            }
            .then(
                if (scale > 1f) Modifier.pointerInput("zoom") {
                    detectTransformGestures { _, pan, zoom, _ ->
                        scale = (scale * zoom).coerceIn(1f, 6f)
                        offset = if (scale <= 1f) Offset.Zero else offset + pan
                    }
                } else Modifier
            )
            .graphicsLayer {
                scaleX = scale; scaleY = scale
                translationX = offset.x; translationY = offset.y
            }
            .background(Color.Transparent)
    )
}
