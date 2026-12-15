package dev.unifieddesktop.app

/**
 * Phase 12 latency switches (B-051/B2). Every switch is off by default so a BEFORE run and an
 * AFTER run use the same build - except TCP_NODELAY, which B-152 ships ON by default (profile 0
 * still turns it off for an A/B run). The harness sets a named profile with
 * `phase4x p12lat:0|1|2|3`; encoder keys are read at the next video start, so the link is
 * restarted for an A/B run.
 *
 * Profiles (each one builds on 1):
 *   0  off (Phase 5 behaviour)
 *   1  A8: QTI slice spacing 4, one redraw 8 ms after a key, TCP_NODELAY
 *   2  1 plus slice spacing 1 (smaller slices) and an immediate redraw
 *   3  2 plus a second redraw 8 ms later (first one may still be the pre-key picture)
 *
 * Already on since Phase 5 and therefore not switched here: no B-frames, KEY_LOW_LATENCY,
 * Qualcomm low-latency vendor key, 60 fps pacing, 2-frame video queue cap, keyframe on
 * queue pressure, TCP_NODELAY on the PC side.
 */
object Phase12Tuning {
    /** B-152: the shipped TCP_NODELAY default; the field initializer uses it so a test can pin it. */
    const val DEFAULT_TCP_NO_DELAY = true

    /** Slice output on the encoder (smaller access units, less waiting for a full frame). */
    @Volatile var lowLatencyEncoder = false
        private set

    /** Queue redraw(s) right after a key is dispatched, so the flash frame leaves at once. */
    @Volatile var inputTriggeredFrame = false
        private set

    /** TCP_NODELAY on the phone's TLS socket (the PC already sets it). B-152: ON by default;
     *  profile 0 still turns it off for an A/B run. */
    @Volatile var tcpNoDelay = DEFAULT_TCP_NO_DELAY
        private set

    /** Rows per QTI slice; 0 leaves the vendor key out. */
    @Volatile var sliceRows = 4
        private set

    /**
     * Audit A-18: intra-refresh probe. `KEY_INTRA_REFRESH_PERIOD` spreads an I-frame's cost
     * over many frames so one keyframe never lands whole in a frame. OFF by default: some
     * encoders list keys they then reject (B-056), and it is applied through the encoder's
     * optional-key drop ladder, so turning it on must be an A/B measurement on the phone
     * (harness `p12ir:<period-mbs>`, 0 = off), never a silent default.
     */
    @Volatile var intraRefreshPeriod = 0
        private set

    /**
     * T15-4 item 3: the adaptive-bitrate switch (audit row 25). Default ON - the policy
     * only reacts to the PC's measured `vq` stats and never exceeds the plan ceiling.
     * The live A/B (BEFORE/AFTER typing tables per rule zero) uses `p12abr:0|1`; if the
     * AFTER table is worse, the manager compares and the default flips.
     */
    @Volatile var abrOn = true // T15-4 item 3: shipped default; the live A/B tables are the manager gate
        private set

    /** Delay of the first input redraw; 8 ms lets the view draw the flash first. */
    @Volatile var inputRedrawDelayMs = 8
        private set

    /** Send a second redraw one 8 ms frame later (profile 3). */
    @Volatile var inputRedrawTwice = false
        private set

    /**
     * B-173 C2: KEY_OPERATING_RATE = Short.MAX_VALUE tells the codec the app wants it running
     * unthrottled. ON by default since the phone A/B (p50 99.3 -> 86.9 ms, gl>encoded
     * 36.6 -> 26.3 ms); `p12:oprate:0` turns it off for a BEFORE run. It stays in the
     * optional-key drop ladder, so a codec that rejects it keeps the rest of the set.
     */
    @Volatile var operatingRateMax = true
        private set

    /**
     * B-173 C5: request a 90 Hz refresh for the desktop VirtualDisplay
     * (VirtualDisplayConfig.Builder.setRequestedRefreshRate on API 34+) and run the encoder
     * plan at 90 fps. OFF by default; `p12:vdhz:0|1` switches it with no reinstall. Both
     * consumers read it when video starts (display creation and encoder configure), so set
     * the flag BEFORE each run.
     */
    @Volatile var vdhz90Hz = false
        private set

    /**
     * B-175 proof: draw the desktop ourselves with HardwareRenderer straight into the
     * encoder's input surface, with no VirtualDisplay and no GL thread. Debug-only; the
     * session gates it on BuildConfig.DEBUG. OFF by default; `p12:directdraw:0|1`.
     */
    @Volatile var directdraw = false
        private set

    /**
     * B-175 Q2: Compose an ImageReader surface (a small VirtualDisplay with a Presentation)
     * into the direct frame. Only used together with [directdraw]. OFF by default;
     * `p12:compose:0|1`.
     */
    @Volatile var composeProbe = false
        private set

    /**
     * B-176 Part 1: coalesce image-driven compose draws (at most one queued) so a key's
     * draw does not wait behind a backlog. OFF by default; `p12:composecoalesce:0|1`.
     */
    @Volatile var composeCoalesce = false
        private set

    /**
     * B-176 Part 1: pace image-driven compose draws at ~30 fps (key draws always go at
     * once). The continuous animation otherwise keeps the encoder input queue full and the
     * key's frame waits behind it. OFF by default; `p12:composepace:0|1`.
     */
    @Volatile var composePace = false
        private set

    /** B-176 Part 2: keep KEY_LOW_LATENCY and the QTI low-latency vendor key (default ON). */
    @Volatile var encLowLatencyKeys = true
        private set

    /** B-176 Part 2: keep KEY_PRIORITY=0 (default ON). */
    @Volatile var encPriority = true
        private set

    /** B-176 Part 2: QTI slice spacing 1 instead of 4 (default OFF). */
    @Volatile var sliceOne = false
        private set

    /** B-176 Part 2: encode 1600x900 in direct mode for the size test (default OFF). */
    @Volatile var smallEncode = false
        private set

    /**
     * B-177 Part 2: in direct+compose mode, skip an animation frame while 1 frame is still in
     * the encoder (no output yet); keep only the newest image and draw it when the in-flight
     * frame comes out. A key/click frame is always drawn. OFF by default;
     * `p12:inflight1:0|1`.
     */
    @Volatile var inflight1 = false
        private set

    /** B-177 Part 2: the same limit with 2 frames in flight. OFF by default; `p12:inflight2`. */
    @Volatile var inflight2 = false
        private set

    /**
     * B-179 Part 2: draw the REAL shell straight into the encoder (the VirtualDisplay then
     * feeds an ImageReader, not the encoder). Debug only; OFF by default; `directshell`.
     */
    @Volatile var directShell = false
        private set

    /** B-179 diagnostic: once a second draw the shell into a software Bitmap and log the
     *  number of pixels that differ from the fill colour. OFF by default; `shelldiag`. */
    @Volatile var shellDiag = false
        private set

    /**
     * B-179 follow-up: with directshell, detach the Presentation display's surface
     * (VirtualDisplay.setSurface(null)) after the shell laid out, so the system does not
     * compose the shell a second time. Debug only, only read with directshell; OFF by
     * default; `shellnodisp`.
     */
    @Volatile var shellNoDisplay = false
        private set

    /**
     * B-178 S1: cap one outgoing frame at this many bytes (the receiver joins MORE_FOLLOWS
     * chunks). 0 means MAX_FRAME_PAYLOAD (65536). OFF by default; `p12:smallchunk:0|1`
     * sets 16384 and `p12:smallchunk8:0|1` sets 8192.
     */
    @Volatile var chunkBytes = 0
        private set

    /** B-178 diagnostic: log one line per socket read with the time since the last write. */
    @Volatile var sockTrace = false
        private set

    /** B-178: the chunk cap the writer uses; MAX_FRAME_PAYLOAD when no flag is on. */
    fun videoChunkBytes(): Int =
        if (chunkBytes in 1024..Phase4Protocol.MAX_FRAME_PAYLOAD) chunkBytes else Phase4Protocol.MAX_FRAME_PAYLOAD

    /** B-177 Part 2: how many submitted frames may wait for encoder output; 0 = no limit. */
    fun inflightLimit(): Int = when {
        inflight2 -> 2
        inflight1 -> 1
        else -> 0
    }

    /** Last profile applied, for logs and tests. */
    @Volatile var profile = 0
        private set

    /**
     * B-173 harness switch for the Part-2 candidates, so an A/B never needs a reinstall.
     * Returns false for an unknown name (the caller then logs the known set).
     */
    fun setFlag(name: String, on: Boolean): Boolean = when (name.trim().lowercase()) {
        "oprate" -> { operatingRateMax = on; true }
        "vdhz" -> { vdhz90Hz = on; true }
        "directdraw" -> { directdraw = on; true }
        "compose" -> { composeProbe = on; true }
        "composecoalesce" -> { composeCoalesce = on; true }
        "composepace" -> { composePace = on; true }
        "lowlat" -> { encLowLatencyKeys = on; true }
        "prio" -> { encPriority = on; true }
        "slice1" -> { sliceOne = on; true }
        "smallenc" -> { smallEncode = on; true }
        "inflight1" -> { inflight1 = on; true }
        "inflight2" -> { inflight2 = on; true }
        "directshell" -> { directShell = on; true }
        "shelldiag" -> { shellDiag = on; true }
        "shellnodisp" -> { shellNoDisplay = on; true }
        "smallchunk" -> { chunkBytes = if (on) 16384 else 0; true }
        "smallchunk8" -> { chunkBytes = if (on) 8192 else 0; true }
        "socktrace" -> { sockTrace = on; true }
        else -> false
    }

    /**
     * Pure: the encoder fps for a quality plan under the vdhz flag - 90 when the flag is on
     * (never lower than the plan asked for), the plan's own fps otherwise.
     */
    fun encoderFps(planFps: Int, vdhz: Boolean): Int =
        if (vdhz) maxOf(90, planFps) else planFps

    fun setAll(on: Boolean) = setProfile(if (on) 1 else 0)

    fun setProfile(p: Int) {
        when (p) {
            0 -> apply(false, 4, 8, false)
            1 -> apply(true, 4, 8, false)
            2 -> apply(true, 1, 0, false)
            3 -> apply(true, 1, 0, true)
            else -> return
        }
        profile = p
    }

    /** Parse the harness argument. Unknown or out-of-range values change nothing. */
    fun configure(spec: String): Boolean {
        val p = spec.trim().toIntOrNull() ?: return false
        if (p !in 0..3) return false
        setProfile(p)
        return true
    }

    /**
     * Audit A-18: set the intra-refresh period in macroblocks per frame, or 0 to leave the
     * key out entirely (the default). Returns true when the value was accepted.
     */
    fun setIntraRefresh(periodMacroblocks: Int): Boolean {
        if (periodMacroblocks !in 0..100_000) return false
        intraRefreshPeriod = periodMacroblocks
        return true
    }

    /** T15-4 item 3: ABR on/off for the rule-zero A/B (`p12abr:0|1`). */
    fun setAbr(on: Boolean) {
        abrOn = on
    }

    private fun apply(encoder: Boolean, rows: Int, delayMs: Int, twice: Boolean) {
        lowLatencyEncoder = encoder
        inputTriggeredFrame = encoder
        tcpNoDelay = encoder
        sliceRows = rows
        inputRedrawDelayMs = delayMs
        inputRedrawTwice = twice
    }

    /**
     * Redraw delays for one key-down, relative to dispatch. Empty means no input-triggered
     * frame. Pure so the profile plan is testable without an encoder.
     */
    fun redrawDelaysMs(): IntArray {
        if (!inputTriggeredFrame) return IntArray(0)
        val first = inputRedrawDelayMs.coerceAtLeast(0)
        return if (inputRedrawTwice) intArrayOf(first, first + 8) else intArrayOf(first)
    }

    fun describe(): String =
        "P12TUNING profile=$profile encoder=$lowLatencyEncoder inputFrame=$inputTriggeredFrame " +
            "nodelay=$tcpNoDelay slices=$sliceRows redrawMs=${redrawDelaysMs().joinToString(",")} " +
            "oprate=$operatingRateMax vdhz=$vdhz90Hz directdraw=$directdraw compose=$composeProbe coalesce=$composeCoalesce pace=$composePace " +
            "lowlat=$encLowLatencyKeys prio=$encPriority slice1=$sliceOne smallenc=$smallEncode " +
            "inflight=${inflightLimit()} chunk=${videoChunkBytes()} socktrace=$sockTrace " +
            "directshell=$directShell shelldiag=$shellDiag shellnodisp=$shellNoDisplay"
}
