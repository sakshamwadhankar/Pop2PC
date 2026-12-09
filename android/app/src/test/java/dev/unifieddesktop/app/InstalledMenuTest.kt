package dev.unifieddesktop.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * B-083: the start menu's installed-app section is derived only from real install records and
 * the live catalog. Two properties: a record whose catalog entry is gone gets no row, and no
 * row can ever name an app the catalog does not hold.
 */
class InstalledMenuTest {

    private fun webApp(id: String) = CatalogApp(
        id = id,
        name = id.replaceFirstChar { it.uppercase() },
        versions = listOf(CatalogVersion("web", "web", "Works", fetch = "https://example.com")),
    )

    @Test
    fun aRecordWhoseCatalogEntryIsGoneGetsNoRow() {
        val catalog = listOf(webApp("excalidraw"), webApp("photopea"))
        val installed = mapOf(
            "notepadpp" to InstalledApp(version = "8.9.8.1"),
            "excalidraw" to InstalledApp(version = "web"),
        )
        val rows = InstalledMenu.rows(installed, catalog)
        assertTrue(
            "no row may name an app the catalog does not hold",
            rows.none { it.appId == "notepadpp" },
        )
        assertTrue(
            "every row must come from the catalog, got ${rows.map { it.appId }}",
            rows.all { it.appId == "excalidraw" || it.appId == "photopea" },
        )
        assertEquals(listOf("excalidraw"), rows.map { it.appId })
    }

    @Test
    fun everyRowBelongsToTheCatalog() {
        val catalogIds = ('a'..'j').map { it.toString() } + "notepadpp"
        val installedIds = ('a'..'p').map { it.toString() } + "notepadpp"
        val versions = listOf("", "1.0")
        for (iteration in 0 until 200) {
            val seed = 1000L + iteration
            val rnd = Random(seed)

            val catalog = mutableListOf<CatalogApp>()
            val wanted = rnd.nextInt(7) // 0..6 apps
            repeat(wanted) {
                val id = catalogIds[rnd.nextInt(catalogIds.size)]
                if (catalog.none { it.id == id }) catalog.add(webApp(id))
            }

            val installed = mutableMapOf<String, InstalledApp>()
            repeat(rnd.nextInt(9)) { // 0..8 records
                val id = installedIds[rnd.nextInt(installedIds.size)]
                installed[id] = InstalledApp(version = versions[rnd.nextInt(versions.size)])
            }

            val rows = InstalledMenu.rows(installed, catalog)
            val ids = catalog.map { it.id }.toSet()
            val bad = rows.filter { it.appId !in ids }
            assertTrue(
                "seed=$seed catalog=${catalog.map { it.id }} installed=${installed.keys} " +
                    "left the catalog: ${bad.map { it.appId }}",
                bad.isEmpty(),
            )
        }
    }
}
