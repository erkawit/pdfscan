package app.pdfscan.imaging

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.util.LruCache
import androidx.exifinterface.media.ExifInterface
import java.io.File
import kotlin.math.max

object Images {
    private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 6).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    /** Decodes a file downsampled so its long side is about maxSide (cached). */
    fun load(file: File, maxSide: Int): Bitmap? {
        if (!file.exists()) return null
        val key = "${file.path}#$maxSide#${file.lastModified()}"
        cache.get(key)?.let { return it }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, o)
        if (o.outWidth <= 0) return null
        var s = 1
        while (max(o.outWidth, o.outHeight) / (s * 2) >= maxSide) s *= 2
        val bm = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = s }) ?: return null
        // Smooth downscaling on screen: without mipmaps a full page shown small looks jagged.
        bm.setHasMipMap(true)
        cache.put(key, bm)
        return bm
    }

    /** Copies any gallery image (JPEG/PNG/HEIC...) to an upright JPEG file. */
    fun uriToJpeg(ctx: Context, uri: Uri, out: File, maxSide: Int = Scanner.originalSide()): Boolean {
        return try {
            val cr = ctx.contentResolver
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0) return false
            var s = 1
            while (max(bounds.outWidth, bounds.outHeight) / (s * 2) >= maxSide) s *= 2
            var bm = cr.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = s })
            } ?: return false
            val orientation = try {
                cr.openInputStream(uri)?.use { ExifInterface(it).rotationDegrees } ?: 0
            } catch (_: Exception) {
                0
            }
            if (orientation != 0) {
                val m = Matrix().apply { postRotate(orientation.toFloat()) }
                val r = Bitmap.createBitmap(bm, 0, 0, bm.width, bm.height, m, true)
                if (r !== bm) bm.recycle()
                bm = r
            }
            out.outputStream().use { bm.compress(Bitmap.CompressFormat.JPEG, 100, it) }
            bm.recycle()
            true
        } catch (_: Throwable) {
            false
        }
    }
}
