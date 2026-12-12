package dev.unifieddesktop.app

import android.graphics.HardwareRenderer
import android.graphics.RenderNode
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.View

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

    fun start() = handler.post {
        try {
            root.setPosition(0, 0, width, height)
            val r = HardwareRenderer()
            r.setSurface(surface)
            r.setContentRoot(root)
            renderer = r
            // Any shell invalidation (menu opening, text cursor, toast) draws one frame.
            shell.viewTreeObserver.addOnDrawListener { requestDraw() }
            Log.i(TAG, "directshell ready ${width}x$height")
        } catch (t: Throwable) {
            Log.e(TAG, "directshell init failed", t)
        }
        draw(notifyProbe = false)
    }

    /** Draw after an input event, with the probe stamp taken just before the submit. */
    fun inputDraw() {
        if (!running) return
        handler.post { draw(notifyProbe = true) }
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
            val req = r.createRenderRequest()
            val t = System.nanoTime() / 1000
            if (notifyProbe) onKeyDraw(t)
            req.syncAndDraw()
            val done = System.nanoTime() / 1000
            frames++
            lastDrawUs = done - t0
            onFrameDrawn(done)
        } catch (t: Throwable) {
            Log.e(TAG, "directshell draw failed", t)
        }
    }

    fun stop() {
        running = false
        handler.post {
            try { renderer?.destroy() } catch (_: Throwable) {}
            renderer = null
        }
    }
}
