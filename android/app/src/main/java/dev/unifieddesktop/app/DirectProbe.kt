package dev.unifieddesktop.app

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.HardwareRenderer
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderNode
import android.media.Image
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.View

/**
 * B-175 proof (debug only): draw straight into the encoder's input surface with the public
 * HardwareRenderer API. There is no VirtualDisplay and no GL thread here, so a key-down
 * redraws at once instead of waiting for the display refresh and the compositor.
 *
 * The picture is deliberately simple: dark background, a frame counter and a square that
 * toggles on every key down. [onKeyDraw] runs on the renderer thread with the exact
 * System.nanoTime()/1000 stamp taken just before syncAndDraw, so the session's probe can
 * match the encoded frame by pts >= that stamp.
 *
 * A composed ImageReader surface (B-175 Q2) can be shown as one window: [setOverlay] hands
 * the newest bitmap in, and the Image it wraps is closed only after a frame that used it has
 * been drawn.
 */
class DirectProbeRenderer(
    private val surface: Surface,
    private val width: Int,
    private val height: Int,
    private val onKeyDraw: (Long) -> Unit,
    private val onFrameDrawn: (
        usedNewImage: Boolean,
        tUs: Long,
        imageArrivalUs: Long,
        syncDoneUs: Long,
    ) -> Unit,
) {
    companion object {
        const val TAG = "Phase5"
        const val KEEPALIVE_MS = 1000L
        /** B-176: image-driven compose draws at ~30 fps. */
        const val COMPOSE_PACE_US = 33_000L
        /** B-177: never hold a pending image longer than this, even with no encoder output. */
        const val INFLIGHT_STUCK_US = 120_000L
    }

    private val thread = HandlerThread("p5-direct").also { it.start() }
    private val handler = Handler(thread.looper)
    private val root = RenderNode("directprobe")
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 42f
        typeface = android.graphics.Typeface.MONOSPACE
    }

    @Volatile private var running = true
    @Volatile private var frames = 0
    @Volatile private var flashOn = false
    private var renderer: HardwareRenderer? = null
    private val startedMs = SystemClock.uptimeMillis()

    /** Newest image, not drawn yet: (bitmap, image owning the buffer). Renderer thread only. */
    private var pending: Pair<Bitmap, Image>? = null
    /** When [pending] became available to us (phone µs), for the Q2 sub-stages. */
    private var pendingArrivalUs = 0L
    /** B-176: one compose draw is already queued. Renderer thread only. */
    private var composeDrawQueued = false
    /** B-176: pacing state for image-driven compose draws. Renderer thread only. */
    private var pacedPending = false
    private var paceScheduled = false
    private var lastDrawEndUs = 0L
    /** B-177: submitted frames with no encoder output yet. Renderer thread only. */
    private var inflight = 0
    /** B-177: a draw is already scheduled for a stuck in-flight frame. Renderer thread only. */
    private var inflightGuardScheduled = false
    /** B-177: composed-stream counters for the A/B report. Renderer thread only. */
    private var imageDraws = 0
    private var imageSkips = 0
    private var statWindowStartUs = 0L
    private var statWindowDraws = 0
    /** Image shown in the last frame; closed when a newer one replaces it. */
    private var shown: Pair<Bitmap, Image>? = null
    private val overlayDst = RectF(1000f, 540f, 1800f, 990f)

    fun start() = handler.post { init() }

    private fun init() {
        try {
            root.setPosition(0, 0, width, height)
            val r = HardwareRenderer()
            r.setSurface(surface)
            r.setContentRoot(root)
            renderer = r
            Log.i(TAG, "direct renderer ready ${width}x$height")
        } catch (t: Throwable) {
            Log.e(TAG, "direct renderer init failed", t)
        }
        draw(notifyProbe = false)
        scheduleKeepAlive()
    }

    private fun scheduleKeepAlive() {
        handler.postDelayed(object : Runnable {
            override fun run() {
                if (!running) return
                draw(notifyProbe = false)
                handler.postDelayed(this, KEEPALIVE_MS)
            }
        }, KEEPALIVE_MS)
    }

    /** A key down: toggle the square and draw at once. */
    fun keyDown() = handler.post {
        flashOn = !flashOn
        draw(notifyProbe = true)
    }

    /** A redraw with no probe stamp (keyframe request, release-all). */
    fun requestDraw() = handler.post { draw(notifyProbe = false) }

    /**
     * Show [bitmap] (wrapping [image]) in the composed window. The image is closed after a
     * frame that used it is drawn, never before.
     */
    fun setOverlay(bitmap: Bitmap, image: Image, arrivalUs: Long) = handler.post {
        // B-177: only the newest image matters. Replacing an undrawn one is a dropped frame.
        if (pending != null) imageSkips++
        pending?.second?.let { closeQuietly(it) }
        pending = bitmap to image
        pendingArrivalUs = arrivalUs
        // B-177: limit the frames waiting in the encoder. A non-urgent (animation) frame is
        // skipped while the limit is reached; the newest image is drawn when one comes out.
        val limit = Phase12Tuning.inflightLimit()
        if (limit > 0) {
            if (inflight < limit) {
                draw(notifyProbe = false)
            } else {
                scheduleInflightGuard()
            }
            return@post
        }
        // B-176: pace the animated compose stream, so the encoder input queue is not
        // always full and a key's frame does not wait behind several animation frames.
        if (Phase12Tuning.composePace) {
            schedulePacedDraw()
            return@post
        }
        // B-176: without coalescing every image queues its own draw, so a key's draw can
        // wait behind several stale ones.
        if (Phase12Tuning.composeCoalesce) {
            if (composeDrawQueued) return@post
            composeDrawQueued = true
            handler.post {
                composeDrawQueued = false
                draw(notifyProbe = false)
            }
        } else {
            draw(notifyProbe = false)
        }
    }

    /** B-177: if no encoder output arrives, draw the pending image after a bounded wait. */
    private fun scheduleInflightGuard() {
        if (inflightGuardScheduled) return
        inflightGuardScheduled = true
        handler.postDelayed({
            inflightGuardScheduled = false
            if (pending != null) draw(notifyProbe = false)
        }, INFLIGHT_STUCK_US / 1000 + 1)
    }

    /** B-177: one encoder output for a submitted frame. Called from the session thread. */
    fun onEncoderOutput() = handler.post {
        if (inflight > 0) inflight--
        val limit = Phase12Tuning.inflightLimit()
        if (limit > 0 && pending != null && inflight < limit) draw(notifyProbe = false)
    }

    private fun schedulePacedDraw() {
        pacedPending = true
        if (paceScheduled) return
        val now = System.nanoTime() / 1000
        val due = lastDrawEndUs + COMPOSE_PACE_US
        if (now >= due) {
            pacedPending = false
            draw(notifyProbe = false)
            return
        }
        paceScheduled = true
        handler.postDelayed({
            paceScheduled = false
            if (pacedPending) {
                pacedPending = false
                draw(notifyProbe = false)
            }
        }, (due - now) / 1000 + 1)
    }

    private fun closeQuietly(image: Image) {
        try { image.close() } catch (_: Throwable) {}
    }

    private fun draw(notifyProbe: Boolean) {
        if (!running) return
        val r = renderer ?: return
        frames++
        val usedNew = pending != null
        val usedArrivalUs = if (usedNew) pendingArrivalUs else 0L
        try {
            val c = root.beginRecording(width, height)
            try {
                c.drawColor(0xFF101018.toInt())
                c.drawText("DIRECT #$frames", 60f, 90f, text)
                c.drawText(
                    "t=${SystemClock.uptimeMillis() - startedMs}ms flash=$flashOn",
                    60f, height - 40f, text
                )
                paint.color = if (flashOn) Color.WHITE else Color.rgb(40, 40, 60)
                c.drawRect(60f, 120f, 700f, 360f, paint)
                text.color = if (flashOn) Color.BLACK else Color.WHITE
                c.drawText(if (flashOn) "KEY FLASH" else "flash area", 100f, 270f, text)
                text.color = Color.WHITE
                // The composed foreign surface, at a fixed position.
                val shownNow = pending ?: shown
                if (shownNow != null) {
                    val bmp = shownNow.first
                    val src = Rect(0, 0, bmp.width, bmp.height)
                    paint.isFilterBitmap = true
                    c.drawBitmap(bmp, src, overlayDst, paint)
                }
            } finally {
                root.endRecording()
            }
            val req = r.createRenderRequest()
            val t = System.nanoTime() / 1000
            if (notifyProbe) onKeyDraw(t)
            req.syncAndDraw()
            val syncDone = System.nanoTime() / 1000
            lastDrawEndUs = syncDone
            // B-177: this frame is now submitted and has no encoder output yet.
            inflight++
            if (usedNew) imageDraws++
            logInflightStats(syncDone)
            if (usedNew) {
                shown?.second?.let { closeQuietly(it) }
                shown = pending
                pending = null
                pendingArrivalUs = 0L
            }
            onFrameDrawn(usedNew, t, usedArrivalUs, syncDone)
        } catch (t: Throwable) {
            Log.e(TAG, "direct draw failed", t)
        }
    }

    /** B-177: one line per second during the A/B: composed fps, image draws, skipped images. */
    private fun logInflightStats(nowUs: Long) {
        if (statWindowStartUs == 0L) { statWindowStartUs = nowUs; statWindowDraws = 0; return }
        statWindowDraws++
        val dt = nowUs - statWindowStartUs
        if (dt < 1_000_000L) return
        val fps = statWindowDraws * 1_000_000.0 / dt
        Log.i(
            TAG,
            "DIRECTSTAT limit=${Phase12Tuning.inflightLimit()} inflight=$inflight " +
                "imageDraws=$imageDraws skipped=$imageSkips composedFps=${String.format("%.1f", fps)}"
        )
        statWindowStartUs = nowUs
        statWindowDraws = 0
    }

    fun stop() {
        running = false
        handler.post {
            try { renderer?.destroy() } catch (_: Throwable) {}
            renderer = null
            pending?.second?.let { closeQuietly(it) }
            shown?.second?.let { closeQuietly(it) }
            pending = null
            shown = null
        }
        try { thread.quitSafely() } catch (_: Throwable) {}
    }
}

/**
 * B-175 Q2 producer: the animated picture on the small VirtualDisplay whose Surface is an
 * ImageReader. A moving square gives the composed stream motion; the flash square toggles
 * on each key so key -> drawn -> image -> composed can be timed.
 */
class ComposedProbeView(context: android.content.Context) : View(context) {
    @Volatile var onFlashDrawn: ((Long) -> Unit)? = null

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val startNs = System.nanoTime()
    private var flashOn = false
    private var flashPending = false

    init { setWillNotDraw(false) }

    fun flash() {
        post { flashOn = !flashOn; flashPending = true; invalidate() }
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        val t = (System.nanoTime() - startNs) / 1_000_000.0
        canvas.drawColor(0xFF203040.toInt())
        val x = ((t / 8.0) % 700.0).toFloat()
        paint.color = Color.rgb(90, 200, 255)
        canvas.drawRect(40f + x, 80f, 160f + x, 200f, paint)
        paint.color = if (flashOn) Color.WHITE else Color.rgb(60, 60, 70)
        canvas.drawRect(60f, 250f, 360f, 430f, paint)
        // Report every key's flash, whether the toggle turned it on or off: the stamp is
        // what the Q2 chain measures from.
        if (flashPending) {
            flashPending = false
            onFlashDrawn?.invoke(System.nanoTime())
        }
        // Continuous motion: the composed stream's fps is measured on this animation.
        postInvalidateOnAnimation()
    }
}
