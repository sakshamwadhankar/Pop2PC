package dev.unifieddesktop.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * B-168: the license texts and the NOTICE file that ship inside the APK
 * (assets/licenses/). The files are read from the app module the same way CatalogPickerTest
 * reads the catalog, so the test fails if a text is missing, empty or loses a component.
 */
class LicenceAssetsTest {

    private fun licencesDir(): File = listOf(
        File("src/main/assets/licenses"),
        File("app/src/main/assets/licenses"),
    ).firstOrNull { it.isDirectory }
        ?: error("assets/licenses not found from ${File(".").absolutePath}")

    private fun text(name: String): String {
        val f = File(licencesDir(), name)
        assertTrue("$name is missing", f.isFile)
        return f.readText()
    }

    /** Every component THIRD_PARTY.md lists as shipped inside the APK. */
    private val shippedComponents = listOf(
        "GeckoView",
        "liblgpllibs.so",
        "androidx.media",
        "kotlin-stdlib",
        "Blacks-BlackBox",
        "BlackReflection",
        "Dobby",
        "xDL",
        "FreeReflection",
        "toml4j",
        "Gson",
        "appcompat",
        "material",
        "media3",
        "kotlinx-coroutines-core",
        "org.jetbrains:annotations",
        "jspecify",
    )

    @Test
    fun requiredTextsExistAndAreNotEmpty() {
        val required = listOf(
            "Apache-2.0.txt",
            "MPL-2.0.txt",
            "LGPL-2.1.txt",
            "LGPL-3.0.txt",
            "GPL-3.0.txt",
            "NOTICE.txt",
        )
        for (name in required) {
            val f = File(licencesDir(), name)
            assertTrue("$name is missing", f.isFile)
            assertTrue("$name is empty", f.length() > 0)
            assertTrue("$name is over 1 MB", f.length() < 1_000_000)
        }
    }

    @Test
    fun mitTextsCarryTheirCopyrightLine() {
        // Each MIT text must be the project's own LICENSE, so it names that copyright holder.
        for ((file, holder) in listOf(
            "MIT-xDL.txt" to "Copyright (c) 2020-2024 HexHacking Team",
            "MIT-FreeReflection.txt" to "Copyright (c) 2018 weishu",
            "MIT-toml4j.txt" to "Copyright (c) 2013-2015 Moandji Ezana",
        )) {
            val body = text(file)
            assertTrue("$file does not name $holder", body.contains(holder))
            assertTrue("$file lacks the MIT grant", body.contains("Permission is hereby granted"))
        }
    }

    @Test
    fun licenseTextsAreTheRealTexts() {
        assertTrue(text("Apache-2.0.txt").contains("Apache License"))
        assertTrue(text("Apache-2.0.txt").contains("Version 2.0, January 2004"))
        assertTrue(text("MPL-2.0.txt").contains("Mozilla Public License Version 2.0"))
        assertTrue(text("LGPL-2.1.txt").contains("GNU LESSER GENERAL PUBLIC LICENSE"))
        assertTrue(text("LGPL-2.1.txt").contains("Version 2.1, February 1999"))
        assertTrue(text("LGPL-3.0.txt").contains("GNU LESSER GENERAL PUBLIC LICENSE"))
        assertTrue(text("LGPL-3.0.txt").contains("Version 3, 29 June 2007"))
        // LGPL-3.0 is written as a set of additions to GPL-3.0, so both must ship.
        assertTrue(text("GPL-3.0.txt").contains("GNU GENERAL PUBLIC LICENSE"))
        assertTrue(text("GPL-3.0.txt").contains("Version 3, 29 June 2007"))
    }

    @Test
    fun noticeNamesEveryShippedComponent() {
        val notice = text("NOTICE.txt")
        assertFalse("NOTICE.txt is trivial", notice.length < 2000)
        for (component in shippedComponents) {
            assertTrue("NOTICE.txt does not name $component", notice.contains(component))
        }
        // The licence names each component ships under must be there too.
        for (license in listOf("MPL-2.0", "LGPL-2.1", "LGPL-3.0", "Apache-2.0", "MIT")) {
            assertTrue("NOTICE.txt never mentions $license", notice.contains(license))
        }
        // GeckoView and liblgpllibs.so must carry the source link.
        assertEquals(
            2,
            Regex(Regex.escape("https://hg.mozilla.org/releases/mozilla-release"))
                .findAll(notice).count(),
        )
    }

    @Test
    fun noticeShipsSourcesForEveryComponent() {
        val notice = text("NOTICE.txt")
        val blocks = notice.split(Regex("(?m)^-{10,}$")).drop(1)
        assertEquals("one block per shipped component", shippedComponents.size, blocks.size)
        for (block in blocks) {
            assertTrue("a NOTICE block has no Source line", block.contains("   Source: "))
            assertTrue("a NOTICE block has no License line", block.contains("   License: "))
        }
    }

    @Test
    fun licenceRowsListNoticeFirstThenTheRest() {
        val names = listOf(
            "MIT-toml4j.txt",
            "Apache-2.0.txt",
            "NOTICE.txt",
            "GPL-3.0.txt",
            "MIT-xDL.txt",
        )
        assertEquals(
            listOf("NOTICE.txt", "Apache-2.0.txt", "GPL-3.0.txt", "MIT-toml4j.txt", "MIT-xDL.txt"),
            licenceRows(names),
        )
        // Case does not matter for the ordering, and no file is listed twice.
        assertEquals(
            listOf("NOTICE.txt", "apache-2.0.txt"),
            licenceRows(listOf("apache-2.0.txt", "NOTICE.txt", "apache-2.0.txt")),
        )
    }

    @Test
    fun licenceRowsDropDirectoriesAndJunk() {
        assertEquals(
            listOf("NOTICE.txt"),
            licenceRows(listOf("NOTICE.txt", "", "  ", "sub/dir.txt", "..\\evil.txt", "README.md")),
        )
        assertEquals(emptyList<String>(), licenceRows(emptyList()))
    }

    @Test
    fun licenceRowsCoverTheShippedAssetFolder() {
        val onDisk = licencesDir().list()?.toList().orEmpty()
        val rows = licenceRows(onDisk)
        assertTrue("assets/licenses is empty", onDisk.isNotEmpty())
        assertEquals("every asset file is listed", onDisk.size, rows.size)
        assertEquals("NOTICE.txt", rows.first())
        for (name in onDisk) {
            assertTrue("$name is not in the dialog", rows.contains(name))
        }
    }

    @Test
    fun licenceTitlesAreReadable() {
        assertEquals("Components and notices", licenceTitle("NOTICE.txt"))
        assertEquals("Apache License 2.0", licenceTitle("Apache-2.0.txt"))
        assertEquals("Mozilla Public License 2.0", licenceTitle("MPL-2.0.txt"))
        assertEquals("GNU Lesser GPL 2.1", licenceTitle("LGPL-2.1.txt"))
        assertEquals("GNU Lesser GPL 3.0", licenceTitle("LGPL-3.0.txt"))
        assertEquals("GNU GPL 3.0", licenceTitle("GPL-3.0.txt"))
        assertEquals("MIT License: xDL", licenceTitle("MIT-xDL.txt"))
        assertEquals("MIT License: FreeReflection", licenceTitle("MIT-FreeReflection.txt"))
        assertEquals("MIT License: toml4j", licenceTitle("MIT-toml4j.txt"))
        // An unknown file still gets a label instead of crashing the dialog.
        assertEquals("SOME-1.0", licenceTitle("SOME-1.0.txt"))
    }
}
