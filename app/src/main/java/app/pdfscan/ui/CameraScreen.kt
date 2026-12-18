package app.pdfscan.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.compose.foundation.Canvas
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.pdfscan.data.Filter
import app.pdfscan.imaging.Scanner
import kotlinx.coroutines.delay
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import app.pdfscan.data.Paper
import app.pdfscan.imaging.Images
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max

private fun rotateNorm(q: List<Float>, rot: Int): List<Offset> = List(4) { i ->
    val x = q[2 * i]
    val y = q[2 * i + 1]
    when (rot) {
        90 -> Offset(1 - y, x)
        180 -> Offset(1 - x, 1 - y)
        270 -> Offset(y, 1 - x)
        else -> Offset(x, y)
    }
}

@Composable
fun CameraScreen(vm: MainViewModel, initialDocId: String?) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    LaunchedEffect(Unit) { if (!granted) permLauncher.launch(Manifest.permission.CAMERA) }

    val docId = remember { initialDocId ?: vm.store.newId() }
    val doc by remember(docId) { vm.store.docFlow(docId) }.collectAsState(initial = vm.store.get(docId))
    val pending by vm.store.pending.collectAsState()
    val startCount = remember { vm.store.get(docId)?.pages?.size ?: 0 }
    var shots by remember { mutableStateOf(0) }

    val previewView = remember {
        PreviewView(ctx).apply {
            scaleType = PreviewView.ScaleType.FIT_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    var camera by remember { mutableStateOf<Camera?>(null) }
    var quad by remember { mutableStateOf<List<Offset>?>(null) }
    var frameAspect by remember { mutableFloatStateOf(3f / 4f) }
    var torch by remember { mutableStateOf(false) }
    var capturing by remember { mutableStateOf(false) }
    var flash by remember { mutableStateOf(false) }
    var filterMenu by remember { mutableStateOf(false) }
    var outputSettings by remember { mutableStateOf(false) }
    var review by remember { mutableStateOf<Review?>(null) }
    var preparing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val lastRun = remember { longArrayOf(0L) }
    val scratch = remember { arrayOf(ByteArray(0)) }

    // Above 300 dpi the camera's full resolution is used so fine print keeps its detail.
    val highRes = vm.dpi > 300
    val imageCapture = remember(highRes) {
        ImageCapture.Builder()
            // Full camera processing (no low-latency shortcut frame, which is noisier and
            // smeared) and the least JPEG loss: the photo is the source of the scan.
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setJpegQuality(100)
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        if (highRes) ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY
                        else ResolutionStrategy(
                            android.util.Size(4000, 3000),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                        )
                    ).build()
            ).build()
    }

    fun takePhoto() {
        if (capturing || preparing || review != null) return
        capturing = true
        flash = true
        val f = File(ctx.cacheDir, "cap_${System.nanoTime()}.jpg")
        imageCapture.takePicture(
            ImageCapture.OutputFileOptions.Builder(f).build(),
            ContextCompat.getMainExecutor(ctx),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    capturing = false
                    if (!vm.reviewShots) {
                        // Continuous mode: edges, size and orientation are found in the background.
                        shots++
                        vm.store.enqueuePage(docId, f, vm.defaultFilter, detect = true, paper = vm.defaultPaper)
                        return
                    }
                    preparing = true
                    scope.launch {
                        val r = withContext(Dispatchers.Default) {
                            Scanner.normalizeOriginal(f.path)
                            val c = Scanner.detectFile(f.path) ?: Scanner.FULL
                            val paper = if (vm.defaultPaper == Paper.AUTO) Scanner.classifyPaper(f.path, c) else vm.defaultPaper
                            val bm = Images.load(f, 2000)?.asImageBitmap()
                            bm?.let { Review(f, it, List(4) { i -> Offset(c[2 * i], c[2 * i + 1]) }, paper) }
                        }
                        preparing = false
                        if (r == null) vm.toast("อ่านภาพไม่สำเร็จ ลองถ่ายใหม่") else review = r
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    capturing = false
                    vm.toast("ถ่ายภาพไม่สำเร็จ: ${exception.message}")
                }
            })
    }


    DisposableEffect(granted, imageCapture) {
        if (!granted) return@DisposableEffect onDispose { }
        val future = ProcessCameraProvider.getInstance(ctx)
        future.addListener({
            val provider = future.get()
            val ratio = AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
            val preview = Preview.Builder()
                .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(ratio).build())
                .build()
            preview.setSurfaceProvider(previewView.surfaceProvider)
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(ratio)
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                android.util.Size(640, 480),
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                            )
                        ).build()
                ).build()
            analysis.setAnalyzer(analysisExecutor) { img ->
                try {
                    val now = SystemClock.uptimeMillis()
                    if (now - lastRun[0] >= 100 && Scanner.ready) {
                        lastRun[0] = now
                        val y = img.planes[0]
                        if (scratch[0].size < img.width * img.height) scratch[0] = ByteArray(img.width * img.height)
                        val gray = Scanner.grayFromY(y.buffer, img.width, img.height, y.rowStride, scratch[0])
                        val q = try {
                            Scanner.detect(gray)
                        } finally {
                            gray.release()
                        }
                        val rot = img.imageInfo.rotationDegrees
                        val pts = q?.let { rotateNorm(it, rot) }
                        val aspect = if (rot % 180 == 0) img.width.toFloat() / img.height else img.height.toFloat() / img.width
                        mainHandler.post {
                            frameAspect = aspect
                            quad = pts
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    img.close()
                }
            }
            try {
                provider.unbindAll()
                camera = provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageCapture, analysis)
            } catch (e: Exception) {
                vm.toast("เปิดกล้องไม่ได้: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(ctx))
        onDispose {
            try {
                future.get().unbindAll()
            } catch (_: Exception) {
            }
        }
    }
    DisposableEffect(Unit) { onDispose { analysisExecutor.shutdown() } }
    LaunchedEffect(torch, camera) { camera?.cameraControl?.enableTorch(torch) }
    LaunchedEffect(flash) {
        if (flash) {
            delay(110); flash = false
        }
    }

    fun finish() {
        if (initialDocId != null) {
            vm.pop()
        } else if (shots > 0 || doc != null) {
            vm.replaceTop(Screen.Editor(docId))
        } else {
            vm.pop()
        }
    }

    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(50)) { uris ->
        if (uris.isNotEmpty()) {
            shots += uris.size
            vm.importImages(docId, uris)
        }
    }

    val primary = MaterialTheme.colorScheme.primary
    val pageCount = (doc?.pages?.size ?: 0)
    val newPages = max(0, pageCount - startCount)
    val lastPage = doc?.pages?.lastOrNull()
    val lastThumb = rememberImage(lastPage?.let { vm.store.processed(docId, it) }, 200)

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        if (granted) {
            AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
            Canvas(
                Modifier
                    .fillMaxSize()
                    .pointerInputTapToFocus(previewView, camera)
            ) {
                val q = quad ?: return@Canvas
                val vw = size.width
                val vh = size.height
                val dw: Float
                val dh: Float
                if (vw / vh > frameAspect) {
                    dh = vh; dw = vh * frameAspect
                } else {
                    dw = vw; dh = vw / frameAspect
                }
                val ox = (vw - dw) / 2f
                val oy = (vh - dh) / 2f
                val pts = q.map { Offset(ox + it.x * dw, oy + it.y * dh) }
                val path = Path().apply {
                    moveTo(pts[0].x, pts[0].y)
                    for (i in 1 until 4) lineTo(pts[i].x, pts[i].y)
                    close()
                }
                drawPath(path, primary.copy(alpha = 0.22f))
                drawPath(path, primary, style = Stroke(width = 3.dp.toPx()))
                pts.forEach { drawCircle(Color.White, 5.dp.toPx(), it) }
            }
        } else {
            Column(
                Modifier
                    .align(Alignment.Center)
                    .padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("ต้องอนุญาตให้ใช้กล้องเพื่อสแกนเอกสาร", color = Color.White)
                Spacer(Modifier.height(12.dp))
                Button(onClick = { permLauncher.launch(Manifest.permission.CAMERA) }) { Text("อนุญาตกล้อง") }
            }
        }

        if (flash) Box(
            Modifier
                .fillMaxSize()
                .background(Color.White.copy(alpha = 0.6f))
        )

        // Top controls
        Row(
            Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { finish() }) { Icon(Icons.Filled.Close, "ปิด", tint = Color.White) }
            Spacer(Modifier.weight(1f))
            FilterChip(
                selected = true,
                onClick = {
                    val order = listOf(Paper.AUTO, Paper.A4, Paper.RECEIPT, Paper.FREE)
                    vm.choosePaper(order[(order.indexOf(vm.defaultPaper) + 1) % order.size])
                },
                label = { Text(if (vm.defaultPaper == Paper.AUTO) "ขนาด: อัตโนมัติ" else vm.defaultPaper.label) },
                colors = FilterChipDefaults.filterChipColors(
                    labelColor = Color.White, selectedContainerColor = primary, selectedLabelColor = Color.White
                )
            )
            Spacer(Modifier.width(6.dp))
            FilterChip(
                selected = vm.reviewShots,
                onClick = { vm.toggleReview(!vm.reviewShots) },
                label = { Text(if (vm.reviewShots) "ตรวจขอบ" else "ถ่ายรัว") },
                colors = FilterChipDefaults.filterChipColors(
                    labelColor = Color.White, selectedContainerColor = primary, selectedLabelColor = Color.White
                )
            )
            Spacer(Modifier.width(6.dp))
            Box {
                FilterChip(
                    selected = false,
                    onClick = { filterMenu = true },
                    label = { Text(vm.defaultFilter.label) },
                    colors = FilterChipDefaults.filterChipColors(labelColor = Color.White)
                )
                DropdownMenu(expanded = filterMenu, onDismissRequest = { filterMenu = false }) {
                    Filter.entries.forEach { f ->
                        DropdownMenuItem(text = { Text(f.label) }, onClick = { vm.chooseFilter(f); filterMenu = false })
                    }
                }
            }
            IconButton(onClick = { torch = !torch }) {
                Icon(if (torch) Icons.Filled.FlashOn else Icons.Filled.FlashOff, "ไฟฉาย", tint = Color.White)
            }
        }

        // Bottom controls
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.35f))
                .navigationBarsPadding()
                .padding(vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            val hint = when {
                preparing -> "กำลังหาขอบกระดาษ…"
                pending > 0 -> "กำลังประมวลผล $pending หน้า…"
                quad == null -> "เล็งกล้องให้เห็นกระดาษทั้งแผ่น แล้วกดถ่าย"
                else -> "พบขอบกระดาษแล้ว กดปุ่มถ่ายได้เลย"
            }
            Text(hint, color = Color.White, style = MaterialTheme.typography.bodyMedium)
            Text(
                "${vm.dpi} dpi · ${vm.pdfType.label}  ⚙",
                color = Color.White.copy(alpha = 0.8f),
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { outputSettings = true }
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            )
            Spacer(Modifier.height(6.dp))
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                // Thumbnail + gallery
                Row(Modifier.width(110.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box {
                        Box(
                            Modifier
                                .size(48.dp, 62.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color.DarkGray)
                                .clickable(enabled = pageCount > 0) { finish() },
                            contentAlignment = Alignment.Center
                        ) {
                            if (lastThumb != null) Image(lastThumb, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                            if (pending > 0) CircularProgressIndicator(Modifier.size(22.dp), color = Color.White, strokeWidth = 2.dp)
                        }
                        if (pageCount > 0) Badge(Modifier.align(Alignment.TopEnd)) { Text("$pageCount") }
                    }
                    IconButton(onClick = {
                        gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    }) { Icon(Icons.Outlined.PhotoLibrary, "เลือกรูปจากเครื่อง", tint = Color.White) }
                }
                // Shutter
                Box(
                    Modifier
                        .size(76.dp)
                        .border(4.dp, Color.White, CircleShape)
                        .padding(8.dp)
                        .clip(CircleShape)
                        .background(if (capturing) Color.Gray else Color.White)
                        .clickable(enabled = granted && !capturing && !preparing) { takePhoto() }
                )
                // Done
                Box(Modifier.width(110.dp), contentAlignment = Alignment.CenterEnd) {
                    Button(onClick = { finish() }, enabled = newPages > 0 || shots > 0 || initialDocId != null) {
                        Text("เสร็จ")
                    }
                }
            }
        }
        if (outputSettings) OutputSettingsDialog(vm) { outputSettings = false }
        review?.let { r ->
            ReviewOverlay(
                r,
                onPaper = { review = r.copy(paper = it) },
                onChange = { review = r.copy(corners = it) },
                onRetake = {
                    r.file.delete(); review = null
                },
                onUse = {
                    val c = r.corners.flatMap { listOf(it.x, it.y) }
                    vm.store.enqueuePage(
                        docId, r.file, vm.defaultFilter, detect = false,
                        corners = if (Scanner.isFull(c)) null else c, paper = r.paper
                    )
                    shots++
                    review = null
                },
            )
        }
    }
}

private fun Modifier.pointerInputTapToFocus(view: PreviewView, camera: Camera?): Modifier =
    this.then(Modifier.pointerInputCompat(camera) { pos ->
        val cam = camera ?: return@pointerInputCompat
        val point = view.meteringPointFactory.createPoint(pos.x, pos.y)
        cam.cameraControl.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
    })

private fun Modifier.pointerInputCompat(key: Any?, onTap: (Offset) -> Unit): Modifier =
    this.then(Modifier.pointerInput(key) { detectTapGestures(onTap = onTap) })

private data class Review(val file: File, val image: ImageBitmap, val corners: List<Offset>, val paper: Paper)

@Composable
private fun ReviewOverlay(
    r: Review,
    onPaper: (Paper) -> Unit,
    onChange: (List<Offset>) -> Unit,
    onRetake: () -> Unit,
    onUse: () -> Unit,
) {
    BackHandler { onRetake() }
    Column(
        Modifier
            .fillMaxSize()
            .background(Color(0xFF202124))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        val landscape = Scanner.isLandscape(r.corners.flatMap { listOf(it.x, it.y) }, r.image.width, r.image.height)
        Text(
            "ลากมุมหรือขอบให้ตรงกับกระดาษ",
            color = Color.White,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp)
        )
        Text(
            "ตรวจพบ: ${r.paper.label} · ${if (landscape) "แนวนอน" else "แนวตั้ง"}",
            color = Color.White.copy(alpha = 0.8f),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
        )
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 8.dp)
        ) {
            CropEditor(r.image, r.corners, onChange)
        }
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            listOf(Paper.A4, Paper.RECEIPT, Paper.FREE).forEach { p ->
                FilterChip(
                    selected = r.paper == p,
                    onClick = { onPaper(p) },
                    label = { Text(p.label) },
                    colors = FilterChipDefaults.filterChipColors(labelColor = Color.White)
                )
            }
            TextButton(onClick = { onChange(Scanner.FULL.chunked(2).map { Offset(it[0], it[1]) }) }) {
                Text("ทั้งภาพ")
            }
        }
        Row(
            Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OutlinedButton(onClick = onRetake, modifier = Modifier.weight(1f)) { Text("ถ่ายใหม่") }
            Button(onClick = onUse, modifier = Modifier.weight(1f)) { Text("ใช้ภาพนี้") }
        }
    }
}
