package app.pdfscan.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CropFree
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.pdfscan.imaging.Scanner
import kotlinx.coroutines.launch
import kotlin.math.min
import kotlin.math.roundToInt

private fun List<Float>.toOffsets() = List(4) { Offset(this[2 * it], this[2 * it + 1]) }
private fun List<Offset>.toFloats() = flatMap { listOf(it.x, it.y) }
private fun clamp(o: Offset) = Offset(o.x.coerceIn(0f, 1f), o.y.coerceIn(0f, 1f))

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CropScreen(vm: MainViewModel, docId: String, pageId: String) {
    val page = remember { vm.store.get(docId)?.pages?.find { it.id == pageId } }
    if (page == null) {
        LaunchedEffect(Unit) { vm.pop() }
        return
    }
    val bmp = rememberImage(vm.store.original(docId, pageId), 2000)
    var corners by remember { mutableStateOf((page.corners ?: Scanner.FULL).toOffsets()) }
    var detecting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    Scaffold(
        containerColor = Color(0xFF202124),
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = { vm.pop() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "ยกเลิก") }
                },
                title = { Text("ปรับขอบกระดาษ") },
                actions = {
                    IconButton(onClick = {
                        val c = corners.toFloats()
                        vm.updatePage(docId, pageId) { it.copy(corners = if (Scanner.isFull(c)) null else c) }
                        vm.pop()
                    }) { Icon(Icons.Filled.Check, "บันทึก") }
                }
            )
        },
        bottomBar = {
            Surface(tonalElevation = 3.dp) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    TextButton(onClick = {
                        detecting = true
                        scope.launch {
                            val q = vm.store.detectOriginal(docId, pageId)
                            detecting = false
                            if (q != null) corners = q.toOffsets() else vm.toast("ไม่พบขอบกระดาษ ลองลากมุมเอง")
                        }
                    }) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(Icons.Filled.AutoFixHigh, null)
                            Text("ตรวจจับอัตโนมัติ", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    TextButton(onClick = { corners = Scanner.FULL.toOffsets() }) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(Icons.Filled.CropFree, null)
                            Text("ทั้งภาพ", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }
    ) { pad ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(pad)
                .padding(20.dp),
            contentAlignment = Alignment.Center
        ) {
            val b = bmp
            if (b == null) CircularProgressIndicator()
            else CropEditor(b, corners) { corners = it }
            if (detecting) CircularProgressIndicator()
        }
    }
}

@Composable
internal fun CropEditor(bmp: ImageBitmap, corners: List<Offset>, onChange: (List<Offset>) -> Unit) {
    val cur by rememberUpdatedState(corners)
    var active by remember { mutableIntStateOf(-1) } // 0..3 corners, 4..7 edges
    val primary = MaterialTheme.colorScheme.primary
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val cw = constraints.maxWidth.toFloat()
        val ch = constraints.maxHeight.toFloat()
        val s = min(cw / bmp.width, ch / bmp.height)
        val iw = bmp.width * s
        val ih = bmp.height * s
        val ox = (cw - iw) / 2f
        val oy = (ch - ih) / 2f
        fun toScreen(p: Offset) = Offset(ox + p.x * iw, oy + p.y * ih)

        Canvas(
            Modifier
                .fillMaxSize()
                .pointerInput(iw, ih) {
                    val grab = 36.dp.toPx()
                    detectDragGestures(
                        onDragStart = { pos ->
                            val pts = cur.map(::toScreen)
                            val cands = (0..3).map { it to (pts[it] - pos).getDistance() } +
                                (0..3).map { 4 + it to ((pts[it] + pts[(it + 1) % 4]) / 2f - pos).getDistance() }
                            val best = cands.minBy { it.second }
                            active = if (best.second < grab * 1.6f) best.first else -1
                        },
                        onDrag = { change, amount ->
                            if (active < 0) return@detectDragGestures
                            change.consume()
                            val dn = Offset(amount.x / iw, amount.y / ih)
                            val pts = cur.toMutableList()
                            if (active < 4) {
                                pts[active] = clamp(pts[active] + dn)
                            } else {
                                val a = active - 4
                                val b2 = (a + 1) % 4
                                pts[a] = clamp(pts[a] + dn)
                                pts[b2] = clamp(pts[b2] + dn)
                            }
                            onChange(pts)
                        },
                        onDragEnd = { active = -1 },
                        onDragCancel = { active = -1 },
                    )
                }
        ) {
            val dstOff = IntOffset(ox.roundToInt(), oy.roundToInt())
            val dstSize = IntSize(iw.roundToInt(), ih.roundToInt())
            drawImage(bmp, dstOffset = dstOff, dstSize = dstSize, filterQuality = FilterQuality.Medium)

            val pts = cur.map(::toScreen)
            val quad = Path().apply {
                moveTo(pts[0].x, pts[0].y)
                for (i in 1 until 4) lineTo(pts[i].x, pts[i].y)
                close()
            }
            val outside = Path().apply {
                fillType = PathFillType.EvenOdd
                addRect(Rect(ox, oy, ox + iw, oy + ih))
                addPath(quad)
            }
            drawPath(outside, Color.Black.copy(alpha = 0.5f))
            drawPath(quad, primary, style = Stroke(width = 2.dp.toPx()))
            for (i in 0..3) {
                val m = (pts[i] + pts[(i + 1) % 4]) / 2f
                drawCircle(Color.White, 7.dp.toPx(), m)
                drawCircle(primary, 7.dp.toPx(), m, style = Stroke(2.dp.toPx()))
            }
            pts.forEachIndexed { i, p ->
                drawCircle(Color.White.copy(alpha = 0.9f), 13.dp.toPx(), p)
                drawCircle(primary, 13.dp.toPx(), p, style = Stroke(3.dp.toPx()))
                if (i == active) drawCircle(primary.copy(alpha = 0.3f), 26.dp.toPx(), p)
            }

            // Magnifier while dragging a corner, for precise placement.
            if (active in 0..3) {
                val c = pts[active]
                val r = 58.dp.toPx()
                val margin = 8.dp.toPx()
                val lc = Offset(if (c.x < size.width / 2) size.width - r - margin else r + margin, r + margin)
                val zoom = 3f
                val circle = Path().apply { addOval(Rect(lc, r)) }
                clipPath(circle) {
                    drawRect(Color.Black)
                    withTransform({
                        translate(lc.x - c.x * zoom, lc.y - c.y * zoom)
                        scale(zoom, zoom, pivot = Offset.Zero)
                    }) {
                        drawImage(bmp, dstOffset = dstOff, dstSize = dstSize, filterQuality = FilterQuality.High)
                        drawPath(quad, primary, style = Stroke(width = 1.dp.toPx() / zoom * 2))
                    }
                }
                drawCircle(Color.White, r, lc, style = Stroke(2.dp.toPx()))
                val cl = 10.dp.toPx()
                drawLine(primary, Offset(lc.x - cl, lc.y), Offset(lc.x + cl, lc.y), 2.dp.toPx())
                drawLine(primary, Offset(lc.x, lc.y - cl), Offset(lc.x, lc.y + cl), 2.dp.toPx())
            }
        }
    }
}
