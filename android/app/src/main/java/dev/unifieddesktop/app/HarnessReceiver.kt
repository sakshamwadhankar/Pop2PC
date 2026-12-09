package dev.unifieddesktop.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Headless action channel for the debug harness. Unlike the activity intent
 * (which needs the activity to be resumed) a manifest broadcast always reaches
 * the app process, so its flows can be driven with:
 *
 *   adb shell am broadcast -n dev.unifieddesktop.app/.HarnessReceiver --es phase4x <action>
 *
 * The actions it accepts are phase11x, phase7x, phase4x and phase10x; each one
 * funnels into its own dispatcher (Phase4Dispatch.runX() and friends), so
 * /proc/<pid>/exe and log evidence stay identical to the activity path.
 */
class HarnessReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val p11 = intent.getStringExtra("phase11x")
        if (p11 != null) {
            when {
                p11 == "link-start" -> {
                    ctx.startForegroundService(
                        Intent(ctx, Phase4LinkService::class.java).setAction(Phase4LinkService.ACTION_START)
                    )
                    android.util.Log.i("Phase11", "P11LINK start requested")
                }
                p11 == "link-stop" -> {
                    ctx.startService(
                        Intent(ctx, Phase4LinkService::class.java).setAction(Phase4LinkService.ACTION_STOP)
                    )
                    android.util.Log.i("Phase11", "P11LINK stop requested")
                }
                p11.startsWith("clip-set:") -> Phase11Clip.setLocal(ctx, p11.removePrefix("clip-set:"))
                p11 == "clip-show" -> Phase11Clip.showLocal(ctx)
                p11.startsWith("files-send:") -> {
                    val f = java.io.File(p11.removePrefix("files-send:"))
                    android.util.Log.i("Phase11", "P11FILE send ${f.name} -> ${Phase11Files.sendToPc(f)}")
                }
                else -> android.util.Log.i("Phase11", "unknown $p11")
            }
            return
        }
        val p7 = intent.getStringExtra("phase7x")
        if (p7 != null) {
            P7Log.say(ctx.applicationContext, "BROADCAST phase7x $p7")
            Phase7Dispatch.runX(ctx.applicationContext, p7)
            return
        }
        val p4 = intent.getStringExtra("phase4x")
        if (p4 != null) {
            android.util.Log.i("Phase4", "BROADCAST $p4")
            Phase4Dispatch.runX(ctx.applicationContext, p4)
            return
        }
        val p10 = intent.getStringExtra("phase10x")
        if (p10 != null) {
            Phase10Dispatch.runX(ctx.applicationContext, p10)
            return
        }
    }
}
