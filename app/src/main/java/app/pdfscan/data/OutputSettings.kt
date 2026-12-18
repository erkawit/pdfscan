package app.pdfscan.data

import android.content.Context
import android.content.SharedPreferences

/** Export settings shared by the image renderer and the PDF writer (resolution and PDF type). */
object OutputSettings {
    private lateinit var prefs: SharedPreferences

    fun init(ctx: Context) {
        prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    }

    var dpi: Int
        get() = Dpi.clamp(prefs.getInt("dpi", Dpi.DEFAULT))
        set(v) = prefs.edit().putInt("dpi", Dpi.clamp(v)).apply()

    var pdfType: PdfType
        get() = PdfType.parse(prefs.getString("pdfType", null))
        set(v) = prefs.edit().putString("pdfType", v.name).apply()
}
