package app.pdfscan.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pdfscan.data.Doc
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(vm: MainViewModel) {
    val docs by vm.store.docs.collectAsStateWithLifecycle()
    val openPdf = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.openPdf(it) }
    }
    var renaming by remember { mutableStateOf<Doc?>(null) }
    var outputSettings by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<Doc?>(null) }

    if (outputSettings) OutputSettingsDialog(vm) { outputSettings = false }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("PDF Scan", fontWeight = FontWeight.SemiBold) },
                actions = {
                    IconButton(onClick = { outputSettings = true }) {
                        Icon(Icons.Outlined.Settings, contentDescription = "ความละเอียดและชนิด PDF")
                    }
                    IconButton(onClick = { openPdf.launch(arrayOf("application/pdf")) }) {
                        Icon(Icons.Outlined.FileOpen, contentDescription = "เปิด PDF เพื่อแก้ไข")
                    }
                }
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { vm.push(Screen.Camera(null)) },
                icon = { Icon(Icons.Filled.CameraAlt, null) },
                text = { Text("สแกน") },
            )
        }
    ) { pad ->
        if (docs.isEmpty()) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(pad)
                    .padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    Icons.Outlined.Description, null, Modifier.size(72.dp),
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(Modifier.height(16.dp))
                Text("ยังไม่มีเอกสาร", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Text(
                    "กด \"สแกน\" เพื่อเริ่มสแกนหลายหน้าต่อเนื่อง\nหรือกดไอคอนเปิดไฟล์ด้านบนเพื่อแก้ไข PDF เดิม",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                Modifier
                    .fillMaxSize()
                    .padding(pad),
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(docs, key = { it.id }) { d ->
                    DocRow(
                        vm, d,
                        onRename = { renaming = d },
                        onDelete = { deleting = d },
                    )
                }
            }
        }
    }

    renaming?.let { d -> RenameDialog(d.title, { renaming = null }) { vm.rename(d.id, it) } }
    deleting?.let { d ->
        ConfirmDialog("ลบเอกสาร?", "ลบ \"${d.title}\" และภาพต้นฉบับทั้งหมด", "ลบ", { deleting = null }) {
            vm.deleteDoc(d.id)
        }
    }
}

@Composable
private fun DocRow(vm: MainViewModel, d: Doc, onRename: () -> Unit, onDelete: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val first = d.pages.firstOrNull()
    val thumb = rememberImage(first?.let { vm.store.processed(d.id, it) }, 240)
    Card(onClick = { vm.push(Screen.Editor(d.id)) }, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(width = 56.dp, height = 74.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.White),
                contentAlignment = Alignment.Center
            ) {
                if (thumb != null) {
                    Image(thumb, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                } else {
                    Icon(Icons.Outlined.Description, null, tint = Color.Gray)
                }
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(d.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(4.dp))
                Text(
                    "${d.pages.size} หน้า · " + SimpleDateFormat("d MMM yyyy HH:mm", Locale("th")).format(Date(d.updated)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "เมนู") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("แก้ไข") }, onClick = { menu = false; vm.push(Screen.Editor(d.id)) })
                    DropdownMenuItem(text = { Text("แชร์ PDF") }, onClick = { menu = false; vm.share(d.id) })
                    DropdownMenuItem(text = { Text("บันทึก PDF ลงเครื่อง") }, onClick = { menu = false; vm.saveToDevice(d.id) })
                    DropdownMenuItem(text = { Text("เปลี่ยนชื่อ") }, onClick = { menu = false; onRename() })
                    DropdownMenuItem(text = { Text("ลบ") }, onClick = { menu = false; onDelete() })
                }
            }
        }
    }
}
