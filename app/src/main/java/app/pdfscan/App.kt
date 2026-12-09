package app.pdfscan

import android.app.Application
import app.pdfscan.data.DocStore
import app.pdfscan.imaging.Scanner

class App : Application() {
    lateinit var store: DocStore
        private set

    override fun onCreate() {
        super.onCreate()
        Scanner.init()
        store = DocStore(this)
    }
}
