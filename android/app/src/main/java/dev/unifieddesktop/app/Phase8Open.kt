package dev.unifieddesktop.app

/**
 * One launch decision. Pure data, so the App Center and the start menu use the same route
 * (B-083) and the route itself is unit-tested without Android.
 */
data class OpenTarget(
    val action: String,
    val title: String,
    val url: String = "",
    val guest: String = "",
    val catalogId: String = "",
)

object OpenRoute {

    /** The window/URL decision for [app] at [v]; "none" when the catalog has no opener. */
    fun of(app: CatalogApp, v: CatalogVersion): OpenTarget {
        val guest = v.packageName.ifEmpty { app.packageName }
        return when (app.open) {
            "files" -> OpenTarget("files", "Files")
            "browser" -> OpenTarget("browser", "Browser", url = v.fetch)
            "settings" -> OpenTarget("settings", "Settings")
            "android" -> OpenTarget(
                "android", "Android app", url = v.fetch, guest = guest, catalogId = app.id,
            )
            else -> OpenTarget("none", app.name)
        }
    }
}

/**
 * B-092: an Android catalog package that is not on the phone must never get a guest window.
 * Its only honest target is the official Play page in the Browser; the owner installs it.
 */
object AndroidOpen {
    private const val PLAY = "https://play.google.com/store/apps/details?id="

    fun playUrl(t: OpenTarget): String =
        if (t.url.startsWith("https://play.google.com/")) t.url else PLAY + t.guest

    fun browserFallback(t: OpenTarget): OpenTarget =
        t.copy(action = "browser", title = "Browser", url = playUrl(t))
}

/** D14: one first-run desktop shortcut. [app] is a [ShellRoot.App] name. */
data class DesktopShortcut(val id: String, val label: String, val app: String)

/**
 * D14: the first-run card's three shortcuts and their user removals. Pure so the visible
 * set and persistence key are unit-tested without a desktop.
 */
object DesktopShortcuts {
    val ALL = listOf(
        DesktopShortcut("files", "Files", "FILES"),
        DesktopShortcut("browser", "Browser", "BROWSER"),
        DesktopShortcut("appcenter", "App Center", "APPCENTER"),
    )

    fun visible(removed: Set<String>): List<DesktopShortcut> =
        ALL.filterNot { it.id in removed }

    fun remove(removed: Set<String>, id: String): Set<String> =
        if (ALL.none { it.id == id }) removed else removed + id
}

/**
 * D12: the exact user-facing toast lines. One place so the clipboard, file, battery and
 * link paths cannot drift, and the copy is unit-tested.
 */
object Toasts {
    const val COPIED = "Copied"
    const val LINK_LOST = "Connection lost, reconnecting..."
    const val SHORTCUT_REMOVED = "Shortcut removed"

    fun fileReceived(name: String): String = "File received: $name"

    fun batteryLow(percent: Int): String =
        "Phone battery low (${percent.coerceIn(0, 100)}%)"
}

/** One installed app that the start menu offers. */
data class MenuRow(val appId: String, val label: String, val kind: String, val version: String)

/**
 * B-083: the start menu's installed-app section, derived only from real install/import
 * records. An uninstall clears the record, so the row disappears in the same change.
 */
object InstalledMenu {
    fun rows(installed: Map<String, InstalledApp>, apps: List<CatalogApp>): List<MenuRow> =
        apps.mapNotNull { app ->
            val rec = installed[app.id] ?: return@mapNotNull null
            if (rec.isEmpty()) return@mapNotNull null
            MenuRow(app.id, app.name, app.open, rec.version)
        }
}
