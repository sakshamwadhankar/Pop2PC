package dev.unifieddesktop.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

/**
 * The installed-app store (B-083/B-086): the old `id -> "version"` format still reads, and a
 * recorded MSI product code survives version updates until the record is cleared. Moved out of
 * InstallersTest.kt during the 2026-12-09 cleanup.
 */
class InstalledStoreTest {

    private fun tempDir(name: String): File =
        File(System.getProperty("java.io.tmpdir"), "ud-installers-$name-${System.nanoTime()}")
            .apply { mkdirs() }

    @Test
    fun installedStoreReadsOldStringsAndKeepsProductCodeAcrossVersionUpdates() {
        val dir = tempDir("store")
        val f = File(dir, "installed.json")
        f.writeText("""{"sevenzip":"26.04"}""")
        val old = InstalledStore.read(f)
        assertEquals("26.04", old["sevenzip"]!!.version)
        assertEquals("", old["sevenzip"]!!.productCode)

        InstalledStore.record(f, "notepadpp", "8.9.8.1", "{8A25392D-C5D2-4E79-A5DE-5D3A0D6B0C3E}")
        InstalledStore.record(f, "notepadpp", "8.9.8.1")
        assertEquals(
            "{8A25392D-C5D2-4E79-A5DE-5D3A0D6B0C3E}",
            InstalledStore.read(f)["notepadpp"]!!.productCode,
        )
        InstalledStore.record(f, "notepadpp", "9.0")
        val updated = InstalledStore.read(f)["notepadpp"]!!
        assertEquals("9.0", updated.version)
        assertEquals("{8A25392D-C5D2-4E79-A5DE-5D3A0D6B0C3E}", updated.productCode)

        InstalledStore.clear(f, "notepadpp")
        assertNull(InstalledStore.read(f)["notepadpp"])
        assertEquals("26.04", InstalledStore.read(f)["sevenzip"]!!.version)
    }
}
