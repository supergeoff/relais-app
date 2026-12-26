package top.supergeoff.relais.ui

import android.os.Bundle

enum class Sheet { MODEL, DEVICE }

/** The page shown, kept through a rotation and a restart of the process. Back goes home, then leaves. */
class Navigator(saved: Bundle?) {
    var page = Page.entries.firstOrNull { it.name == saved?.getString("page") } ?: Page.HOME
        private set

    /** The list of choices open over the page. */
    var sheet = Sheet.entries.firstOrNull { it.name == saved?.getString("sheet") }

    fun go(to: Page) {
        page = to
        sheet = null
    }

    fun save(out: Bundle) {
        out.putString("page", page.name)
        out.putString("sheet", sheet?.name)
    }
}
