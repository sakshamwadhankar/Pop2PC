package dev.unifieddesktop.app

import android.app.Presentation
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.HardwareBuffer
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * One Phase-5 session side of the link: video out on CH_VIDEO, input in on CH_INPUT,
 * control messages on CH_CONTROL. Created by Phase4LinkService the moment a session is
 * paired (the channel gate) and torn down with it.
 *
 * Rules honoured here (ALGORITHMS 4, LESSONS 3):
 *  - the sender never blocks: if more than [MAX_QUEUED_VIDEO] frames already wait, the
 *    frame is dropped, the encoder is asked for a keyframe, and frames keep being dropped
 *    until that keyframe arrives;
 *  - key and button press/release events are never dropped, only pointer moves coalesce;
 *  - every key/button the PC holds is remembered so release-all (and the session end)
 *    leaves nothing down.
 */
/**
 * B-057: a sync-frame request that produces no keyframe within [timeoutMs] means the encoder is
 * stuck (the request arrived while the codec was still draining, or the codec dropped it). The
 * decision is a pure state machine so it can be tested without a media stack.
 */
internal class KeyframeWatchdog(private val timeoutMs: Long = 1_000L) {
    private var requestedAtMs = -1L

    /** Arm the watchdog for a request sent at [nowMs]; a second call while armed is ignored. */
    fun requested(nowMs: Long) {
        if (requestedAtMs < 0) requestedAtMs = nowMs
    }

    /** A keyframe left the encoder: the request did its job. */
    fun keyframeSeen() {
        requestedAtMs = -1L
    }

    /** True once when the timeout elapsed without a keyframe (the caller then restarts). */
    fun expired(nowMs: Long): Boolean {
        val armed = requestedAtMs
        if (armed < 0) return false
        if (nowMs - armed < timeoutMs) return false
        requestedAtMs = -1L
        return true
    }
}

class Phase5Session(
    private val service: Phase4LinkService,
    private val out: OutputStream,
    private val say: (String) -> Unit,
) {
    companion object {
        const val TAG = "Phase5"
        const val MAX_QUEUED_VIDEO = 2

        /** B-179: the six-field `lat` line is for both direct renderers (no availability stamp). */
        fun directLatLine(directProbe: Boolean, directShellOn: Boolean): Boolean =
            directProbe || directShellOn
        const val KEYFRAME_REQUEST_MIN_MS = 400L
        const val STATS_INTERVAL_MS = 1000L
        /** B-175 Q2: the small produced surface composed into the direct frame. */
        const val COMPOSE_W = 800
        const val COMPOSE_H = 450
    }

    // B-178 S1: the chunk cap is read once per session (the p12 flag is set before video-on).
    val writer = Phase4Protocol.PriorityWriter(out, Phase12Tuning.videoChunkBytes())
    private val main = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val draining = AtomicBoolean(false)
    private var drainThread: Thread? = null
    private var statsThread: Thread? = null
    private var encoder: Phase5Encoder? = null
    private var desktop: Phase5Desktop? = null

    // B-175 (debug-only proof): direct drawing into the encoder input surface.
    private var directRenderer: DirectProbeRenderer? = null
    /** B-179 Part 2: the real shell drawn straight into the encoder (directshell). */
    private var directShell: DirectShellRenderer? = null
    /** The display surface in directshell mode: drained at once, so the display never stalls. */
    private var shellReader: ImageReader? = null
    /** B-179: background thread that drains [shellReader]. */
    private var shellReaderThread: HandlerThread? = null
    /** B-179: images the reader has drained (proves the display keeps producing frames). */
    private val shellImages = AtomicInteger(0)
    private var composeReader: ImageReader? = null
    private var composeDisplay: VirtualDisplay? = null
    private var composePres: Presentation? = null
    private var composeView: ComposedProbeView? = null
    private var composeHandler: HandlerThread? = null

    /** B-175 Q2 sub-stage stamps (phone µs) for one key, filled as the frame travels. */
    private class Q2 {
        @Volatile var keyUs = 0L
        @Volatile var prodUs = 0L
        @Volatile var imgUs = 0L
        @Volatile var compUs = 0L
        @Volatile var syncUs = 0L
        @Volatile var done = false
    }
    private val q2 = AtomicReference<Q2?>(null)

    private val dropped = AtomicInteger(0)
    private val sentFrames = AtomicInteger(0)
    private val sentBytes = AtomicLong(0)
    private val keyframeRequests = AtomicInteger(0)
    private val inputApplied = AtomicInteger(0)
    private val inputDropped = AtomicInteger(0)
    /** RTT of the PC link, measured by the phone's `ping`/PC's `pong`; -1 before the first. */
    private val lastRttMs = AtomicLong(-1)
    /** The encoder plan in use; the governor halves these instead of the build constants. */
    @Volatile private var activeBitrate = QualityPlan.DEFAULT_BITRATE
    @Volatile private var activeFps = QualityPlan.DEFAULT_FPS
    /** The quality plan's ceiling; ABR never steps above it (audit row 25). */
    @Volatile private var planBitrate = QualityPlan.DEFAULT_BITRATE
    /** Adaptive-bitrate state; fed by the PC's per-second `vq` stats (audit row 25). */
    private var abrState = Phase5Abr.State(QualityPlan.DEFAULT_BITRATE)
    /** 1-in-10 log throttle while ABR is switched off for the A/B. */
    private var abrLoggedOff = 0

    @Volatile private var dropping = false
    @Volatile private var lastKeyframeRequestMs = 0L
    private val videoGate = AtomicBoolean(false)
    private val keyframeWatchdog = KeyframeWatchdog()
    private val encoderRestarts = AtomicInteger(0)
    private val displayScale = AtomicInteger(100)
    /** D8: the desktop size the PC asked for before video-on; the encoder and shell use it. */
    @Volatile private var wantedW = Phase5Desktop.W
    @Volatile private var wantedH = Phase5Desktop.H

    /** Latency probe for the current key-down (all Âµs on the PHONE clock). */
    private class Probe(val tPcUs: Long, val tRecvUs: Long) {
        @Volatile var tDispatchUs = 0L
        @Volatile var tDrawUs = 0L
        /** When the matched frame's picture became available (SurfaceTexture stamp, µs). */
        @Volatile var availUs = 0L
        /** The matched frame's own presentation stamp (µs); set with [availUs]. */
        @Volatile var ptsUs = 0L
        @Volatile var done = false
        @Volatile var noDrawLogged = false
    }
    private val probe = AtomicReference<Probe?>(null)

    // ---------------------------------------------------------------- lifecycle

    fun start(enableVideo: Boolean): Boolean {
        if (!running.compareAndSet(false, true)) return false
        draining.set(true)
        drainThread = Thread({ drainLoop() }, "p5-drain").also { it.start() }
        statsThread = Thread({ statsLoop() }, "p5-stats").also { it.start() }
        say("P5 start video=$enableVideo")
        if (!enableVideo) return true
        return enableVideo("start")
    }

    /**
     * Bring up the desktop + encoder (B-047). Called the moment the PC opens the gate with
     * `video-on`, or immediately for the app's own self-test. Idempotent and safe from any
     * thread; returns false when video is refused or fails to come up.
     */
    fun enableVideo(why: String): Boolean {
        if (!running.get()) { say("P5 video-on refused (session down) $why"); return false }
        if (!videoGate.compareAndSet(false, true)) {
            say("P5 video-on already on ($why)")
            return true
        }
        val plan = QualityPref.plan(service)
        activeBitrate = plan.bitrate
        // B-173 C5: `vdhz` runs the encoder plan at 90 fps (KEY_FRAME_RATE and the pacing
        // interval); the pacing governor keeps coercing into this fps afterwards.
        val fps = Phase12Tuning.encoderFps(plan.fps, Phase12Tuning.vdhz90Hz)
        activeFps = fps
        planBitrate = plan.bitrate
        abrState = Phase5Abr.State(plan.bitrate)
        say("P5 quality=${plan.label} ${plan.bitrate / 1_000_000}Mbps ${fps}fps " +
            "vdhz=${Phase12Tuning.vdhz90Hz} (desktop ${wantedW}x$wantedH)")
        val direct = BuildConfig.DEBUG && Phase12Tuning.directdraw
        // B-176 Part 2: the size test encodes 1600x900 while the desktop stays 1728x1080.
        val encW = if (direct && Phase12Tuning.smallEncode) 1600 else wantedW
        val encH = if (direct && Phase12Tuning.smallEncode) 900 else wantedH
        val enc = Phase5Encoder(
            encW, encH, encoderListener(),
            bitrate = plan.bitrate,
            fps = fps,
            directMode = direct,
        )
        encoder = enc
        if (!enc.prepare()) {
            say("P5 encoder prepare FAILED")
            enc.stop()
            encoder = null
            videoGate.set(false)
            return false
        }
        if (direct) {
            val surf = enc.directInputSurface
            if (surf == null) {
                say("P5 direct encoder has no input surface")
                enc.stop()
                encoder = null
                videoGate.set(false)
                return false
            }
            if (Phase12Tuning.directShell) {
                // B-179 Part 2: the real shell, not the probe picture.
                return startDirectShell(enc, surf, encW, encH)
            }
            val renderer = DirectProbeRenderer(
                surf, encW, encH,
                onKeyDraw = { tUs ->
                    val p = probe.get()
                    if (p != null && p.tDrawUs == 0L) p.tDrawUs = tUs
                },
                onFrameDrawn = { usedNew, tUs, arrivalUs, syncDoneUs ->
                    if (usedNew) {
                        val q = q2.get()
                        // Only a draw after the key, from an image that arrived after the
                        // producer drew the flash, carries this key's flash.
                        if (q != null && tUs >= q.keyUs && q.prodUs != 0L &&
                            arrivalUs >= q.prodUs && q.compUs == 0L
                        ) {
                            q.compUs = tUs
                            q.syncUs = syncDoneUs
                        }
                    }
                },
            )
            directRenderer = renderer
            if (Phase12Tuning.composeProbe) startComposeProbe(renderer)
            renderer.start()
            enc.directRedraw = { renderer.requestDraw() }
            Phase5Dispatch.bind(this)
            main.postDelayed({ enc.redrawNow(); enc.requestKeyframe() }, 300)
            say("P5 direct-draw probe up ${wantedW}x$wantedH encoder=${enc.codecName} compose=${Phase12Tuning.composeProbe}")
            return true
        }
        val st = enc.surfaceTexture
        if (st == null) {
            say("P5 encoder has no input surface")
            videoGate.set(false)
            return false
        }
        val ew = wantedW
        val eh = wantedH
        val d = service.desktopRuntime.current()
        val resumed = Phase5Host.activity()
        val started = AtomicBoolean(false)
        // D8: a desktop left over from an earlier link may have the old size. Only reuse it
        // when it matches; otherwise close it and build the shell at the new size.
        if (d != null && d.running && d.size() != (ew to eh)) {
            say("P5 desktop ${d.size().first}x${d.size().second} -> ${ew}x$eh: recreating")
            val latch = java.util.concurrent.CountDownLatch(1)
            main.post {
                try { d.stop() } finally { latch.countDown() }
            }
            latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
        }
        val liveDesktop = if (d != null && d.running) {
            if (!d.rebindSurface(android.view.Surface(st))) {
                say("P5 existing desktop surface rebind FAILED")
                enc.stop(); encoder = null
                videoGate.set(false)
                return false
            }
            started.set(true)
            d
        } else {
            val fresh = Phase5Desktop(service.applicationContext, resumed, ew, eh)
            if (!fresh.createDisplay(android.view.Surface(st))) {
                say("P5 virtual display FAILED to come up")
                enc.stop(); encoder = null
                videoGate.set(false)
                return false
            }
            val latch = java.util.concurrent.CountDownLatch(1)
            main.post {
                try {
                    started.set(fresh.showPresentation())
                } catch (t: Throwable) {
                    say("P5 desktop start threw ${t.javaClass.simpleName}: ${t.message}")
                } finally {
                    latch.countDown()
                }
            }
            latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
            fresh
        }
        if (!started.get()) {
            say("P5 desktop FAILED to start")
            enc.stop(); encoder = null
            videoGate.set(false)
            return false
        }
        desktop = liveDesktop
        service.desktopRuntime.adopt(liveDesktop)
        // latency probe stage 4: the moment the flash is really drawn (not just dispatched)
        main.post {
            liveDesktop.setFlashListener { _, ns ->
                val p = probe.get()
                if (p != null && p.tDrawUs == 0L) p.tDrawUs = ns / 1000
            }
            say("P5PROBE flash listener wired (desktop up)")
        }
        say("P5 desktop up ${wantedW}x$wantedH encoder=${enc.codecName} context=${if (resumed == null) "service" else "activity-or-service"} ($why)")
        Phase5Dispatch.bind(this)
        // a first keyframe so the PC can start decoding at once
        main.postDelayed({ enc.redrawNow(); enc.requestKeyframe() }, 300)
        return true
    }

    /**
     * B-179 Part 2 (debug only): keep the real Presentation so focus, the IME, input dispatch
     * and invalidation work as today, but stop feeding the encoder from that display. Its
     * surface is an ImageReader nobody reads; the encoder's input surface receives only the
     * frames [DirectShellRenderer] draws from the ShellRoot view tree.
     */
    private fun startDirectShell(
        enc: Phase5Encoder,
        surf: android.view.Surface,
        ew: Int,
        eh: Int,
    ): Boolean {
        val ir = try {
            ImageReader.newInstance(ew, eh, PixelFormat.RGBA_8888, 2)
        } catch (t: Throwable) {
            say("P5 directshell ImageReader FAILED ${t.javaClass.simpleName}")
            enc.stop(); encoder = null; videoGate.set(false)
            return false
        }
        shellReader = ir
        // B-179: the drain only keeps the display's buffer queue moving. It did not fix the
        // old "plain background" picture: a drain-off build showed the same shell, and that
        // report came from a DPI-unaware capture that cropped the taskbar and the window away.
        // Drain every image at once on a background thread so the queue never fills.
        val ht = HandlerThread("p5-directshell-reader").also { it.start() }
        shellReaderThread = ht
        ir.setOnImageAvailableListener({ r ->
            val img = try { r.acquireLatestImage() } catch (_: Throwable) { null }
            if (img != null) {
                try { img.close() } catch (_: Throwable) {}
                val n = shellImages.incrementAndGet()
                if (n == 1 || n % 300 == 0) say("P5 directshell reader drained=$n")
            }
        }, Handler(ht.looper))
        val d = service.desktopRuntime.current()
        val resumed = Phase5Host.activity()
        val live = if (d != null && d.running) {
            d
        } else {
            val fresh = Phase5Desktop(service.applicationContext, resumed, ew, eh)
            if (!fresh.createDisplay(ir.surface)) {
                say("P5 directshell display FAILED")
                ir.close(); shellReader = null
                enc.stop(); encoder = null; videoGate.set(false)
                return false
            }
            var ok = false
            val latch = java.util.concurrent.CountDownLatch(1)
            main.post {
                try { ok = fresh.showPresentation() } finally { latch.countDown() }
            }
            latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
            if (!ok) {
                say("P5 directshell shell FAILED to start")
                ir.close(); shellReader = null
                enc.stop(); encoder = null; videoGate.set(false)
                return false
            }
            fresh
        }
        desktop = live
        service.desktopRuntime.adopt(live)
        val shell = live.shell()
        if (shell == null) {
            say("P5 directshell has no shell view")
            enc.stop(); encoder = null; videoGate.set(false)
            return false
        }
        val rs = DirectShellRenderer(
            shell, surf, ew, eh,
            onKeyDraw = { tUs ->
                val p = probe.get()
                if (p != null && p.tDrawUs == 0L) p.tDrawUs = tUs
            },
            onFrameDrawn = { _ -> },
            dispatchStamp = { probe.get()?.tDispatchUs ?: 0L },
            say = { msg -> say(msg) },
        )
        directShell = rs
        rs.start()
        enc.directRedraw = { rs.requestDraw() }
        // Dispatch first, then draw at once: the shell's invalidations are already applied.
        live.onInputDispatched = { rs.inputDraw() }
        Phase5Dispatch.bind(this)
        // B-179 follow-up (debug flag shellnodisp): detach the Presentation's display surface
        // after the shell has laid out, so the system stops composing the shell into the
        // ImageReader a second time while DirectShellRenderer draws it into the encoder.
        if (Phase12Tuning.shellNoDisplay) {
            shell.post {
                if (directShell === rs) {
                    live.detachSurface()
                    say("P5 directshell display surface detached (shellnodisp)")
                }
            }
        }
        main.postDelayed({ enc.redrawNow(); enc.requestKeyframe() }, 300)
        say("P5 directshell up ${ew}x$eh encoder=${enc.codecName} shell=${shell.javaClass.simpleName} display=ImageReader shellnodisp=${Phase12Tuning.shellNoDisplay}")
        return true
    }

    /**
     * B-175 Q2 (debug only): a second, small VirtualDisplay whose Surface is an ImageReader.
     * A Presentation on it animates; each new image is wrapped as a hardware Bitmap and
     * composed into the direct frame by [renderer] as one window.
     */
    private fun startComposeProbe(renderer: DirectProbeRenderer) {
        try {
            val reader = ImageReader.newInstance(
                COMPOSE_W, COMPOSE_H, PixelFormat.RGBA_8888, 3,
                HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE,
            )
            composeReader = reader
            val ht = HandlerThread("p5-compose").also { it.start() }
            composeHandler = ht
            reader.setOnImageAvailableListener({ r ->
                val img = try { r.acquireLatestImage() } catch (t: Throwable) {
                    Log.w(TAG, "compose acquire failed: $t"); null
                } ?: return@setOnImageAvailableListener
                val q = q2.get()
                val nowUs = System.nanoTime() / 1000
                if (q != null && q.prodUs != 0L && q.imgUs == 0L && nowUs >= q.prodUs) q.imgUs = nowUs
                val arrivalUs = nowUs
                val hb = img.hardwareBuffer
                val bmp = try {
                    if (hb != null) Bitmap.wrapHardwareBuffer(hb, null) else null
                } catch (t: Throwable) {
                    Log.w(TAG, "compose wrap failed: $t"); null
                }
                if (bmp == null) {
                    try { img.close() } catch (_: Throwable) {}
                    return@setOnImageAvailableListener
                }
                renderer.setOverlay(bmp, img, arrivalUs)
            }, Handler(ht.looper))
            val dm = service.getSystemService(DisplayManager::class.java)
            val vd = dm.createVirtualDisplay(
                "direct-probe-compose", COMPOSE_W, COMPOSE_H, 160, reader.surface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
            ) ?: throw RuntimeException("createVirtualDisplay returned null")
            composeDisplay = vd
            main.post {
                try {
                    val p = Presentation(service, vd.display)
                    val v = ComposedProbeView(service).also { view ->
                        view.onFlashDrawn = { ns ->
                            val q = q2.get()
                            val t = ns / 1000
                            if (q != null && t >= q.keyUs && q.prodUs == 0L) q.prodUs = t
                        }
                        composeView = view
                    }
                    p.setContentView(v)
                    p.show()
                    composePres = p
                    say("P5 direct compose probe up ${COMPOSE_W}x$COMPOSE_H")
                } catch (t: Throwable) {
                    say("P5 compose presentation failed ${t.javaClass.simpleName}: ${t.message}")
                }
            }
        } catch (t: Throwable) {
            say("P5 compose probe failed ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun stopComposeProbe() {
        main.post { try { composePres?.dismiss() } catch (_: Throwable) {} }
        composePres = null
        composeView = null
        try { composeDisplay?.release() } catch (_: Throwable) {}
        composeDisplay = null
        try { composeReader?.close() } catch (_: Throwable) {}
        composeReader = null
        composeHandler?.quitSafely()
        composeHandler = null
        q2.set(null)
    }

    fun stop(why: String) {
        if (!running.compareAndSet(true, false)) return
        say("P5 stop ($why) ${statsLine()}")
        videoGate.set(false)
        draining.set(false)
        try { drainThread?.join(500) } catch (_: Throwable) {}
        drainThread = null
        // release everything the PC still holds before we tear the surface down
        val counts = AtomicReference<Pair<Int, Int>>(Pair(0, 0))
        val l = java.util.concurrent.CountDownLatch(1)
        main.post {
            try { counts.set(desktop?.releaseAll() ?: Pair(0, 0)) } finally { l.countDown() }
        }
        l.await(1, java.util.concurrent.TimeUnit.SECONDS)
        if (counts.get().first != 0 || counts.get().second != 0) {
            say("P5 release-all on stop keys=${counts.get().first} buttons=${counts.get().second}")
        }
        directRenderer?.stop()
        directRenderer = null
        directShell?.stop()
        directShell = null
        try { shellReader?.setOnImageAvailableListener(null, null) } catch (_: Throwable) {}
        shellReaderThread?.quitSafely()
        shellReaderThread = null
        try { shellReader?.close() } catch (_: Throwable) {}
        shellReader = null
        stopComposeProbe()
        val d = desktop
        desktop = null
        val preserveDesktop = why.contains("link lost", ignoreCase = true) ||
            why.contains("replaced", ignoreCase = true)
        if (preserveDesktop) {
            d?.detachSurface()
            if (d != null) service.desktopRuntime.adopt(d)
        } else {
            main.post { d?.stop() }
            service.desktopRuntime.clear(d)
        }
        encoder?.stop()
        encoder = null
        Phase5Dispatch.unbind(this)
        try { out.flush() } catch (_: Throwable) {}
    }

    /** Governor hook: pacing changes are safe without reconfiguring MediaCodec. */
    fun setTargetFps(fps: Int) {
        encoder?.setTargetFps(fps)
        say("P5 governor fps=$fps")
    }

    fun governorLowerResolution(): String {
        val old = encoder ?: return "no live encoder"
        val d = desktop ?: return "no live desktop"
        if (displayScale.get() <= 75) {
            say("P5 governor lower-resolution already applied")
            return "already low"
        }
        val (dw, dh) = d.size()
        // D22: keep the VirtualDisplay and every window at dw x dh; only the encoder
        // surface shrinks. Phase5Encoder's SurfaceTexture still captures dw x dh, and its
        // GL viewport draws that whole texture into the smaller input surface, so the PC
        // gets a scaled-down frame with unchanged geometry and input mapping.
        val (lowW, lowH) = Phase5Encoder.lowPowerSize(dw, dh)
        val lowBitrate = (activeBitrate / 2).coerceAtLeast(2_000_000)
        val lowFps = (activeFps / 2).coerceAtLeast(15)
        say("P5 governor low-power begin ${dw}x$dh -> ${lowW}x$lowH (${lowBitrate / 1_000_000}Mbps, $lowFps fps)")
        val err = swapEncoder(old, d, lowW, lowH, lowBitrate, lowFps, dw, dh)
        if (err != null) return err
        displayScale.set(75)
        activeBitrate = lowBitrate
        activeFps = lowFps
        abrState = Phase5Abr.State(lowBitrate)
        return "applied low-power ${lowW}x${lowH} at $lowFps fps (desktop ${dw}x$dh kept)"
    }

    /**
     * Audit A-21: undo the D22 low-power step. The recovery ladder calls this after the
     * phone has been calm for 10 s: the encoder rebuilds at the full desktop size and the
     * plan bitrate (pacing stays at the current stage's fps; later recovery rungs raise
     * it), followed by a keyframe so the PC gets the new, larger sequence cleanly.
     */
    fun governorRestoreResolution(): String {
        val old = encoder ?: return "no live encoder"
        val d = desktop ?: return "no live desktop"
        if (displayScale.get() >= 100) {
            say("P5 governor restore-resolution already full")
            return "already full"
        }
        val (dw, dh) = d.size()
        val restoreFps = QualityPref.plan(service).fps
        say("P5 governor restore begin -> ${dw}x$dh (${planBitrate / 1_000_000}Mbps, pacing ${activeFps} fps)")
        val err = swapEncoder(old, d, dw, dh, planBitrate, restoreFps, dw, dh)
        if (err != null) return err
        displayScale.set(100)
        activeBitrate = planBitrate
        abrState = Phase5Abr.State(planBitrate)
        // Keep the current stage's pacing (the ladder raises fps on later recovery rungs).
        // B-158: pace the NEW encoder - swapEncoder stopped `old` before this line ran.
        encoder?.setTargetFps(activeFps)
        return "restored full ${dw}x$dh at plan bitrate (${activeFps} fps pacing kept)"
    }

    /**
     * One encoder swap used by both governor directions: prepare [next], rebind the live
     * desktop onto its capture surface, adopt it, stop [old], keyframe. Returns null on
     * success or a plain failure reason (the caller restores nothing on failure — the old
     * encoder keeps running when the rebind falls back).
     */
    private fun swapEncoder(
        old: Phase5Encoder,
        d: Phase5Desktop,
        w: Int,
        h: Int,
        bitrate: Int,
        fps: Int,
        captureW: Int,
        captureH: Int,
    ): String? {
        val startSeq = old.stats().substringAfter("frames=").substringBefore(' ').toIntOrNull() ?: 0
        val next = Phase5Encoder(
            w, h, encoderListener(),
            bitrate = bitrate,
            fps = fps,
            initialSeq = startSeq,
            captureWidth = captureW,
            captureHeight = captureH,
        )
        if (!next.prepare()) {
            say("P5 governor swap FAILED: encoder prepare")
            next.stop()
            return "encoder prepare failed"
        }
        val st = next.surfaceTexture
        if (st == null) {
            say("P5 governor swap FAILED: no input surface")
            next.stop()
            return "no input surface"
        }
        // Swap the display onto the new capture surface. The old encoder sees no more
        // buffers, so the two never interleave on the wire; the desktop size is unchanged.
        val oldSt = old.surfaceTexture
        val latch = java.util.concurrent.CountDownLatch(1)
        val ok = AtomicBoolean(false)
        main.post {
            try {
                val bound = d.rebindSurface(android.view.Surface(st))
                if (!bound && oldSt != null) d.rebindSurface(android.view.Surface(oldSt))
                ok.set(bound)
            } catch (t: Throwable) {
                say("P5 governor swap threw ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                latch.countDown()
            }
        }
        latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
        if (!ok.get()) {
            say("P5 governor swap FAILED: surface swap")
            next.stop()
            return "surface swap failed"
        }
        encoder = next
        old.stop()
        Phase5Dispatch.bind(this)
        main.postDelayed({ next.redrawNow(); next.requestKeyframe() }, 300)
        say("P5 governor swap applied -> ${w}x$h at $fps fps (desktop ${captureW}x$captureH kept)")
        return null
    }

    /** Shared by the initial encoder and the governor's lower-resolution rebuild. */
    private fun encoderListener() = object : Phase5Encoder.Listener {
        override fun onAccessUnit(
            flags: Byte,
            seq: Int,
            ptsUs: Long,
            encodeDoneNs: Long,
            annexB: ByteArray,
            availUs: Long,
        ) = onVideo(flags, seq, ptsUs, encodeDoneNs, annexB, availUs)
        override fun onQueuePressure() = requestKeyframe("queue pressure")
    }

    fun governorWarnPc(trigger: String) {
        writer.push(
            Phase4Protocol.Message.create(
                Phase4Protocol.CH_CONTROL,
                "governor warning: phone-first resource pressure ($trigger)".toByteArray(),
            )
        )
        say("P5 governor warning sent trigger=$trigger")
    }

    // ---------------------------------------------------------------- video out

    private var videoEnabledAt = 0L
    private var lastVstat = 0L

    private fun onVideo(
        flags: Byte,
        seq: Int,
        ptsUs: Long,
        encodeDoneNs: Long,
        annexB: ByteArray,
        availUs: Long,
    ) {
        if (!running.get()) return
        // B-177 Part 2: one encoder output frees an in-flight slot for the compose limiter.
        directRenderer?.onEncoderOutput()
        val isKey = (flags.toInt() and Phase5Protocol.VFLAG_KEYFRAME.toInt()) != 0
        if (isKey) keyframeWatchdog.keyframeSeen()
        if (dropping) {
            if (isKey) {
                dropping = false
                say("P5 drop-until-keyframe ends at seq=$seq droppedSoFar=${dropped.get()}")
            } else {
                dropped.incrementAndGet()
                return
            }
        }
        if (writer.pendingCount(Phase4Protocol.CH_VIDEO) >= MAX_QUEUED_VIDEO) {
            dropping = true
            dropped.incrementAndGet()
            requestKeyframe("video queue full")
            return
        }
        val msg = Phase5Protocol.packVideoFrame(flags, seq, ptsUs, encodeDoneNs, annexB)
        writer.push(Phase4Protocol.Message.create(Phase4Protocol.CH_VIDEO, msg))
        sentFrames.incrementAndGet()
        sentBytes.addAndGet(annexB.size.toLong())
        // latency probe stage 5: the first frame composed after the flash was drawn. Both
        // times are phone-clock microseconds (pts comes from System.nanoTime on the GL
        // thread); the match can be one frame early if that frame's buffer was queued just
        // before the flash draw.
        val p = probe.get()
        if (p != null && !p.done && p.tDrawUs == 0L && !p.noDrawLogged) {
            p.noDrawLogged = true
            say("P5PROBE video seq=$seq with tDrawUs=0 (no flash drawn yet)")
        }
        if (directRenderer != null) logQ2(encodeDoneNs / 1000, ptsUs)
        if (p != null && !p.done && p.tDrawUs > 0 && ptsUs >= p.tDrawUs) {
            p.availUs = availUs
            p.ptsUs = ptsUs
            p.done = true
            sendLatency(p, encodeDoneNs / 1000, seq)
        }
        if (videoEnabledAt == 0L) videoEnabledAt = SystemClock.elapsedRealtime()
    }

    private fun sendLatency(p: Probe, tEncUs: Long, seq: Int) {
        // B-179 follow-up: split drawn>encoded for the matched directshell key frame into the
        // key frame's draw (dispatch, record, prepare, syncAndDraw call) and the rest
        // (GPU finish + encoder input queue + encode).
        val sh = directShell
        if (sh != null && sh.lastKeyDrawUs == p.tDrawUs) {
            say("P5 LATSPLIT pts=${p.ptsUs} draw=${p.tDrawUs} keyUs=${sh.lastKeyDispatchUs} " +
                "recUs=${sh.lastKeyRecUs} prepUs=${sh.lastKeyPrepUs} syncUs=${sh.lastKeySyncUs} " +
                "enc=$tEncUs drawnToEnc=${tEncUs - p.tDrawUs} " +
                "rest=${tEncUs - p.tDrawUs - sh.lastKeySyncUs}")
        }
        // The last two fields split drawn>encoded: availUs is when the picture became
        // available to the encoder and ptsUs is what eglPresentationTimeANDROID carried, so
        // avail>gl + gl>encoded + drawn>avail add up to the old stage. A PC that predates
        // them parses the first six fields and ignores the rest. B-175 direct mode has no
        // availability stamp (there is no SurfaceTexture), so it sends the six fields only
        // and drawn>encoded stays one stage.
        // B-179: directshell also draws straight into the encoder's input surface; there is
        // no SurfaceTexture availability stamp, so it sends the six-field form too.
        val line = if (directLatLine(directRenderer != null, directShell != null)) {
            "lat ${p.tPcUs} ${p.tRecvUs} ${p.tDispatchUs} ${p.tDrawUs} $tEncUs $seq"
        } else {
            "lat ${p.tPcUs} ${p.tRecvUs} ${p.tDispatchUs} ${p.tDrawUs} $tEncUs $seq " +
                "${p.availUs} ${p.ptsUs}"
        }
        writer.push(Phase4Protocol.Message.create(Phase4Protocol.CH_CONTROL, line.toByteArray()))
        say("P5PROBE lat send seq=$seq tDrawUs=${p.tDrawUs}")
        say("P5 LAT $line")
    }

    /** B-175 Q2: one line per composed key frame with every sub-stage, all phone µs. */
    private fun logQ2(tEncUs: Long, ptsUs: Long) {
        if (composeView == null) return
        val q = q2.get() ?: return
        if (q.done || q.compUs == 0L || ptsUs < q.compUs) return
        q.done = true
        say(
            "P5 Q2 key=${q.keyUs} prod=${q.prodUs} img=${q.imgUs} comp=${q.compUs} sync=${q.syncUs} enc=$tEncUs " +
                "prod_d=${q.prodUs - q.keyUs} img_d=${q.imgUs - q.prodUs} " +
                "comp_d=${q.compUs - q.imgUs} sync_d=${q.syncUs - q.compUs} " +
                "enc_d=${tEncUs - q.syncUs} total=${tEncUs - q.keyUs}"
        )
    }

    private fun requestKeyframe(why: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastKeyframeRequestMs < KEYFRAME_REQUEST_MIN_MS) return
        lastKeyframeRequestMs = now
        keyframeRequests.incrementAndGet()
        // B-057: if no keyframe follows within a second the encoder is stuck; the stats loop
        // then restarts the whole encoder pipeline.
        keyframeWatchdog.requested(now)
        say("P5 keyframe request ($why)")
        encoder?.requestKeyframe()
    }

    /**
     * B-057: rebuild the encoder pipeline after a sync-frame request produced no keyframe.
     * The desktop Presentation and the encoder are torn down and brought up again through the
     * normal path, so their pairing (the display renders into the encoder's surface texture)
     * stays consistent. Runs on the stats thread.
     */
    private fun restartVideo(why: String) {
        if (!videoGate.get()) return
        encoderRestarts.incrementAndGet()
        say("P5 encoder restart #${encoderRestarts.get()} ($why)")
        videoGate.set(false)
        val enc = encoder
        encoder = null
        try { enc?.stop() } catch (t: Throwable) { say("P5 encoder stop threw $t") }
        val d = desktop
        desktop = null
        val latch = java.util.concurrent.CountDownLatch(1)
        main.post {
            try { d?.stop() } catch (t: Throwable) { say("P5 desktop stop threw $t") }
            finally { latch.countDown() }
        }
        try { latch.await(2, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Throwable) {}
        try { Thread.sleep(150) } catch (_: InterruptedException) {}
        displayScale.set(100)
        enableVideo("encoder restart")
    }

    // ---------------------------------------------------------------- input in

    fun onInputMessage(payload: ByteArray, wireUs: Long = 0L) {
        val nowUs = System.nanoTime() / 1000
        // B-177 Part 1: `recv` is the socket-read time when the caller has it, so pc>phone
        // ends at the wire, not after the phone's own loop. The gap is logged per key.
        val tRecvUs = if (wireUs > 0L) wireUs else nowUs
        if (wireUs > 0L && BuildConfig.DEBUG) {
            say("P5PROBE readhop_us=${nowUs - wireUs}")
        }
        val events = try {
            Phase5Protocol.parseInputEvents(payload)
        } catch (t: Throwable) {
            inputDropped.incrementAndGet()
            say("P5 input parse failed ${t.javaClass.simpleName}: ${t.message}")
            return
        }
        for (e in events) {
            when (e) {
                is Phase5Protocol.InputEvent.Move -> {
                    inputApplied.incrementAndGet()
                    main.post { desktop?.setCursor(e.x, e.y) ?: Unit }
                    // No forced redraw here: the view has not re-rendered yet, so a redraw would only
                    // encode a duplicate of the old picture and fill the encoder queue (measured lag).
                }
                is Phase5Protocol.InputEvent.Button -> {
                    inputApplied.incrementAndGet()
                    // Typing/click urgency: the next composed frame skips the governor's fps
                    // slot, so a click reacts at once even at 15-30 fps sustained pacing.
                    encoder?.inputUrgent()
                    main.post { desktop?.pointerButton(e.button, e.down, e.x, e.y) ?: Unit }
                }
                is Phase5Protocol.InputEvent.Wheel -> {
                    inputApplied.incrementAndGet()
                    encoder?.inputUrgent()
                    main.post { desktop?.wheel(e.delta, e.x, e.y) ?: Unit }
                }
                is Phase5Protocol.InputEvent.Key -> {
                    inputApplied.incrementAndGet()
                    encoder?.inputUrgent()
                    if (e.down) {
                        val pr = Probe(e.tPcUs, tRecvUs)
                        probe.set(pr)
                        // Audit B-139b: this ran (logcat + file append) on the session thread
                        // for every keystroke; debug builds keep the probe timeline.
                        if (BuildConfig.DEBUG) say("P5PROBE keydown vk=${e.vk} probe armed")
                        val dr = directRenderer
                        if (dr != null) {
                            // B-175: no view and no display tick. Stamp the dispatch here and
                            // let the renderer draw at once; it sets tDrawUs before syncAndDraw.
                            pr.tDispatchUs = System.nanoTime() / 1000
                            if (composeView != null) {
                                val q = Q2().also { it.keyUs = pr.tDispatchUs }
                                q2.set(q)
                                composeView?.flash()
                            }
                            dr.keyDown()
                        } else {
                            main.post {
                                pr.tDispatchUs = System.nanoTime() / 1000
                                val handled = desktop?.key(true, Phase5Protocol.vkToKeycode(e.vk), e.scan, Phase5Protocol.modsToMetaState(e.mods)) ?: false
                                if (!handled && Phase5Protocol.vkToKeycode(e.vk) != 0) {
                                    say("P5 key vk=${e.vk} code=${Phase5Protocol.vkToKeycode(e.vk)} NOT handled by the view")
                                }
                            }
                            if (Phase12Tuning.inputTriggeredFrame) {
                                // Profile 1 lets the view draw the flash first; profiles 2/3 may
                                // queue an immediate and/or a second redraw.
                                for (delay in Phase12Tuning.redrawDelaysMs()) {
                                    main.postDelayed({ encoder?.redrawNow() }, delay.toLong())
                                }
                            }
                        }
                    } else {
                        main.post {
                            desktop?.key(false, Phase5Protocol.vkToKeycode(e.vk), e.scan, Phase5Protocol.modsToMetaState(e.mods))
                            // Audit B-139b + privacy: the keyup line used to log the typed
                            // TEXT. Content never goes to the log again; debug builds get
                            // the vk only.
                            if (BuildConfig.DEBUG) say("P5 keyup vk=${e.vk}")
                        }
                    }
                }
                Phase5Protocol.InputEvent.ReleaseAll -> {
                    inputApplied.incrementAndGet()
                    requestReleaseAll("PC release-all")
                }
            }
        }
    }

    private fun requestReleaseAll(why: String) {
        say("P5 release-all requested ($why)")
        val counts = AtomicReference<Pair<Int, Int>>(Pair(0, 0))
        val l = java.util.concurrent.CountDownLatch(1)
        main.post {
            try { counts.set(desktop?.releaseAll() ?: Pair(0, 0)) } finally { l.countDown() }
        }
        try { l.await(1, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Throwable) {}
        say("P5 release-all done keys=${counts.get().first} buttons=${counts.get().second}")
        encoder?.redrawNow()
    }

    // ---------------------------------------------------------------- control in

    /** Send one control line to the PC (Phase 11: cam-on / cam-off for the webcam + mic). */
    fun sendControl(text: String): Boolean {
        if (!running.get()) return false
        writer.push(Phase4Protocol.Message.create(Phase4Protocol.CH_CONTROL, text.toByteArray()))
        say("P5 -> PC control \"$text\"")
        return true
    }

    // B-115: CLOSED unless the caller proves the PC is paired. A default of `true` was the
    // gate hole that let an unapproved PC start video while the pairing code was on screen.
    fun onControlMessage(text: String, gateOpen: Boolean = false) {
        val trimmed = text.trim()
        if (trimmed.startsWith("pong ")) {
            val stamp = trimmed.removePrefix("pong ").trim().toLongOrNull()
            if (stamp != null) {
                val rtt = ((System.nanoTime() / 1000) - stamp) / 1000
                if (rtt in 0..60_000) lastRttMs.set(rtt)
            }
            return
        }
        when (val c = Phase5Protocol.parseControl(text)) {
            Phase5Protocol.Control.NeedKeyframe -> {
                say("P5 PC asked for a keyframe (link loss)")
                encoder?.requestKeyframe()
            }
            Phase5Protocol.Control.ReleaseAll -> requestReleaseAll("PC release-all message")
            Phase5Protocol.Control.VideoOn -> {
                // B-047: only a PC past the channel gate may start video.
                if (!gateOpen) {
                    say("P5 video-on refused (gate not open)")
                } else {
                    say("P5 video-on received")
                    enableVideo("video-on")
                }
            }
            is Phase5Protocol.Control.ClockSyncRequest -> {
                val tPhone = System.nanoTime() / 1000
                writer.push(
                    Phase4Protocol.Message.create(
                        Phase4Protocol.CH_CONTROL, "csr ${c.pcStamp} $tPhone".toByteArray()
                    )
                )
            }
            is Phase5Protocol.Control.Display -> {
                // D8: the PC picks the desktop size from its window aspect and sends it before
                // video-on. Only valid before the shell exists; the encoder and shell take it.
                val (w, h) = c.w to c.h
                if (w < 640 || h < 360 || w > 2560 || h > 1600 || w % 2 != 0 || h % 2 != 0) {
                    say("P5 display ${w}x$h ignored (out of range or odd)")
                } else if (videoGate.get()) {
                    say("P5 display ${w}x$h ignored (video already on)")
                } else {
                    wantedW = w
                    wantedH = h
                    say("P5 display requested ${w}x$h")
                }
            }
            is Phase5Protocol.Control.PcVideoStats -> {
                // Audit row 25 / T15-4 item 3 (adaptive bitrate): the PC's per-second video
                // stats feed the encoder bitrate instead of only being logged. Pure policy
                // in Phase5Abr; the change is a runtime MediaCodec parameter (no rebuild),
                // and every down-step requests a keyframe so the decoder resyncs after a
                // stall. `p12abr:0` disables it for the rule-zero A/B.
                val s = Phase5Abr.parseVq(c.text)
                if (s == null) {
                    say("P5 PCVID ${c.text.take(60)}")
                } else if (!Phase12Tuning.abrOn) {
                    if (abrLoggedOff++ % 10 == 0) say("P5 ABR off (p12abr:0) pcFps=${"%.1f".format(s.fps)} dropped=${s.dropped}")
                } else {
                    val now = SystemClock.elapsedRealtime()
                    val (next, d) = Phase5Abr.step(abrState, now, s, planBitrate, activeFps.toDouble())
                    abrState = next
                    if (d is Phase5Abr.Decision.Set) {
                        activeBitrate = d.bitrate
                        encoder?.setTargetBitrate(d.bitrate)
                        if (d.keyframe) requestKeyframe("abr drop to ${d.bitrate}")
                        say("P5 ABR -> ${d.bitrate / 1_000_000} Mbps kf=${d.keyframe} (pcFps=${"%.1f".format(s.fps)} dropped=${s.dropped})")
                    }
                }
            }
            is Phase5Protocol.Control.Unknown -> say("P5 control unknown \"${c.text.take(40)}\"")
        }
    }

    // ---------------------------------------------------------------- threads

    private fun drainLoop() {
        var wrote = false
        while (draining.get()) {
            val n = try { writer.emitOne() } catch (t: Throwable) {
                say("P5 drain write failed ${t.javaClass.simpleName}")
                break
            }
            if (n == null) {
                if (wrote) {
                    try { out.flush() } catch (_: Throwable) {}
                    wrote = false
                }
                try { Thread.sleep(1) } catch (_: InterruptedException) { break }
            } else wrote = true
        }
    }

    private fun statsLoop() {
        while (running.get()) {
            try { Thread.sleep(STATS_INTERVAL_MS) } catch (_: InterruptedException) { break }
            if (!running.get()) break
            // Link RTT for Settings: the PC echoes this stamp in a `pong` control line.
            try {
                val stamp = System.nanoTime() / 1000
                writer.push(
                    Phase4Protocol.Message.create(
                        Phase4Protocol.CH_CONTROL, "ping $stamp".toByteArray(),
                    ),
                )
            } catch (t: Throwable) {
                say("P5 ping push failed ${t.javaClass.simpleName}")
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastVstat >= STATS_INTERVAL_MS) {
                lastVstat = now
                say("P5 VSTAT ${statsLine()}")
            }
            if (keyframeWatchdog.expired(now)) {
                restartVideo("no keyframe 1 s after a sync-frame request")
            }
        }
    }

    fun statsLine(): String {
        val d = desktop
        val stats = d?.stats() ?: "shell=down"
        return "sent=${sentFrames.get()} bytes=${sentBytes.get()} dropped=${dropped.get()} " +
            "keyreq=${keyframeRequests.get()} keyRestarts=${encoderRestarts.get()} " +
            "keyreqSent=${encoder?.stats() ?: ""} " +
            "inApplied=${inputApplied.get()} inDropped=${inputDropped.get()} $stats"
    }

    /** RTT of the PC link in whole milliseconds; -1 until the first pong arrives. */
    fun rttMs(): Long = lastRttMs.get()

    /** The live shell, for the Phase-6 harness bridge. */
    fun shell(): ShellRoot? = desktop?.shell()

    /** Harness readback (`p5text`): the EditText's real content plus the counters. */
    fun debugText(): String {
        val ref = java.util.concurrent.atomic.AtomicReference("(desktop down)")
        val l = java.util.concurrent.CountDownLatch(1)
        main.post {
            try {
                val d = desktop
                ref.set("text=\"${(d?.inputText() ?: "").replace("\n", "\\n").take(200)}\" ${d?.stats() ?: ""}")
            } finally { l.countDown() }
        }
        try { l.await(1, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Throwable) {}
        return "P5 ${ref.get()} sent=${sentFrames.get()} dropped=${dropped.get()} inApplied=${inputApplied.get()}"
    }
}
