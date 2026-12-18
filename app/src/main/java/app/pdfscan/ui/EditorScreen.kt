package app.pdfscan.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AddAPhoto
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.FilterBAndW
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import app.pdfscan.data.Filter
import app.pdfscan.data.Page

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen(vm: MainViewModel, docId: String) {
    val doc by remember(docId) { vm.store.docFlow(docId) }.collectAsState(initial = vm.store.get(docId))
    val pending by vm.store.pending.collectAsState()
    val busy by vm.store.busy.collectAsState()
    val d = doc
    if (d == null) {
        LaunchedEffect(pending) { if (pending == 0) vm.pop() }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }

    var order by remember { mutableStateOf(d.pages) }
    var dragId by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableStateOf(Offset.Zero) }
    LaunchedEffect(d.pages) { if (dragId == null) order = d.pages }
    var renaming by remember { mutableStateOf(false) }
    var outputSettings by remember { mutableStateOf(false) }
    var filterMenu by remember { mutableStateOf(false) }
    val gridState = rememberLazyGridState()

    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(50)) { uris ->
        if (uris.isNotEmpty()) vm.importImages(docId, uris)
    }

    fun endDrag() {
        if (dragId != null) vm.reorder(docId, order.map { it.id })
        dragId = null
        dragOffset = Offset.Zero
    }

    if (outputSettings) OutputSettingsDialog(vm) { outputSettings = false }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = { vm.pop() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "กลับ") }
                },
                title = {
                    Text(
                        d.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clickable { renaming = true }
                    )
                },
                actions = {
                    IconButton(onClick = { outputSettings = true }) {
                        Icon(Icons.Outlined.Settings, contentDescription = "ความละเอียดและชนิด PDF")
                    }
                    IconButton(onClick = { renaming = true }) { Icon(Icons.Filled.Edit, "เปลี่ยนชื่อ") }
                    IconButton(onClick = { vm.share(docId) }, enabled = d.pages.isNotEmpty()) {
                        Icon(Icons.Filled.Share, "แชร์ PDF")
                    }
                }
            )
        },
        bottomBar = {
            BottomAppBar(
                actions = {
                    IconButton(onClick = { vm.push(Screen.Camera(docId)) }) { Icon(Icons.Filled.AddAPhoto, "สแกนเพิ่ม") }
                    IconButton(onClick = {
                        gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    }) { Icon(Icons.Outlined.AddPhotoAlternate, "เพิ่มรูปจากเครื่อง") }
                    Box {
                        IconButton(onClick = { filterMenu = true }, enabled = d.pages.isNotEmpty()) {
                            Icon(Icons.Outlined.FilterBAndW, "ฟิลเตอร์ทุกหน้า")
                        }
                        DropdownMenu(expanded = filterMenu, onDismissRequest = { filterMenu = false }) {
                            Text(
                                "ใช้ฟิลเตอร์กับทุกหน้า", style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                            Filter.entries.forEach { f ->
                                DropdownMenuItem(text = { Text(f.label) }, onClick = {
                                    filterMenu = false; vm.applyFilterAll(docId, f)
                                })
                            }
                        }
                    }
                },
                floatingActionButton = {
                    ExtendedFloatingActionButton(
                        onClick = { vm.saveToDevice(docId) },
                        icon = { Icon(Icons.Filled.Save, null) },
                        text = { Text("บันทึก PDF") },
                        elevation = FloatingActionButtonDefaults.bottomAppBarFabElevation(),
                    )
                }
            )
        }
    ) { pad ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(pad)
        ) {
            val info = buildString {
                append("${d.pages.size} หน้า")
                if (pending > 0) append(" · กำลังประมวลผล $pending หน้า")
                append(" · แตะเพื่อแก้ไข · กดค้างแล้วลากเพื่อจัดเรียง")
            }
            Text(
                info, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
            )
            LazyVerticalGrid(
                columns = GridCells.Adaptive(108.dp),
                state = gridState,
                userScrollEnabled = dragId == null,
                contentPadding = PaddingValues(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectDragGesturesAfterLongPress(
                            onDragStart = { pos ->
                                gridState.layoutInfo.visibleItemsInfo.firstOrNull {
                                    pos.x.toInt() in it.offset.x..(it.offset.x + it.size.width) &&
                                        pos.y.toInt() in it.offset.y..(it.offset.y + it.size.height)
                                }?.let {
                                    dragId = it.key as? String
                                    dragOffset = Offset.Zero
                                }
                            },
                            onDrag = { change, amount ->
                                val id = dragId ?: return@detectDragGesturesAfterLongPress
                                change.consume()
                                dragOffset += amount
                                val items = gridState.layoutInfo.visibleItemsInfo
                                val cur = items.firstOrNull { it.key == id } ?: return@detectDragGesturesAfterLongPress
                                val center = Offset(
                                    cur.offset.x + cur.size.width / 2f,
                                    cur.offset.y + cur.size.height / 2f
                                ) + dragOffset
                                val target = items.firstOrNull {
                                    it.key != id &&
                                        center.x >= it.offset.x && center.x <= it.offset.x + it.size.width &&
                                        center.y >= it.offset.y && center.y <= it.offset.y + it.size.height
                                }
                                if (target != null) {
                                    val from = order.indexOfFirst { it.id == id }
                                    val to = order.indexOfFirst { it.id == target.key }
                                    if (from >= 0 && to >= 0) {
                                        order = order.toMutableList().apply { add(to, removeAt(from)) }
                                        dragOffset += Offset(
                                            (cur.offset.x - target.offset.x).toFloat(),
                                            (cur.offset.y - target.offset.y).toFloat()
                                        )
                                    }
                                }
                                val end = gridState.layoutInfo.viewportEndOffset
                                if (change.position.y > end - 140) gridState.dispatchRawDelta(18f)
                                else if (change.position.y < 140) gridState.dispatchRawDelta(-18f)
                            },
                            onDragEnd = { endDrag() },
                            onDragCancel = { endDrag() },
                        )
                    }
            ) {
                itemsIndexed(order, key = { _, p -> p.id }) { index, p ->
                    val dragging = p.id == dragId
                    PageCell(
                        vm, docId, p, index, busy = p.id in busy,
                        modifier = if (dragging) {
                            Modifier
                                .zIndex(1f)
                                .graphicsLayer {
                                    translationX = dragOffset.x
                                    translationY = dragOffset.y
                                    scaleX = 1.06f
                                    scaleY = 1.06f
                                }
                        } else Modifier.animateItem(),
                        onClick = { vm.push(Screen.Viewer(docId, index)) }
                    )
                }
            }
        }
    }

    if (renaming) RenameDialog(d.title, { renaming = false }) { vm.rename(docId, it) }
}

@Composable
private fun PageCell(
    vm: MainViewModel,
    docId: String,
    p: Page,
    index: Int,
    busy: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val img = rememberImage(vm.store.processed(docId, p), 360)
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(0.72f)
                .shadow(3.dp, RoundedCornerShape(6.dp))
                .clip(RoundedCornerShape(6.dp))
                .background(Color.White)
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            if (img != null) Image(img, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            if (busy || img == null) CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
        }
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.secondaryContainer,
            modifier = Modifier.padding(top = 6.dp)
        ) {
            Text(
                "${index + 1}", style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp)
            )
        }
    }
}
