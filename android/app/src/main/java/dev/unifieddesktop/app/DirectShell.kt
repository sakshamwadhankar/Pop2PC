package dev.unifieddesktop.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.HardwareRenderer
import android.graphics.RenderNode
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.View
import android.view.ViewGroup

/**
 * B-179 Part 2 (debug only): draw the REAL shell view tree straight into the encoder's input
 * surface, while the Presentation keeps owning focus, the IME and input dispatch.
 *
 * Public APIs only: a [RenderNode] records `shell.draw(canvas)`, and one
 * [HardwareRenderer] submits it. Draws happen on the UI thread (the shell's thread) when:
 *  - an input event was just dispatched (the caller asks for a key draw), and
 *  - the shell invalidates itself (its ViewTreeObserver.OnDrawListener), coalesced so a burst
 *    of invalidations makes at most one extra frame.
 * There is no per-vsync timer: a still shell submits nothing.
 */
class DirectShellRenderer(
    private val shell: View,
    private val surface: Surface,
    private val width: Int,
    private val height: Int,
    private val onKeyDraw: (Long) -> Unit,
    private val onFrameDrawn: (Long) -> Unit,
    private val dispatchStamp: () -> Long = { 0L },
    private val say: (String) -> Unit = {},
) {
    companion object {
        const val TAG = "Phase5"
    }

    private val handler = Handler(Looper.getMainLooper())
    private val root = RenderNode("directshell")
    private var renderer: HardwareRenderer? = null
    @Volatile private var running = true
    /** A draw is already queued on the UI thread (coalesces invalidations). */
    private var posted = false

    @Volatile var frames = 0
        private set

    /** Wall time of the last submit, from before the record to after syncAndDraw. */
    @Volatile var lastDrawUs = 0L
        private set

    /** B-179 follow-up: where each draw spends its time (phone microseconds). */
    @Volatile var lastRecUs = 0L
        private set
    @Volatile var lastPrepUs = 0L
        private set
    @Volatile var lastSyncUs = 0L
        private set
    @Volatile var lastKeyDrawUs = 0L
        private set
    @Volatile var lastKeyDispatchUs = -1L
        private set
    @Volatile var lastKeyRecUs = 0L
        private set
    @Volatile var lastKeyPrepUs = 0L
        private set
    @Volatile var lastKeySyncUs = 0L
        private set

    /** How many key draws took the inline UI-thread path and how many were posted. */
    @Volatile var keyInline = 0
        private set
    @Volatile var keyPosted = 0
        private set
    private var keyDrawLogged = 0

    /** B-179 diagnostic: ticks of the once-per-second check. */
    private var diagTicks = 0
    private val diagTask = object : Runnable {
        override fun run() {
            if (!running) return
            try { diagnose(++diagTicks) } catch (t: Throwable) {
                Log.e(TAG, "directshell diag failed", t)
            }
            handler.postDelayed(this, 1000)
        }
    }
    private val bgColor = 0xFF00FF00.toInt()

    fun start() = handler.post {
        try {
            root.setPosition(0, 0, width, height)
            val r = HardwareRenderer()
            r.setSurface(surface)
            r.setContentRoot(root)
            renderer = r
            // Any shell invalidation (menu opening, text cursor, toast) draws one frame.
            shell.viewTreeObserver.addOnDrawListener { requestDraw() }
            say("P5 directshell ready ${width}x$height")
            Log.i(TAG, "directshell ready ${width}x$height")
        } catch (t: Throwable) {
            Log.e(TAG, "directshell init failed", t)
        }
        draw(notifyProbe = false)
        handler.postDelayed(diagTask, 1000)
    }

    /**
     * B-179 steps 2 and 3: log the view tree basics and, when `shelldiag` is on, draw the
     * shell into a software Bitmap and count the pixels that differ from the fill colour.
     * If the Bitmap has content but the encoded frame does not, the second HardwareRenderer
     * (or drawing an attached view's RenderNodes into another RenderNode) is the cause.
     */
    private fun diagnose(n: Int) {
        if (n <= 2) {
            val kids = (shell as? ViewGroup)?.childCount ?: -1
            say("P5 directshell diag#$n attached=${shell.isAttachedToWindow} " +
                "size=${shell.width}x${shell.height} want=${width}x$height " +
                "hw=${shell.isHardwareAccelerated} children=$kids " +
                "rootList=${root.hasDisplayList()} frames=$frames lastDrawUs=$lastDrawUs " +
                "keyInline=$keyInline keyPosted=$keyPosted lastRecUs=$lastRecUs " +
                "lastPrepUs=$lastPrepUs lastSyncUs=$lastSyncUs")
        }
        if (!Phase12Tuning.shellDiag) return
        val t0 = System.nanoTime() / 1000
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        var diff = 0
        var barDiff = 0
        var sample = 0
        try {
            val c = Canvas(bmp)
            c.drawColor(bgColor)
            shell.draw(c)
            val row = IntArray(width)
            val barTop = height - 120
            for (y in 0 until height) {
                bmp.getPixels(row, 0, width, 0, y, width, 1)
                for (x in 0 until width) {
                    val p = row[x]
                    if (p != bgColor) {
                        diff++
                        if (y >= barTop) barDiff++
                        if (sample == 0) sample = p
                    }
                }
            }
        } finally {
            bmp.recycle()
        }
        val ms = (System.nanoTime() / 1000 - t0) / 1000.0
        say("P5 directshell diag#$n sw=${width}x$height diff=$diff bar=$barDiff " +
            "sample=${Integer.toHexString(sample)} ms=${"%.1f".format(ms)}")
    }

    /**
     * Draw after an input event, with the probe stamp taken just before the submit.
     * Called on the UI thread right after the shell handled the event, so it draws inline:
     * a posted message would wait behind the view tree's traversal sync barrier until the
     * next vsync (measured dispatch>drawn 14 ms with the post, vs under 1 ms inline).
     */
    fun inputDraw() {
        if (!running) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            keyInline++
            draw(notifyProbe = true)
        } else {
            keyPosted++
            handler.post { draw(notifyProbe = true) }
        }
    }

    /** Coalesced redraw for an invalidation or an encoder keep-alive. */
    fun requestDraw() {
        if (!running || posted) return
        posted = true
        handler.post {
            posted = false
            draw(notifyProbe = false)
        }
    }

    private fun draw(notifyProbe: Boolean) {
        val r = renderer ?: return
        val t0 = System.nanoTime() / 1000
        try {
            val c = root.beginRecording(width, height)
            try {
                shell.draw(c)
            } finally {
                root.endRecording()
            }
            val tRec = System.nanoTime() / 1000
            val req = r.createRenderRequest()
            val t = System.nanoTime() / 1000
            if (notifyProbe) onKeyDraw(t)
            req.syncAndDraw()
            val done = System.nanoTime() / 1000
            frames++
            lastDrawUs = done - t0
            lastRecUs = tRec - t0
            lastPrepUs = t - tRec
            lastSyncUs = done - t
            if (notifyProbe) {
                lastKeyDrawUs = t
                lastKeyRecUs = tRec - t0
                lastKeyPrepUs = t - tRec
                lastKeySyncUs = done - t
                val dUs = dispatchStamp()
                lastKeyDispatchUs = if (dUs > 0) t0 - dUs else -1L
                logKeyDraw()
            }
            onFrameDrawn(done)
        } catch (t: Throwable) {
            Log.e(TAG, "directshell draw failed", t)
        }
    }

    /**
     * B-179 follow-up: one line per key draw. It records the path (inline or posted), the
     * dispatch/record/prepare/sync times, and what the tree holds at draw time: the model
     * text, the focused EditText's current layout text, and the probe chip's flash state.
     */
    private fun logKeyDraw() {
        if (keyDrawLogged >= 200) return
        keyDrawLogged++
        val s = (shell as? ShellRoot)?.debugFrameState() ?: "shell=?"
        val line = "P5 directshell keydraw n=$keyDrawLogged inline=$keyInline posted=$keyPosted " +
            "keyUs=$lastKeyDispatchUs recUs=$lastKeyRecUs prepUs=$lastKeyPrepUs " +
            "syncUs=$lastKeySyncUs $s"
        say(line)
        Log.i(TAG, line)
    }

    fun stop() {
        running = false
        handler.removeCallbacks(diagTask)
        handler.post {
            try { renderer?.destroy() } catch (_: Throwable) {}
            renderer = null
        }
    }
}
