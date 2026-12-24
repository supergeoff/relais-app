package top.supergeoff.relais

import android.app.Application
import android.content.Context

class App : Application() {
    val settings by lazy { Settings(getSharedPreferences("relais", Context.MODE_PRIVATE)) }
}

val Context.settings get() = (applicationContext as App).settings
