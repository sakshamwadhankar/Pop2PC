// Installed-app records (moved out of Installers.kt during the 2026-12-09 cleanup).
package dev.unifieddesktop.app

import android.content.Context
import org.json.JSONObject
import java.io.File

/** One installed-app record: the version, plus the MSI product code when there is one. */
data class InstalledApp(val version: String = "", val productCode: String = "") {
    fun isEmpty(): Boolean = version.isBlank() && productCode.isBlank()
}

/**
 * The installed-app store, file-backed and free of Android types so the JVM tests exercise
 * the real read/write path. The old format (id -> "version") still reads: its values carry
 * no product code, so a winget uninstall of such a record refuses truthfully.
 */
object InstalledStore {
    fun read(f: File): MutableMap<String, InstalledApp> {
        if (!f.isFile) return mutableMapOf()
        return try {
            val o = JSONObject(f.readText())
            val out = mutableMapOf<String, InstalledApp>()
            o.keys().forEach { id ->
                when (val v = o.opt(id)) {
                    is JSONObject -> out[id] = InstalledApp(
                        version = v.optString("version"),
                        productCode = v.optString("productCode"),
                    )
                    is String -> out[id] = InstalledApp(version = v)
                    else -> {}
                }
            }
            out
        } catch (_: Throwable) {
            mutableMapOf()
        }
    }

    fun write(f: File, all: Map<String, InstalledApp>) {
        val o = JSONObject()
        all.forEach { (id, rec) ->
            o.put(id, JSONObject().put("version", rec.version).put("productCode", rec.productCode))
        }
        f.parentFile?.mkdirs()
        f.writeText(o.toString())
    }

    /** Record [version]; a blank [productCode] keeps one already stored for this app. */
    fun record(f: File, id: String, version: String, productCode: String = "") {
        val all = read(f)
        val old = all[id]
        all[id] = InstalledApp(
            version = version.ifBlank { old?.version.orEmpty() },
            productCode = productCode.ifBlank { old?.productCode.orEmpty() },
        )
        write(f, all)
    }

    fun clear(f: File, id: String) {
        val all = read(f)
        all.remove(id)
        write(f, all)
    }
}

/** Installed records recorded by the App Center (one small JSON file). */
object Installed {
    fun file(ctx: Context): File = File(ctx.filesDir, "appcenter/installed.json")

    fun read(ctx: Context): MutableMap<String, InstalledApp> = InstalledStore.read(file(ctx))

    fun version(ctx: Context, id: String): String = read(ctx)[id]?.version.orEmpty()

    fun productCode(ctx: Context, id: String): String = read(ctx)[id]?.productCode.orEmpty()

    fun record(ctx: Context, id: String, version: String, productCode: String = "") {
        InstalledStore.record(file(ctx), id, version, productCode)
        P7Log.say(ctx, "APPCTR installed $id=$version productCode=${productCode.ifEmpty { "-" }}")
    }

    fun clear(ctx: Context, id: String) {
        InstalledStore.clear(file(ctx), id)
        P7Log.say(ctx, "APPCTR installed record cleared $id")
    }
}
