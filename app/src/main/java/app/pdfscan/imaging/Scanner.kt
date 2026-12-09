package app.pdfscan.imaging

import android.util.Log
import androidx.exifinterface.media.ExifInterface
import app.pdfscan.data.Filter
import app.pdfscan.data.Page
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
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** All image processing: edge detection, perspective correction, border trimming and filters. */
object Scanner {
    private const val TAG = "Scanner"

    /** Long side of rendered pages: A4 at 300 dpi. */
    const val MAX_OUTPUT_SIDE = 3508.0

    /** Long side kept for originals. */
    const val MAX_ORIGINAL_SIDE = 4200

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

    /**
     * Sharpens a rough quad: for each side, fits a straight line to the paper's edge pixels
     * near it at ~1600 px, then intersects neighbouring lines to get precise corners.
     */
    fun refine(gray: Mat, q: List<Float>): List<Float> {
        val s = min(1.0, 1600.0 / max(gray.cols(), gray.rows()))
        val g = Mat()
        if (s < 1.0) Imgproc.resize(gray, g, Size(), s, s, Imgproc.INTER_AREA) else gray.copyTo(g)
        val edges = Mat()
        Imgproc.GaussianBlur(g, edges, Size(5.0, 5.0), 0.0)
        Imgproc.Canny(edges, edges, 30.0, 90.0)
        val w = g.cols()
        val h = g.rows()
        g.release()
        val pts = List(4) { Point(q[2 * it].toDouble() * (w - 1), q[2 * it + 1].toDouble() * (h - 1)) }
        val band = max(6.0, max(w, h) * 0.012)
        val lines = arrayOfNulls<DoubleArray>(4)
        val mask = Mat.zeros(h, w, CvType.CV_8UC1)
        val sel = Mat()
        val nz = Mat()
        val nzf = Mat()
        val line = Mat()
        for (i in 0 until 4) {
            val a = pts[i]
            val b = pts[(i + 1) % 4]
            val len = dist(a, b)
            if (len < 20) continue
            val a2 = Point(a.x + (b.x - a.x) * 0.08, a.y + (b.y - a.y) * 0.08)
            val b2 = Point(a.x + (b.x - a.x) * 0.92, a.y + (b.y - a.y) * 0.92)
            mask.setTo(Scalar(0.0))
            Imgproc.line(mask, a2, b2, Scalar(255.0), (2 * band).roundToInt())
            Core.bitwise_and(edges, mask, sel)
            Core.findNonZero(sel, nz)
            if (nz.rows() < len * 0.3) continue
            nz.convertTo(nzf, CvType.CV_32F)
            Imgproc.fitLine(nzf, line, Imgproc.DIST_HUBER, 0.0, 0.01, 0.01)
            lines[i] = doubleArrayOf(line.get(0, 0)[0], line.get(1, 0)[0], line.get(2, 0)[0], line.get(3, 0)[0])
        }
        mask.release(); sel.release(); nz.release(); nzf.release(); line.release(); edges.release()

        val out = ArrayList<Float>(8)
        for (i in 0 until 4) {
            val l1 = lines[(i + 3) % 4] // side ending at corner i
            val l2 = lines[i] // side starting at corner i
            var p = pts[i]
            if (l1 != null && l2 != null) {
                val cross = l1[0] * l2[1] - l1[1] * l2[0]
                if (abs(cross) > 1e-6) {
                    val t = ((l2[2] - l1[2]) * l2[1] - (l2[3] - l1[3]) * l2[0]) / cross
                    val c = Point(l1[2] + t * l1[0], l1[3] + t * l1[1])
                    if (dist(c, p) < band * 3) p = c
                }
            }
            out += (p.x / (w - 1)).toFloat().coerceIn(0f, 1f)
            out += (p.y / (h - 1)).toFloat().coerceIn(0f, 1f)
        }
        return out
    }

    private fun findQuad(bin: Mat, imgArea: Double, hull: Boolean): Array<Point>? {
        val contours = ArrayList<MatOfPoint>()
        val hier = Mat()
        Imgproc.findContours(bin, contours, hier, Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)
        hier.release()
        var best: Array<Point>? = null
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
                }
                mp.release()
            }
            c2f.release(); approx.release(); c.release()
        }
        return best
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
    fun normalizeOriginal(path: String) {
        val orientation = try {
            ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val src = Imgcodecs.imread(path, Imgcodecs.IMREAD_COLOR or Imgcodecs.IMREAD_IGNORE_ORIENTATION)
        if (src.empty()) return
        val needsRotate = orientation != ExifInterface.ORIENTATION_NORMAL &&
            orientation != ExifInterface.ORIENTATION_UNDEFINED
        val needsResize = max(src.cols(), src.rows()) > MAX_ORIGINAL_SIDE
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
        m = limit(m, MAX_ORIGINAL_SIDE.toDouble())
        Imgcodecs.imwrite(path, m, MatOfInt(Imgcodecs.IMWRITE_JPEG_QUALITY, 95))
        m.release()
    }

    // ------------------------------------------------------------------ rendering

    /** Renders a page from its original image into a JPEG at outPath. */
    fun render(origPath: String, page: Page, outPath: String) {
        val src = Imgcodecs.imread(origPath, Imgcodecs.IMREAD_COLOR or Imgcodecs.IMREAD_IGNORE_ORIENTATION)
        require(!src.empty()) { "อ่านภาพต้นฉบับไม่ได้" }
        val crop = !isFull(page.corners)
        var m = if (crop) warp(src, page.corners!!, MAX_OUTPUT_SIDE, page.paper == Paper.A4) else limit(src, MAX_OUTPUT_SIDE)
        if (crop) m = trimEdges(m)
        m = rotate(m, page.rotation)
        val out = when (page.filter) {
            Filter.ORIGINAL -> m
            Filter.COLOR -> color(m)
            Filter.GRAY -> gray(m)
            Filter.BW -> bw(m)
        }
        val q = if (page.filter == Filter.BW) 85 else 90
        Imgcodecs.imwrite(outPath, out, MatOfInt(Imgcodecs.IMWRITE_JPEG_QUALITY, q))
        out.release()
    }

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

    const val A4_RATIO = 1.41421356

    private fun warp(src: Mat, c: List<Float>, maxSide: Double, a4: Boolean): Mat {
        val w = (src.cols() - 1).toDouble()
        val h = (src.rows() - 1).toDouble()
        val p = List(4) { Point(c[2 * it] * w, c[2 * it + 1] * h) }
        var ow = max(dist(p[0], p[1]), dist(p[3], p[2]))
        var oh = max(dist(p[0], p[3]), dist(p[1], p[2]))
        if (a4) {
            // Paper is A4: keep the long side, set the short side to exactly long / sqrt(2).
            if (oh >= ow) ow = oh / A4_RATIO else oh = ow / A4_RATIO
        }
        val s = min(1.0, maxSide / max(ow, oh))
        ow *= s; oh *= s
        val dw = max(16.0, ow.roundToInt().toDouble())
        val dh = max(16.0, oh.roundToInt().toDouble())
        val srcM = MatOfPoint2f(p[0], p[1], p[2], p[3])
        val dstM = MatOfPoint2f(Point(0.0, 0.0), Point(dw - 1, 0.0), Point(dw - 1, dh - 1), Point(0.0, dh - 1))
        val t = Imgproc.getPerspectiveTransform(srcM, dstM)
        val out = Mat()
        Imgproc.warpPerspective(src, out, t, Size(dw, dh), Imgproc.INTER_CUBIC, Core.BORDER_REPLICATE)
        srcM.release(); dstM.release(); t.release(); src.release()
        return out
    }

    /**
     * Removes dark bands (table/background) left along the page edges after cropping,
     * so pages never get black borders. Always shaves a hair-thin margin too.
     */
    private fun trimEdges(m: Mat): Mat {
        val g = Mat()
        Imgproc.cvtColor(m, g, Imgproc.COLOR_BGR2GRAY)
        val f = 0.25
        val sg = Mat()
        Imgproc.resize(g, sg, Size(), f, f, Imgproc.INTER_AREA)
        g.release()
        val sw = sg.cols()
        val sh = sg.rows()
        if (sw < 20 || sh < 20) {
            sg.release(); return m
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
        if (nw < W * 0.8 || nh < H * 0.8) return m
        val out = Mat(m, Rect(left, top, nw, nh)).clone()
        m.release()
        return out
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

    private fun sharpen(m: Mat, amount: Double, sigma: Double) {
        val b = Mat()
        Imgproc.GaussianBlur(m, b, Size(0.0, 0.0), sigma)
        Core.addWeighted(m, 1 + amount, b, -amount, 0.0, m)
        b.release()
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
        sharpen(out, 0.5, 1.0)
        return out
    }

    private fun gray(m: Mat): Mat {
        val g = Mat()
        Imgproc.cvtColor(m, g, Imgproc.COLOR_BGR2GRAY)
        m.release()
        val n = normalize(g, 250.0)
        g.release()
        n.convertTo(n, -1, 1.12, -20.0)
        sharpen(n, 0.6, 1.0)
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
