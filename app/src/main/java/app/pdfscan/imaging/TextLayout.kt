package app.pdfscan.imaging

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * How the text on a cropped page runs, read from the ink of letter-sized marks (borders,
 * pictures and large shapes are left out).
 *
 * skew: small tilt in degrees left after cropping; rotating the page by it (OpenCV angle,
 * counter-clockwise positive) makes the text lines exactly level. 0 when unsure.
 *
 * upright: clockwise quarter turn (0, 90, 180, 270) that puts the text the right way up.
 * Thai and Latin both carry more ink above a line's core (tone marks, upper vowels,
 * ascenders) than below it, which tells top from bottom. 0 when unsure.
 */
internal class TextLayout private constructor(val skew: Double, val upright: Int) {

    companion object {
        private const val SIDE = 1000.0
        private const val MAX_ANGLE = 5.0
        private const val STEP = 0.1

        /** Larger tilts are left alone: after cropping to the paper edges they mean no real text lines. */
        private const val MAX_FIX = 3.0

        fun of(m: Mat): TextLayout? {
            val pts = inkPoints(m) ?: return null
            val xs = pts.first
            val ys = pts.second

            // 1. Tilt: the angle at which the ink piles up into the sharpest lines.
            var bestConf = 0.0
            var bestAngle = 0.0
            for (axis in 0..1) {
                val n = (2 * MAX_ANGLE / STEP).roundToInt() + 1
                val score = DoubleArray(n)
                for (k in 0 until n) {
                    val a = Math.toRadians(-MAX_ANGLE + k * STEP)
                    score[k] = sharpness(profile(xs, ys, a, axis))
                }
                val i = score.indices.maxBy { score[it] }
                val med = score.sorted()[n / 2]
                val conf = if (med > 0) score[i] / med else 0.0
                if (conf > bestConf) {
                    bestConf = conf
                    bestAngle = -MAX_ANGLE + i * STEP
                }
            }
            val text = bestConf >= 1.4 // ink forms clear lines: there is text
            val sure = text && abs(bestAngle) <= MAX_FIX
            val skew = if (sure) bestAngle else 0.0

            // 2. Direction of the lines, then which side is up.
            val a = Math.toRadians(skew)
            val rows = profile(xs, ys, a, 0)
            val cols = profile(xs, ys, a, 1)
            val pr = peakiness(rows)
            val pc = peakiness(cols)
            var upright = 0
            if (text && max(pr, pc) >= 1.3 * min(pr, pc)) {
                val vertical = pc > pr
                val (up, down) = aboveBelow(if (vertical) cols else rows)
                if (max(up, down) >= 1.4 * max(1.0, min(up, down))) {
                    upright = when {
                        !vertical && up > down -> 0
                        !vertical -> 180
                        up > down -> 90 // tops of the letters face left
                        else -> 270
                    }
                }
            }
            return TextLayout(skew, upright)
        }

        /** Coordinates of the ink of letter-sized marks at ~1000 px, edges of the page left out. */
        private fun inkPoints(m: Mat): Pair<FloatArray, FloatArray>? {
            val g = Mat()
            when (m.channels()) {
                3 -> Imgproc.cvtColor(m, g, Imgproc.COLOR_BGR2GRAY)
                4 -> Imgproc.cvtColor(m, g, Imgproc.COLOR_BGRA2GRAY)
                else -> m.copyTo(g)
            }
            val s = SIDE / max(g.cols(), g.rows())
            if (s < 1.0) Imgproc.resize(g, g, Size(), s, s, Imgproc.INTER_AREA)
            val w = g.cols()
            val h = g.rows()
            val bg = Mat()
            Imgproc.morphologyEx(
                g, bg, Imgproc.MORPH_CLOSE,
                Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(31.0, 31.0))
            )
            val ink = Mat()
            Core.subtract(bg, g, ink)
            g.release(); bg.release()
            Imgproc.threshold(ink, ink, 40.0, 255.0, Imgproc.THRESH_BINARY)
            val labels = Mat()
            val stats = Mat()
            val cents = Mat()
            val n = Imgproc.connectedComponentsWithStats(ink, labels, stats, cents, 8, CvType.CV_32S)
            ink.release(); cents.release()
            val st = IntArray(n * 5)
            stats.get(0, 0, st)
            stats.release()
            val lim = 0.05 * max(w, h)
            val ok = BooleanArray(n) { i ->
                i > 0 && st[i * 5 + Imgproc.CC_STAT_WIDTH] < lim && st[i * 5 + Imgproc.CC_STAT_HEIGHT] < lim &&
                    st[i * 5 + Imgproc.CC_STAT_AREA] >= 3
            }
            val lab = IntArray(w * h)
            labels.get(0, 0, lab)
            labels.release()
            val mx = (w * 0.03).toInt()
            val my = (h * 0.03).toInt()
            var count = 0
            for (y in my until h - my) for (x in mx until w - mx) if (ok[lab[y * w + x]]) count++
            if (count < 300) return null
            val stride = max(1, count / 60000)
            val xs = FloatArray(count / stride + 1)
            val ys = FloatArray(xs.size)
            var k = 0
            var c = 0
            for (y in my until h - my) for (x in mx until w - mx) {
                if (!ok[lab[y * w + x]]) continue
                if (c++ % stride == 0 && k < xs.size) {
                    xs[k] = x.toFloat(); ys[k] = y.toFloat(); k++
                }
            }
            return xs.copyOf(k) to ys.copyOf(k)
        }

        /**
         * Ink histogram across the lines when the page is turned by angle a (radians):
         * axis 0 for lines running left-right, axis 1 for lines running up-down.
         */
        private fun profile(xs: FloatArray, ys: FloatArray, a: Double, axis: Int): DoubleArray {
            val c = cos(a)
            val s = sin(a)
            val v = DoubleArray(xs.size) { i ->
                if (axis == 0) ys[i] * c - xs[i] * s else xs[i] * c + ys[i] * s
            }
            var lo = Double.MAX_VALUE
            var hi = -Double.MAX_VALUE
            for (x in v) {
                if (x < lo) lo = x
                if (x > hi) hi = x
            }
            val hist = DoubleArray((hi - lo).toInt() + 1)
            for (x in v) hist[(x - lo).toInt()] += 1.0
            return hist
        }

        private fun sharpness(p: DoubleArray): Double = p.sumOf { it * it }

        private fun peakiness(p: DoubleArray): Double {
            val sum = p.sum()
            return if (sum <= 0) 0.0 else p.sumOf { it * it } * p.size / (sum * sum)
        }

        /** Ink above and below the core band of every text line (index 0 is "above"). */
        private fun aboveBelow(p: DoubleArray): Pair<Double, Double> {
            val on = max(1.0, (p.maxOrNull() ?: 0.0) * 0.03)
            var up = 0.0
            var down = 0.0
            var y = 0
            while (y < p.size) {
                if (p[y] <= on) {
                    y++; continue
                }
                val y0 = y
                while (y < p.size && p[y] > on) y++
                if (y - y0 < 4) continue
                var peak = 0.0
                for (i in y0 until y) peak = max(peak, p[i])
                var c0 = y0
                while (p[c0] < peak * 0.5) c0++
                var c1 = y - 1
                while (p[c1] < peak * 0.5) c1--
                for (i in y0 until c0) up += p[i]
                for (i in c1 + 1 until y) down += p[i]
            }
            return up to down
        }
    }
}
