package app.pdfscan.imaging

import android.util.Log
import androidx.exifinterface.media.ExifInterface
import app.pdfscan.data.Filter
import app.pdfscan.data.Page
import app.pdfscan.data.OutputSettings
import app.pdfscan.data.Paper
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfInt
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** All image processing: edge detection, perspective correction, border trimming and filters. */
object Scanner {
    private const val TAG = "Scanner"

    /** Long side kept for originals. */
    const val MAX_ORIGINAL_SIDE = 4200

    /** Long side kept for originals when scanning above 300 dpi (more camera detail). */
    const val MAX_ORIGINAL_SIDE_HIGH = 6000

    /** Width of A4 in inches: short side of pages that have no standard paper size. */
    private const val FREE_SHORT_IN = 595.28 / 72.0

    fun originalSide(dpi: Int = OutputSettings.dpi) = if (dpi > 300) MAX_ORIGINAL_SIDE_HIGH else MAX_ORIGINAL_SIDE

    /** Pixel size (width, height) a page of this shape gets at the given DPI. */
    fun targetSize(w: Int, h: Int, paper: Paper, dpi: Int): Pair<Int, Int> {
        val short = min(w, h).toDouble()
        val long = max(w, h).toDouble()
        val ratio = paper.ratio
        val (ts, tl) = if (ratio != null && abs(long / short - ratio) < 0.05) {
            (paper.shortPt / 72 * dpi).roundToInt() to (paper.longPt / 72 * dpi).roundToInt()
        } else {
            val ts = (FREE_SHORT_IN * dpi).roundToInt()
            ts to (ts * long / short).roundToInt()
        }
        return if (w <= h) ts to tl else tl to ts
    }

    @Volatile
    var ready = false
        private set

    fun init() {
        ready = try {
            OpenCVLoader.initLocal()
        } catch (t: Throwable) {
            Log.e(TAG, "OpenCV init failed", t); false
        }
        if (!ready) {
            ready = try {
                System.loadLibrary("opencv_java4"); true
            } catch (t: Throwable) {
                false
            }
        }
    }

    val FULL = listOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)

    fun isFull(c: List<Float>?): Boolean =
        c == null || c.indices.all { abs(c[it] - FULL[it]) < 0.002f }

    // ------------------------------------------------------------------ detection

    /** Gray Mat from the Y plane of a camera frame. */
    fun grayFromY(buf: ByteBuffer, w: Int, h: Int, rowStride: Int, scratch: ByteArray): Mat {
        val data = if (scratch.size >= w * h) scratch else ByteArray(w * h)
        buf.rewind()
        if (rowStride == w) {
            buf.get(data, 0, w * h)
        } else {
            for (r in 0 until h) {
                buf.position(r * rowStride)
                buf.get(data, r * w, w)
            }
        }
        val m = Mat(h, w, CvType.CV_8UC1)
        m.put(0, 0, data, 0, w * h)
        return m
    }

    /** Finds the document quadrilateral in a gray image. Returns 8 normalized floats (tl,tr,br,bl) or null. */
    fun detect(gray: Mat): List<Float>? {
        val s = min(1.0, 640.0 / max(gray.cols(), gray.rows()))
        val small = Mat()
        if (s < 1.0) Imgproc.resize(gray, small, Size(), s, s, Imgproc.INTER_AREA) else gray.copyTo(small)
        val blur = Mat()
        val work = Mat()
        try {
            val w = small.cols().toDouble()
            val h = small.rows().toDouble()
            Imgproc.GaussianBlur(small, blur, Size(5.0, 5.0), 0.0)
            val k3 = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
            var quad: Array<Point>? = null
            for ((lo, hi) in arrayOf(60.0 to 180.0, 25.0 to 80.0)) {
                Imgproc.Canny(blur, work, lo, hi)
                Imgproc.dilate(work, work, k3)
                quad = findQuad(work, w * h, hull = false)
                if (quad != null) break
            }
            if (quad == null) {
                Imgproc.threshold(blur, work, 0.0, 255.0, Imgproc.THRESH_BINARY + Imgproc.THRESH_OTSU)
                Imgproc.morphologyEx(
                    work, work, Imgproc.MORPH_CLOSE,
                    Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(9.0, 9.0))
                )
                quad = findQuad(work, w * h, hull = true)
            }
            val q = quad ?: return null
            return order(q).flatMap {
                listOf((it.x / (w - 1)).toFloat().coerceIn(0f, 1f), (it.y / (h - 1)).toFloat().coerceIn(0f, 1f))
            }
        } finally {
            small.release(); blur.release(); work.release()
        }
    }

    /** Detects the page in an image file and refines its edges at high resolution. */
    fun detectFile(path: String): List<Float>? {
        val g = Imgcodecs.imread(path, Imgcodecs.IMREAD_REDUCED_GRAYSCALE_2)
        if (g.empty()) return null
        return try {
            detect(g)?.let { refine(g, it) }
        } catch (t: Throwable) {
            Log.e(TAG, "detect failed", t); null
        } finally {
            g.release()
        }
    }

    /** Gray + edge pixels of an image scaled to ~1600 px, for edge following. */
    private class EdgeImg(gray: Mat) {
        val s = min(1.0, 1600.0 / max(gray.cols(), gray.rows()))
        val w: Int
        val h: Int
        private val g: ByteArray
        private val e: ByteArray

        init {
            val sm = Mat()
            if (s < 1.0) Imgproc.resize(gray, sm, Size(), s, s, Imgproc.INTER_AREA) else gray.copyTo(sm)
            val ed = Mat()
            Imgproc.GaussianBlur(sm, ed, Size(5.0, 5.0), 0.0)
            Imgproc.Canny(ed, ed, 30.0, 90.0)
            w = sm.cols(); h = sm.rows()
            g = ByteArray(w * h).also { sm.get(0, 0, it) }
            e = ByteArray(w * h).also { ed.get(0, 0, it) }
            sm.release(); ed.release()
        }

        fun gv(x: Double, y: Double): Int {
            val xi = x.roundToInt()
            val yi = y.roundToInt()
            if (xi < 0 || yi < 0 || xi >= w || yi >= h) return -1
            return g[yi * w + xi].toInt() and 0xFF
        }

        fun ev(x: Double, y: Double): Boolean {
            val xi = x.roundToInt()
            val yi = y.roundToInt()
            return xi in 0 until w && yi in 0 until h && e[yi * w + xi].toInt() != 0
        }
    }

    private class SideSamples(val t: DoubleArray, val d: DoubleArray, val nx: Double, val ny: Double)

    /**
     * Finds the paper edge along side a->b at n points: offsets (along the inward normal) of edge
     * pixels where the inside is paper and the outside looks like the background. Lines printed
     * on the page (tables, borders) fail that test, so they are never mistaken for the edge.
     */
    private fun sideSamples(im: EdgeImg, a: Point, b: Point, cx: Double, cy: Double, r: Int, n: Int): SideSamples? {
        val len = dist(a, b)
        if (len < 40) return null
        var nx = -(b.y - a.y) / len
        var ny = (b.x - a.x) / len
        if ((cx - (a.x + b.x) / 2) * nx + (cy - (a.y + b.y) / 2) * ny < 0) {
            nx = -nx; ny = -ny
        }
        fun level(off: Double): List<Int> = (0 until 15).map { k ->
            val t = 0.1 + 0.8 * k / 14
            im.gv(a.x + (b.x - a.x) * t + nx * off, a.y + (b.y - a.y) * t + ny * off)
        }.filter { it >= 0 }
        val bgs = level(-(r + 14.0)).sorted()
        val bg: Double? = if (bgs.size >= 5) bgs[bgs.size / 2].toDouble() else null
        val pps = level(r + 14.0).sorted()
        val paper = if (pps.isNotEmpty()) pps[(pps.size * 3 / 4).coerceAtMost(pps.size - 1)].toDouble() else 255.0
        if (bg != null && paper - bg < 20) return null // no contrast: the edge can't be trusted
        val tol = if (bg != null) max(18.0, 0.35 * (paper - bg)) else 0.0

        val ts = ArrayList<Double>()
        val cs = ArrayList<DoubleArray>()
        for (k in 0 until n) {
            val tt = (k + 1).toDouble() / (n + 1)
            val px = a.x + (b.x - a.x) * tt
            val py = a.y + (b.y - a.y) * tt
            val cands = ArrayList<Double>()
            var run = Int.MIN_VALUE
            for (di in -r..r + 1) {
                val edge = di <= r && im.ev(px + nx * di, py + ny * di)
                if (edge && run == Int.MIN_VALUE) run = di
                if (!edge && run != Int.MIN_VALUE) {
                    val mid = (run + di - 1) / 2.0
                    run = Int.MIN_VALUE
                    val iv = im.gv(px + nx * (mid + 5), py + ny * (mid + 5))
                    if (iv < 0) continue
                    var ok = true
                    for (off in intArrayOf(5, 12)) {
                        val ov = im.gv(px - nx * (off - mid), py - ny * (off - mid))
                        if (ov < 0) continue
                        if (iv < ov + 15 || (bg != null && abs(ov - bg) > tol)) {
                            ok = false; break
                        }
                    }
                    if (ok) cands += mid
                }
            }
            if (cands.isNotEmpty()) {
                ts += tt; cs += cands.toDoubleArray()
            }
        }
        if (ts.size < n * 0.5) return null

        // Dynamic programming: the smoothest chain of candidates from corner to corner.
        var prevD = doubleArrayOf(0.0)
        var prevCost = doubleArrayOf(0.0)
        val backs = ArrayList<IntArray>()
        for (cands in cs) {
            val cost = DoubleArray(cands.size)
            val back = IntArray(cands.size)
            for (j in cands.indices) {
                var best = Double.MAX_VALUE
                for (pj in prevD.indices) {
                    val v = prevCost[pj] + abs(cands[j] - prevD[pj])
                    if (v < best) {
                        best = v; back[j] = pj
                    }
                }
                cost[j] = best + 0.1 * abs(cands[j])
            }
            backs += back
            prevD = cands; prevCost = cost
        }
        var j = prevD.indices.minBy { prevCost[it] + abs(prevD[it]) }
        val ds = DoubleArray(cs.size)
        for (li in cs.indices.reversed()) {
            ds[li] = cs[li][j]
            j = backs[li][j]
        }
        return SideSamples(ts.toDoubleArray(), ds, nx, ny)
    }

    private class Fit(val coef: DoubleArray, val rms: Double, val kept: Int)

    /** Robust least squares (outliers dropped over 3 rounds) of y against the given basis functions. */
    private fun robustFit(t: DoubleArray, y: DoubleArray, basis: List<(Double) -> Double>): Fit? {
        val m = basis.size
        val x = Array(t.size) { i -> DoubleArray(m) { basis[it](t[i]) } }
        var keep = BooleanArray(t.size) { true }
        var coef = DoubleArray(m)
        var res = DoubleArray(t.size)
        repeat(3) {
            val ata = Array(m) { DoubleArray(m) }
            val atb = DoubleArray(m)
            for (i in t.indices) if (keep[i]) {
                for (p in 0 until m) {
                    atb[p] += x[i][p] * y[i]
                    for (q in 0 until m) ata[p][q] += x[i][p] * x[i][q]
                }
            }
            coef = solve(ata, atb) ?: return null
            res = DoubleArray(t.size) { i -> y[i] - (0 until m).sumOf { x[i][it] * coef[it] } }
            val kr = t.indices.filter { keep[it] }.map { abs(res[it]) }.sorted()
            val mad = (if (kr.isEmpty()) 0.0 else kr[kr.size / 2]) + 0.5
            keep = BooleanArray(t.size) { abs(res[it]) < 3 * mad + 1 }
        }
        val kept = keep.count { it }
        if (kept == 0) return null
        val rms = kotlin.math.sqrt(t.indices.filter { keep[it] }.sumOf { res[it] * res[it] } / kept)
        return Fit(coef, rms, kept)
    }

    private fun solve(a: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
        val n = b.size
        val m = Array(n) { i -> a[i].copyOf(n + 1).also { it[n] = b[i] } }
        for (c in 0 until n) {
            val p = (c until n).maxBy { abs(m[it][c]) }
            if (abs(m[p][c]) < 1e-12) return null
            val tmp = m[c]; m[c] = m[p]; m[p] = tmp
            for (r in 0 until n) if (r != c) {
                val f = m[r][c] / m[c][c]
                for (k in c..n) m[r][k] -= f * m[c][k]
            }
        }
        return DoubleArray(n) { m[it][n] / m[it][it] }
    }

    /**
     * Sharpens a rough quad at ~1600 px: follows each paper edge, fits a line (or a gentle curve
     * when the sheet is bent) to it, and puts every corner where its two edges cross. Corners
     * therefore stay exact even when the real corner is rounded, dog-eared or hidden.
     */
    fun refine(gray: Mat, q: List<Float>): List<Float> {
        val im = EdgeImg(gray)
        val w = im.w
        val h = im.h
        val pts = List(4) { Point(q[2 * it].toDouble() * (w - 1), q[2 * it + 1].toDouble() * (h - 1)) }
        val cx = pts.sumOf { it.x } / 4
        val cy = pts.sumOf { it.y } / 4
        val r = max(6.0, max(w, h) * 0.012).toInt()
        val lin: List<(Double) -> Double> = listOf({ _ -> 1.0 }, { t -> t })
        val quad: List<(Double) -> Double> = listOf({ _ -> 1.0 }, { t -> t }, { t -> t * t })
        // per side: inward normal, offset at start (t=0), offset at end (t=1)
        val ends = arrayOfNulls<DoubleArray>(4)
        for (i in 0 until 4) {
            val ss = sideSamples(im, pts[i], pts[(i + 1) % 4], cx, cy, r, 30) ?: continue
            val fl = robustFit(ss.t, ss.d, lin)
            val fq = robustFit(ss.t, ss.d, quad)
            val curved = fq != null && fq.kept >= 15 &&
                (fl == null || (fl.rms > 1.5 && fq.rms < fl.rms * 0.7))
            ends[i] = if (curved) {
                doubleArrayOf(ss.nx, ss.ny, fq!!.coef[0], fq.coef[0] + fq.coef[1] + fq.coef[2])
            } else {
                if (fl == null || fl.kept < 15) continue
                doubleArrayOf(ss.nx, ss.ny, fl.coef[0], fl.coef[0] + fl.coef[1])
            }
        }
        // Each traced side as a line through its two (moved) end points.
        val lines = List(4) { i ->
            ends[i]?.let {
                val a = pts[i]
                val b = pts[(i + 1) % 4]
                Point(a.x + it[0] * it[2], a.y + it[1] * it[2]) to Point(b.x + it[0] * it[3], b.y + it[1] * it[3])
            }
        }
        val out = ArrayList<Float>(8)
        for (i in 0 until 4) {
            var p = pts[i]
            val prev = lines[(i + 3) % 4]
            val next = lines[i]
            val x = if (prev != null && next != null) intersect(prev.first, prev.second, next.first, next.second) else null
            if (x != null && dist(x, p) < r * 4) {
                p = x
            } else {
                var mx = 0.0
                var my = 0.0
                ends[(i + 3) % 4]?.let { mx += it[0] * it[3]; my += it[1] * it[3] } // previous side's end
                ends[i]?.let { mx += it[0] * it[2]; my += it[1] * it[2] } // next side's start
                if (hypot(mx, my) < r * 3) p = Point(p.x + mx, p.y + my)
            }
            out += (p.x / (w - 1)).toFloat().coerceIn(0f, 1f)
            out += (p.y / (h - 1)).toFloat().coerceIn(0f, 1f)
        }
        return out
    }

    /** Crossing point of line a1-a2 with line b1-b2, or null when they are (nearly) parallel. */
    private fun intersect(a1: Point, a2: Point, b1: Point, b2: Point): Point? {
        val dax = a2.x - a1.x
        val day = a2.y - a1.y
        val dbx = b2.x - b1.x
        val dby = b2.y - b1.y
        val den = dax * dby - day * dbx
        if (abs(den) < 1e-6 * hypot(dax, day) * hypot(dbx, dby)) return null
        val t = ((b1.x - a1.x) * dby - (b1.y - a1.y) * dbx) / den
        return Point(a1.x + dax * t, a1.y + day * t)
    }

    private fun findQuad(bin: Mat, imgArea: Double, hull: Boolean): Array<Point>? {
        val contours = ArrayList<MatOfPoint>()
        val hier = Mat()
        Imgproc.findContours(bin, contours, hier, Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_NONE)
        hier.release()
        var best: Array<Point>? = null
        var bestRaw: Array<Point>? = null
        var bestArea = imgArea * 0.15
        for (c in contours) {
            val r = Imgproc.boundingRect(c)
            if (r.area() < bestArea) {
                c.release(); continue
            }
            val raw = c.toArray()
            val pts = if (hull) {
                val idx = MatOfInt()
                Imgproc.convexHull(c, idx)
                val a = idx.toArray().map { raw[it] }.toTypedArray()
                idx.release(); a
            } else raw
            val c2f = MatOfPoint2f(*pts)
            val peri = Imgproc.arcLength(c2f, true)
            val approx = MatOfPoint2f()
            for (eps in doubleArrayOf(0.02, 0.035, 0.05, 0.08)) {
                Imgproc.approxPolyDP(c2f, approx, eps * peri, true)
                if (approx.total() <= 4L) break
            }
            if (approx.total() == 4L) {
                val arr = approx.toArray()
                val mp = MatOfPoint(*arr)
                val area = abs(Imgproc.contourArea(approx))
                if (area > bestArea && Imgproc.isContourConvex(mp) && goodAngles(order(arr))) {
                    bestArea = area
                    best = arr
                    bestRaw = raw
                }
                mp.release()
            }
            c2f.release(); approx.release(); c.release()
        }
        val b = best ?: return null
        return snapToSides(order(b), bestRaw!!).toTypedArray()
    }

    /**
     * Fits a straight line to the outline points along each side of a rough quad and puts the
     * corners where those lines cross. A folded, torn or rounded corner cuts the outline short,
     * so its polygon vertex sits inside the paper; the crossing of the two edges is the real corner.
     */
    private fun snapToSides(q: List<Point>, outline: Array<Point>): List<Point> {
        val diag = max(dist(q[0], q[2]), dist(q[1], q[3]))
        val tol = 0.05 * diag
        val lines = arrayOfNulls<Pair<Point, Point>>(4)
        for (i in 0 until 4) {
            val a = q[i]
            val b = q[(i + 1) % 4]
            val len = dist(a, b)
            if (len < 10) continue
            val ux = (b.x - a.x) / len
            val uy = (b.y - a.y) / len
            val sel = outline.filter { p ->
                val t = ((p.x - a.x) * ux + (p.y - a.y) * uy) / len
                t in 0.15..0.85 && abs((p.x - a.x) * uy - (p.y - a.y) * ux) < tol
            }
            if (sel.size < 20) continue
            val m = MatOfPoint2f(*sel.toTypedArray())
            val line = Mat()
            Imgproc.fitLine(m, line, Imgproc.DIST_HUBER, 0.0, 0.01, 0.01)
            val v = FloatArray(4)
            line.get(0, 0, v)
            m.release(); line.release()
            val p0 = Point(v[2].toDouble(), v[3].toDouble())
            lines[i] = p0 to Point(p0.x + v[0] * len, p0.y + v[1] * len)
        }
        val out = List(4) { i ->
            val prev = lines[(i + 3) % 4]
            val next = lines[i]
            val x = if (prev != null && next != null) intersect(prev.first, prev.second, next.first, next.second) else null
            if (x != null && dist(x, q[i]) < 0.12 * diag) x else q[i]
        }
        val mp = MatOfPoint(*out.toTypedArray())
        val ok = Imgproc.isContourConvex(mp) && goodAngles(out)
        mp.release()
        return if (ok) out else q
    }

    /** Orders 4 points as top-left, top-right, bottom-right, bottom-left. */
    private fun order(p: Array<Point>): List<Point> {
        val cx = p.sumOf { it.x } / p.size
        val cy = p.sumOf { it.y } / p.size
        val sorted = p.sortedBy { atan2(it.y - cy, it.x - cx) } // tl, tr, br, bl in image coordinates
        val start = sorted.indices.minBy { sorted[it].x + sorted[it].y }
        return List(4) { sorted[(start + it) % 4] }
    }

    private fun goodAngles(q: List<Point>): Boolean {
        for (i in 0 until 4) {
            val a = q[(i + 3) % 4]
            val b = q[i]
            val c = q[(i + 1) % 4]
            val v1x = a.x - b.x
            val v1y = a.y - b.y
            val v2x = c.x - b.x
            val v2y = c.y - b.y
            val cos = (v1x * v2x + v1y * v2y) / (hypot(v1x, v1y) * hypot(v2x, v2y) + 1e-9)
            if (abs(cos) > 0.6) return false // angle outside ~53..127 degrees
        }
        return true
    }

    // ------------------------------------------------------------------ originals

    /** Makes a camera/imported JPEG upright (applies EXIF orientation) and caps its size. */
    fun normalizeOriginal(path: String, maxSide: Int = originalSide()) {
        val orientation = try {
            ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val src = Imgcodecs.imread(path, Imgcodecs.IMREAD_COLOR or Imgcodecs.IMREAD_IGNORE_ORIENTATION)
        if (src.empty()) return
        val needsRotate = orientation != ExifInterface.ORIENTATION_NORMAL &&
            orientation != ExifInterface.ORIENTATION_UNDEFINED
        val needsResize = max(src.cols(), src.rows()) > maxSide
        if (!needsRotate && !needsResize) {
            src.release(); return
        }
        var m = src
        if (needsRotate) {
            val o = Mat()
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> Core.rotate(m, o, Core.ROTATE_90_CLOCKWISE)
                ExifInterface.ORIENTATION_ROTATE_180 -> Core.rotate(m, o, Core.ROTATE_180)
                ExifInterface.ORIENTATION_ROTATE_270 -> Core.rotate(m, o, Core.ROTATE_90_COUNTERCLOCKWISE)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> Core.flip(m, o, 1)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> Core.flip(m, o, 0)
                ExifInterface.ORIENTATION_TRANSPOSE -> Core.transpose(m, o)
                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    Core.transpose(m, o); Core.flip(o, o, -1)
                }
                else -> m.copyTo(o)
            }
            m.release(); m = o
        }
        m = limit(m, maxSide.toDouble())
        // Near-lossless: the original is the source of every later render.
        writeJpeg(path, m, 100)
        m.release()
    }

    // ------------------------------------------------------------------ rendering

    /**
     * Renders a page from its original photo into a JPEG at outPath. With autoRotate the page is
     * also turned upright by reading which way its text runs. Returns the rotation applied.
     *
     * The photo is resampled exactly once: perspective, bent-page flattening, edge trimming,
     * exact paper proportions, deskew and the final size at [dpi] are combined into a single
     * mapping from output pixels to photo pixels. A small preview is only used to measure the
     * borders and the text. Every extra resize or rotation would soften the strokes and break
     * thin lines (signatures, small print) into jaggies, which is what made scans look redrawn.
     */
    fun render(origPath: String, page: Page, outPath: String, autoRotate: Boolean = false, dpi: Int = OutputSettings.dpi): Int {
        val src = Imgcodecs.imread(origPath, Imgcodecs.IMREAD_COLOR or Imgcodecs.IMREAD_IGNORE_ORIENTATION)
        require(!src.empty()) { "อ่านภาพต้นฉบับไม่ได้" }
        val crop = !isFull(page.corners)
        val ratio = if (crop) page.paper.ratio else null
        val g = geometry(src, if (crop) page.corners else null, ratio, crop && page.flatten)
        var rotation = page.rotation
        var out = try {
            // Page space is measured in "edge" coordinates: pixel i covers [i, i + 1).
            val pa = min(1.0, ANALYSIS_SIDE / max(g.dw, g.dh))
            val aw = max(16, (g.dw * pa).roundToInt())
            val ah = max(16, (g.dh * pa).roundToInt())
            val preview = sample(src, g, edgesToIndex(scale(g.dw / aw, g.dh / ah)), aw, ah, final = false)

            // Leftover background at the borders, then the exact paper shape.
            var tx = 0.0
            var ty = 0.0
            var tw = g.dw
            var th = g.dh
            var view = preview
            if (crop) trimRect(preview)?.let { r ->
                tx = r.x * g.dw / aw; ty = r.y * g.dh / ah
                tw = r.width * g.dw / aw; th = r.height * g.dh / ah
                view = Mat(preview, r)
            }
            var fw = tw
            var fh = th
            if (ratio != null) {
                if (th >= tw) fw = th / ratio else fh = tw / ratio
            }
            val needLayout = (crop && page.flatten) || autoRotate
            var skew = 0.0
            if (needLayout) {
                val fitted = Mat()
                Imgproc.resize(
                    view, fitted, Size(max(16.0, (fw * pa).roundToInt().toDouble()), max(16.0, (fh * pa).roundToInt().toDouble())),
                    0.0, 0.0, Imgproc.INTER_AREA
                )
                val layout = try {
                    TextLayout.of(fitted)
                } catch (t: Throwable) {
                    Log.e(TAG, "text layout failed", t); null
                }
                fitted.release()
                if (layout != null) {
                    if (crop && page.flatten) skew = layout.skew
                    if (autoRotate) rotation = layout.upright
                }
            }
            if (view !== preview) view.release()
            preview.release()

            // Output pixels -> fitted page -> (undo deskew) -> trimmed page -> page space.
            val (w, h) = targetSize(fw.roundToInt(), fh.roundToInt(), page.paper, dpi)
            var m = scale(fw / w, fh / h)
            if (abs(skew) >= 0.3) m = mul(inv3(deskewMatrix(fw, fh, skew)), m)
            m = mul(translate(tx, ty), mul(scale(tw / fw, th / fh), m))
            sample(src, g, edgesToIndex(m), w, h, final = true)
        } finally {
            g.release()
            src.release()
        }
        out = rotate(out, rotation)
        out = when (page.filter) {
            Filter.ORIGINAL -> out
            Filter.COLOR -> color(out)
            Filter.GRAY -> gray(out)
            Filter.BW -> bw(out)
        }
        writeJpeg(outPath, out, if (page.filter == Filter.BW) 90 else 95)
        out.release()
        PdfWriter.setJpegDpi(File(outPath), dpi)
        return rotation
    }

    /** Side of the preview used to measure borders and text (not part of the output). */
    private const val ANALYSIS_SIDE = 2000.0

    /** Writes a high-quality JPEG; colour images keep full-resolution colour (4:4:4). */
    fun writeJpeg(path: String, m: Mat, quality: Int) {
        val p = if (m.channels() >= 3) {
            MatOfInt(
                Imgcodecs.IMWRITE_JPEG_QUALITY, quality,
                Imgcodecs.IMWRITE_JPEG_SAMPLING_FACTOR, Imgcodecs.IMWRITE_JPEG_SAMPLING_FACTOR_444
            )
        } else MatOfInt(Imgcodecs.IMWRITE_JPEG_QUALITY, quality)
        Imgcodecs.imwrite(path, m, p)
        p.release()
    }

    /** Where each point of the flat page ("page space", dw x dh pixels) is in the photo. */
    private class Geometry(val dw: Double, val dh: Double, val toSrc: DoubleArray, val gridX: Mat?, val gridY: Mat?) {
        fun release() {
            gridX?.release(); gridY?.release()
        }
    }

    private fun geometry(src: Mat, c: List<Float>?, paperRatio: Double?, flatten: Boolean): Geometry {
        if (c == null) {
            return Geometry(src.cols().toDouble(), src.rows().toDouble(), translate(0.0, 0.0), null, null)
        }
        val w = (src.cols() - 1).toDouble()
        val h = (src.rows() - 1).toDouble()
        val p = List(4) { Point(c[2 * it] * w, c[2 * it + 1] * h) }
        var ow = max(dist(p[0], p[1]), dist(p[3], p[2]))
        var oh = max(dist(p[0], p[3]), dist(p[1], p[2]))
        if (paperRatio != null) {
            // Known paper size: keep the long side and the sheet's orientation,
            // set the short side to exactly long / ratio.
            if (oh >= ow) ow = oh / paperRatio else oh = ow / paperRatio
        }
        val dw = max(16.0, ow.roundToInt().toDouble())
        val dh = max(16.0, oh.roundToInt().toDouble())
        val srcM = MatOfPoint2f(p[0], p[1], p[2], p[3])
        val dstM = MatOfPoint2f(Point(0.0, 0.0), Point(dw - 1, 0.0), Point(dw - 1, dh - 1), Point(0.0, dh - 1))
        val t = Imgproc.getPerspectiveTransform(srcM, dstM)
        srcM.release(); dstM.release()
        val grid = if (flatten) try {
            flattenGrid(src, p, t, dw.toInt(), dh.toInt())
        } catch (e: Throwable) {
            Log.e(TAG, "flatten failed", e); null
        } else null
        val inv = t.inv()
        val hs = DoubleArray(9).also { inv.get(0, 0, it) }
        t.release(); inv.release()
        return Geometry(dw, dh, hs, grid?.first, grid?.second)
    }

    /**
     * Draws a w x h image straight from the photo; [toPage] (3x3, pixel indices) maps each output
     * pixel into page space. For the final image the photo is low-passed first when the output
     * is smaller than the photo, so sampling cannot alias fine strokes.
     */
    private fun sample(src: Mat, g: Geometry, toPage: DoubleArray, w: Int, h: Int, final: Boolean): Mat {
        val toSrc = mul(g.toSrc, toPage)
        val interp = if (final) Imgproc.INTER_CUBIC else Imgproc.INTER_LINEAR
        var from = src
        if (final) {
            val k = srcPixelsPerOutput(toSrc, w, h)
            if (k > 1.2) {
                from = Mat()
                Imgproc.GaussianBlur(src, from, Size(0.0, 0.0), 0.5 * sqrt(k * k - 1))
            }
        }
        val out = Mat(h, w, src.type())
        if (g.gridX == null || g.gridY == null) {
            val hm = toMat(toSrc)
            Imgproc.warpPerspective(from, out, hm, Size(w.toDouble(), h.toDouble()), interp or Imgproc.WARP_INVERSE_MAP, Core.BORDER_REPLICATE)
            hm.release()
        } else {
            // Bent page: the photo position of every output pixel comes from the smooth grid.
            val gw = g.gridX.cols()
            val gh = g.gridX.rows()
            val toGrid = mul(scale((gw - 1) / (g.dw - 1), (gh - 1) / (g.dh - 1)), toPage)
            val fx = Mat()
            val fy = Mat()
            var y0 = 0
            while (y0 < h) {
                val bh = min(256, h - y0)
                val a = mul(toGrid, translate(0.0, y0.toDouble()))
                val am = Mat(2, 3, CvType.CV_64F).apply { put(0, 0, *a.copyOfRange(0, 6)) }
                val sz = Size(w.toDouble(), bh.toDouble())
                Imgproc.warpAffine(g.gridX, fx, am, sz, Imgproc.INTER_CUBIC or Imgproc.WARP_INVERSE_MAP, Core.BORDER_REPLICATE)
                Imgproc.warpAffine(g.gridY, fy, am, sz, Imgproc.INTER_CUBIC or Imgproc.WARP_INVERSE_MAP, Core.BORDER_REPLICATE)
                am.release()
                val band = out.submat(y0, y0 + bh, 0, w)
                Imgproc.remap(from, band, fx, fy, interp, Core.BORDER_REPLICATE)
                band.release()
                y0 += bh
            }
            fx.release(); fy.release()
        }
        if (from !== src) from.release()
        return out
    }

    /** How many photo pixels one output pixel spans (at the centre of the output). */
    private fun srcPixelsPerOutput(hm: DoubleArray, w: Int, h: Int): Double {
        fun at(x: Double, y: Double): Point {
            val d = hm[6] * x + hm[7] * y + hm[8]
            return Point((hm[0] * x + hm[1] * y + hm[2]) / d, (hm[3] * x + hm[4] * y + hm[5]) / d)
        }
        val cx = w / 2.0
        val cy = h / 2.0
        val o = at(cx, cy)
        val a = at(cx + 1, cy)
        val b = at(cx, cy + 1)
        val area = abs((a.x - o.x) * (b.y - o.y) - (a.y - o.y) * (b.x - o.x))
        return sqrt(area)
    }

    /** Forward deskew (as OpenCV's rotation matrix): turn by angle degrees about the centre, zooming so no corner is empty. */
    private fun deskewMatrix(w: Double, h: Double, angle: Double): DoubleArray {
        val r = Math.toRadians(abs(angle))
        val zoom = max((w * cos(r) + h * sin(r)) / w, (w * sin(r) + h * cos(r)) / h)
        val a = zoom * cos(Math.toRadians(angle))
        val b = zoom * sin(Math.toRadians(angle))
        val cx = w / 2
        val cy = h / 2
        return doubleArrayOf(a, b, (1 - a) * cx - b * cy, -b, a, b * cx + (1 - a) * cy, 0.0, 0.0, 1.0)
    }

    // 3x3 matrices as row-major DoubleArray(9).
    private fun scale(sx: Double, sy: Double) = doubleArrayOf(sx, 0.0, 0.0, 0.0, sy, 0.0, 0.0, 0.0, 1.0)
    private fun translate(tx: Double, ty: Double) = doubleArrayOf(1.0, 0.0, tx, 0.0, 1.0, ty, 0.0, 0.0, 1.0)

    private fun mul(a: DoubleArray, b: DoubleArray) = DoubleArray(9) { i ->
        val r = i / 3
        val c = i % 3
        a[3 * r] * b[c] + a[3 * r + 1] * b[3 + c] + a[3 * r + 2] * b[6 + c]
    }

    private fun inv3(m: DoubleArray): DoubleArray {
        val (a, b, c) = Triple(m[0], m[1], m[2])
        val (d, e, f) = Triple(m[3], m[4], m[5])
        val (g, h, i) = Triple(m[6], m[7], m[8])
        val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
        return doubleArrayOf(
            (e * i - f * h) / det, (c * h - b * i) / det, (b * f - c * e) / det,
            (f * g - d * i) / det, (a * i - c * g) / det, (c * d - a * f) / det,
            (d * h - e * g) / det, (b * g - a * h) / det, (a * e - b * d) / det,
        )
    }

    /** Turns a mapping between edge coordinates into one between pixel indices (pixel centres). */
    private fun edgesToIndex(m: DoubleArray) = mul(translate(-0.5, -0.5), mul(m, translate(0.5, 0.5)))

    private fun toMat(m: DoubleArray) = Mat(3, 3, CvType.CV_64F).apply { put(0, 0, *m) }

    private fun limit(m: Mat, maxSide: Double): Mat {
        val l = max(m.cols(), m.rows())
        if (l <= maxSide) return m
        val s = maxSide / l
        val o = Mat()
        Imgproc.resize(m, o, Size(), s, s, Imgproc.INTER_AREA)
        m.release()
        return o
    }

    private fun dist(a: Point, b: Point) = hypot(a.x - b.x, a.y - b.y)

    /** True when the quad (normalized corners of an image w x h) is wider than tall. */
    fun isLandscape(c: List<Float>, w: Int, h: Int): Boolean {
        val p = List(4) { Point(c[2 * it] * w.toDouble(), c[2 * it + 1] * h.toDouble()) }
        return max(dist(p[0], p[1]), dist(p[3], p[2])) > max(dist(p[0], p[3]), dist(p[1], p[2]))
    }

    /**
     * Picks the paper size of a captured sheet: pink paper is the 8x11" receipt, a clearly
     * non-standard shape (square-ish or long strip) is kept as is, anything else is A4.
     */
    fun classifyPaper(path: String, corners: List<Float>?): Paper {
        val src = Imgcodecs.imread(path, Imgcodecs.IMREAD_REDUCED_COLOR_4)
        if (src.empty()) return Paper.A4
        try {
            val c = corners ?: FULL
            val w = (src.cols() - 1).toDouble()
            val h = (src.rows() - 1).toDouble()
            val p = List(4) { Point(c[2 * it] * w, c[2 * it + 1] * h) }
            val ow = max(dist(p[0], p[1]), dist(p[3], p[2]))
            val oh = max(dist(p[0], p[3]), dist(p[1], p[2]))
            if (ow < 10 || oh < 10) return Paper.A4
            val ratio = max(ow, oh) / min(ow, oh)
            // Sample the paper colour from the middle of the sheet, ignoring ink.
            val dw = 160.0
            val dh = 160.0
            val t = Imgproc.getPerspectiveTransform(
                MatOfPoint2f(p[0], p[1], p[2], p[3]),
                MatOfPoint2f(Point(0.0, 0.0), Point(dw - 1, 0.0), Point(dw - 1, dh - 1), Point(0.0, dh - 1))
            )
            val flat = Mat()
            Imgproc.warpPerspective(src, flat, t, Size(dw, dh))
            t.release()
            val mid = Mat(flat, Rect(16, 16, 128, 128)).clone()
            flat.release()
            val lab = Mat()
            Imgproc.cvtColor(mid, lab, Imgproc.COLOR_BGR2Lab)
            mid.release()
            val ch = ArrayList<Mat>()
            Core.split(lab, ch)
            lab.release()
            val mask = Mat()
            val lMean = Core.mean(ch[0]).`val`[0]
            Imgproc.threshold(ch[0], mask, lMean * 0.85, 255.0, Imgproc.THRESH_BINARY) // paper, not ink
            val a = Core.mean(ch[1], mask).`val`[0] - 128
            val b = Core.mean(ch[2], mask).`val`[0] - 128
            ch.forEach { it.release() }; mask.release()
            val pink = a > 7 && a > b + 3
            return when {
                pink -> Paper.RECEIPT
                ratio < 1.2 || ratio > 1.7 -> Paper.FREE
                else -> Paper.A4
            }
        } catch (t: Throwable) {
            Log.e(TAG, "classify failed", t)
            return Paper.A4
        } finally {
            src.release()
        }
    }

    /**
     * Follows the real paper edge along each side (it may be curved when the sheet is bent or
     * not lying flat). Each traced edge is a smooth cubic curve, so the result can only bend
     * gently, never wave. Returns edge points in source coordinates, or null for a side that is
     * straight or could not be traced with confidence.
     */
    private fun traceSides(src: Mat, p: List<Point>): List<List<Point>?> {
        val gray = Mat()
        Imgproc.cvtColor(src, gray, Imgproc.COLOR_BGR2GRAY)
        val im = EdgeImg(gray)
        gray.release()
        val s = im.s
        val q = p.map { Point(it.x * s, it.y * s) }
        val cx = q.sumOf { it.x } / 4
        val cy = q.sumOf { it.y } / 4
        val cubic: List<(Double) -> Double> = listOf({ t -> t * (1 - t) }, { t -> t * t * (1 - t) })
        return List(4) { i ->
            val a = q[i]
            val b = q[(i + 1) % 4]
            val len = dist(a, b)
            val r = max(8.0, min(max(im.w, im.h) * 0.04, 0.15 * len)).toInt()
            val n = 40
            val ss = sideSamples(im, a, b, cx, cy, r, n) ?: return@List null
            val f = robustFit(ss.t, ss.d, cubic) ?: return@List null
            fun fit(t: Double) = t * (1 - t) * (f.coef[0] + f.coef[1] * t)
            val maxDev = (0..100).maxOf { abs(fit(it / 100.0)) }
            if (f.kept < n * 0.5 || f.rms > 4.0 || maxDev < 1.5 || maxDev > max(im.w, im.h) * 0.035) return@List null
            (1..30).map { k ->
                val t = k / 31.0
                val d = fit(t)
                Point((a.x + (b.x - a.x) * t + ss.nx * d) / s, (a.y + (b.y - a.y) * t + ss.ny * d) / s)
            }
        }
    }

    /** Piecewise-linear deviation of a traced edge from its straight side, as a function of position. */
    private class Deviation(pos: DoubleArray, dev: DoubleArray) {
        private val order = pos.indices.sortedBy { pos[it] }
        private val xs = DoubleArray(pos.size) { pos[order[it]] }
        private val ys = DoubleArray(pos.size) { dev[order[it]] }
        fun at(x: Double): Double {
            if (x <= xs.first()) return ys.first()
            if (x >= xs.last()) return ys.last()
            var lo = 0
            var hi = xs.size - 1
            while (hi - lo > 1) {
                val m = (lo + hi) / 2
                if (xs[m] <= x) lo = m else hi = m
            }
            val span = xs[hi] - xs[lo]
            return if (span <= 1e-9) ys[lo] else ys[lo] + (ys[hi] - ys[lo]) * (x - xs[lo]) / span
        }
    }

    /**
     * Builds remap tables that flatten a bent page: perspective is removed with the homography,
     * and the remaining curvature of the 4 traced edges is straightened with a Coons patch.
     */
    private fun flattenGrid(src: Mat, p: List<Point>, t: Mat, dw: Int, dh: Int): Pair<Mat, Mat>? {
        val sides = traceSides(src, p)
        if (sides.all { it == null }) return null
        val devs = arrayOfNulls<Deviation>(4)
        var maxDev = 0.0
        sides.forEachIndexed { i, pts ->
            if (pts == null) return@forEachIndexed
            val inM = MatOfPoint2f(*pts.toTypedArray())
            val outM = MatOfPoint2f()
            Core.perspectiveTransform(inM, outM, t)
            val r = outM.toArray()
            inM.release(); outM.release()
            val end = if (i % 2 == 0) dw - 1.0 else dh - 1.0
            val lim = 0.08 * (if (i % 2 == 0) dh else dw)
            val pos = DoubleArray(r.size + 2)
            val dev = DoubleArray(r.size + 2)
            pos[r.size + 1] = end
            r.forEachIndexed { k, pt ->
                val (ps, dv) = when (i) {
                    0 -> pt.x to pt.y
                    1 -> pt.y to pt.x - (dw - 1)
                    2 -> pt.x to pt.y - (dh - 1)
                    else -> pt.y to pt.x
                }
                pos[k + 1] = ps
                dev[k + 1] = dv.coerceIn(-lim, lim)
                maxDev = max(maxDev, abs(dev[k + 1]))
            }
            devs[i] = Deviation(pos, dev)
        }
        if (maxDev < 2.0) return null

        val gw = 48
        val gh = max(2, (48.0 * dh / dw).roundToInt())
        val grid = ArrayList<Point>(gw * gh)
        for (gy in 0 until gh) {
            val y = gy * (dh - 1.0) / (gh - 1)
            val v = y / (dh - 1)
            for (gx in 0 until gw) {
                val x = gx * (dw - 1.0) / (gw - 1)
                val u = x / (dw - 1)
                val sx = x + (1 - u) * (devs[3]?.at(y) ?: 0.0) + u * (devs[1]?.at(y) ?: 0.0)
                val sy = y + (1 - v) * (devs[0]?.at(x) ?: 0.0) + v * (devs[2]?.at(x) ?: 0.0)
                grid += Point(sx, sy)
            }
        }
        val inv = t.inv()
        val gIn = MatOfPoint2f(*grid.toTypedArray())
        val gOut = MatOfPoint2f()
        Core.perspectiveTransform(gIn, gOut, inv)
        val sp = gOut.toArray()
        gIn.release(); gOut.release(); inv.release()
        val mxs = Mat(gh, gw, CvType.CV_32F)
        val mys = Mat(gh, gw, CvType.CV_32F)
        mxs.put(0, 0, FloatArray(sp.size) { sp[it].x.toFloat() })
        mys.put(0, 0, FloatArray(sp.size) { sp[it].y.toFloat() })
        // Node (gx, gy) is page pixel (gx * (dw - 1) / (gw - 1), gy * (dh - 1) / (gh - 1)).
        return mxs to mys
    }

    /**
     * Finds dark bands (table/background) left along the page edges after cropping, so pages
     * never get black borders, and always shaves a hair-thin margin too. Returns the rectangle
     * to keep, or null to keep it all.
     */
    private fun trimRect(m: Mat): Rect? {
        val g = Mat()
        Imgproc.cvtColor(m, g, Imgproc.COLOR_BGR2GRAY)
        val f = 0.25
        val sg = Mat()
        Imgproc.resize(g, sg, Size(), f, f, Imgproc.INTER_AREA)
        g.release()
        val sw = sg.cols()
        val sh = sg.rows()
        if (sw < 20 || sh < 20) {
            sg.release(); return null
        }
        val center = sg.submat(sh / 4, sh * 3 / 4, sw / 4, sw * 3 / 4)
        val paper = Core.mean(center).`val`[0]
        center.release()
        val mask = Mat()
        Imgproc.threshold(sg, mask, paper * 0.6, 255.0, Imgproc.THRESH_BINARY_INV)
        sg.release()
        val rowsM = Mat()
        val colsM = Mat()
        Core.reduce(mask, rowsM, 1, Core.REDUCE_AVG, CvType.CV_32F)
        Core.reduce(mask, colsM, 0, Core.REDUCE_AVG, CvType.CV_32F)
        mask.release()
        val rows = FloatArray(sh).also { rowsM.get(0, 0, it) }
        val cols = FloatArray(sw).also { colsM.get(0, 0, it) }
        rowsM.release(); colsM.release()

        fun cut(a: FloatArray, fromEnd: Boolean): Int {
            val n = a.size
            val lim = max(1, (n * 0.035).toInt())
            var c = 0
            for (i in 0 until lim) {
                val v = a[if (fromEnd) n - 1 - i else i] / 255f
                if (v > 0.2f) c = i + 1
            }
            return c
        }

        val W = m.cols()
        val H = m.rows()
        val base = max(1, (min(W, H) * 0.003).roundToInt())
        fun full(c: Int) = if (c == 0) base else ceil((c + 1) / f).toInt() + base
        val top = full(cut(rows, false))
        val bottom = full(cut(rows, true))
        val left = full(cut(cols, false))
        val right = full(cut(cols, true))
        val nw = W - left - right
        val nh = H - top - bottom
        if (nw < W * 0.8 || nh < H * 0.8) return null
        return Rect(left, top, nw, nh)
    }

    private fun rotate(m: Mat, deg: Int): Mat {
        val code = when (((deg % 360) + 360) % 360) {
            90 -> Core.ROTATE_90_CLOCKWISE
            180 -> Core.ROTATE_180
            270 -> Core.ROTATE_90_COUNTERCLOCKWISE
            else -> return m
        }
        val o = Mat()
        Core.rotate(m, o, code)
        m.release()
        return o
    }

    /** Estimates the paper illumination (text removed) at full size. */
    private fun background(g: Mat): Mat {
        val f = 0.125
        val s = Mat()
        Imgproc.resize(g, s, Size(), f, f, Imgproc.INTER_AREA)
        val k = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(15.0, 15.0))
        Imgproc.morphologyEx(s, s, Imgproc.MORPH_CLOSE, k)
        Imgproc.GaussianBlur(s, s, Size(0.0, 0.0), 2.0)
        val med = Core.mean(s).`val`[0]
        Core.max(s, Scalar(max(med * 0.55, 1.0)), s)
        val bg = Mat()
        Imgproc.resize(s, bg, g.size(), 0.0, 0.0, Imgproc.INTER_LINEAR)
        s.release()
        return bg
    }

    /** Flattens lighting/shadows: paper becomes `target`, ink keeps its contrast. */
    private fun normalize(g: Mat, target: Double): Mat {
        val bg = background(g)
        val out = Mat()
        Core.divide(g, bg, out, target)
        bg.release()
        return out
    }


    private fun color(m: Mat): Mat {
        val lab = Mat()
        Imgproc.cvtColor(m, lab, Imgproc.COLOR_BGR2Lab)
        m.release()
        val ch = ArrayList<Mat>()
        Core.split(lab, ch)
        val l = normalize(ch[0], 250.0)
        l.convertTo(l, -1, 1.08, -12.0)
        ch[0].release()
        ch[0] = l
        val sat = 1.2
        ch[1].convertTo(ch[1], -1, sat, 128 * (1 - sat))
        ch[2].convertTo(ch[2], -1, sat, 128 * (1 - sat))
        Core.merge(ch, lab)
        ch.forEach { it.release() }
        val out = Mat()
        Imgproc.cvtColor(lab, out, Imgproc.COLOR_Lab2BGR)
        lab.release()
        return out
    }

    private fun gray(m: Mat): Mat {
        val g = Mat()
        Imgproc.cvtColor(m, g, Imgproc.COLOR_BGR2GRAY)
        m.release()
        val n = normalize(g, 250.0)
        g.release()
        n.convertTo(n, -1, 1.12, -20.0)
        return n
    }

    private fun bw(m: Mat): Mat {
        val g = Mat()
        Imgproc.cvtColor(m, g, Imgproc.COLOR_BGR2GRAY)
        m.release()
        val n = normalize(g, 255.0)
        g.release()
        var block = max(25, min(n.cols(), n.rows()) / 24)
        if (block % 2 == 0) block++
        val out = Mat()
        Imgproc.adaptiveThreshold(n, out, 255.0, Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C, Imgproc.THRESH_BINARY, block, 12.0)
        val mask = Mat()
        // Bright areas are paper: force white (no speckles).
        Imgproc.threshold(n, mask, 209.0, 255.0, Imgproc.THRESH_BINARY)
        out.setTo(Scalar(255.0), mask)
        // Very dark areas are ink: keep filled shapes solid.
        Imgproc.threshold(n, mask, 90.0, 255.0, Imgproc.THRESH_BINARY_INV)
        out.setTo(Scalar(0.0), mask)
        mask.release(); n.release()
        return out
    }
}
