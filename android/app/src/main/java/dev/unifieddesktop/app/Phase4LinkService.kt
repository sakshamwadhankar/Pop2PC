package dev.unifieddesktop.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.ActivityManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Phase-4 link foreground service (B-027/B-033/B-035 answer): one session side of the
 * PC link. Owns the Wi-Fi TCP server (port 47600), the TLS 1.3 session with the PC,
 * the 6-digit pairing prompt (notification Yes/No - a real tap on the phone UI), the
 * trusted-PC store, NSD advertising, and the bench echo engine. The AOA accessory mode
 * reuses the same session engine over the accessory streams (item 8).
 */
class Phase4LinkService : Service() {
    /** The desktop outlives a replaceable TLS transport until the user explicitly stops the link. */
    internal val desktopRuntime = Phase10Runtime()
    private val sessionGuard = Any()
    @Volatile private var currentLive: LiveSession? = null
    @Volatile private var currentPhase5: Phase5Session? = null
    @Volatile private var sessionWakeLock: PowerManager.WakeLock? = null
    @Volatile private var trimLevel = 0
    @Volatile private var governorStage = Phase10GovernorStage.NORMAL
    private var governorThread: Thread? = null
    private var stopping = false

    companion object {
        const val TAG = "Phase4"
        const val PORT = 47600
        const val NSD_TYPE = "_udlink._tcp."
        // D12: the service instance name the PC's discovery screen shows; the service
        // TYPE stays `_udlink._tcp` (protocol-level, both sides ship together).
        const val NSD_NAME = "PopToPC"

        /**
         * B-127 decision (manager 2026-11-07): a DEBUG-ONLY thermal injection so the D22
         * hot-stage paired-proof can be captured on demand — the framework override never
         * reaches this governor (PowerManager.currentThermalStatus ignores it, verified
         * live in T13-8). Set only through the debug harness broadcast (`p10:thermal N`;
         * Phase4Dispatch checks BuildConfig.DEBUG and ignores the action in release
         * builds). It never touches the real thermal signal path: null means the governor
         * reads the PowerManager exactly as shipped.
         */
        @Volatile
        var debugThermalOverride: Int? = null
            private set

        const val ACTION_START = "dev.unifieddesktop.app.p4.START"
        const val ACTION_STOP = "dev.unifieddesktop.app.p4.STOP"
        const val ACTION_STATUS = "dev.unifieddesktop.app.p4.STATUS"
        const val ACTION_PAIR_YES = "dev.unifieddesktop.app.p4.PAIR_YES"
        const val ACTION_PAIR_NO = "dev.unifieddesktop.app.p4.PAIR_NO"
        const val ACTION_FORGET = "dev.unifieddesktop.app.p4.FORGET"
        const val ACTION_ACCESSORY = "dev.unifieddesktop.app.p4.ACCESSORY"

        /**
         * Phase-5 dev probe: run the desktop+encoder pipeline with a discarding sink, so
         * the video chain can be verified on the phone without a PC attached.
         */
        const val ACTION_P5TEST = "dev.unifieddesktop.app.p5.TEST"

        /** Debug builds only (guard enforced by the caller). Null clears the override. */
        fun setDebugThermalOverride(v: Int?) {
            debugThermalOverride = v
        }

        private val running = AtomicBoolean(false)
        private val lastState = AtomicReference("idle")
        private var serverThread: Thread? = null
        private var serverSocket: SSLServerSocket? = null
        private var nsdManager: NsdManager? = null
        private var nsdListener: NsdManager.RegistrationListener? = null
        private val pendingPairing = AtomicReference<Pairing?>(null)
        /** Audit B-144: prompt rate limit for unauthenticated pairing attempts. */
        @Volatile private var pairingThrottle = PairingThrottle.initial()
        private val liveSessions = java.util.concurrent.ConcurrentHashMap.newKeySet<LiveSession>()
        private val sessionIds = AtomicLong(0)
        /** elapsedRealtime when the current PC became paired; 0 while not connected. */
        private val connectedSince = AtomicLong(0)

        /** The live service, for the in-app consent hand-off (Phase 11 D-b). */
        @Volatile private var instance: Phase4LinkService? = null

        /** The foreground type that actually worked on this phone (connectedDevice or dataSync). */
        @Volatile private var foregroundBaseType = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE

        /**
         * Phase 11 D-b: the MediaProjection consent result arrives in HarnessActivity. The
         * service must be foreground with the mediaProjection type before getMediaProjection.
         */
        fun audioConsentReady(resultCode: Int, data: Intent?) {
            val svc = instance
            if (svc == null || !running.get()) {
                Log.w(TAG, "P11AUDIO consent but link service is not running")
                return
            }
            svc.handleAudioConsent(resultCode, data)
        }

        /** Open AOA accessory FD handed over by the USB attach path (manager 21:55). */
        @Volatile private var accessoryPfd: ParcelFileDescriptor? = null

        /** Supervisor thread that force-closes dead session sockets (manager review). */
        private var watchdogThread: Thread? = null

        /** Latest state line, for the harness STATUS action. */
        @Synchronized fun stateLine(): String = lastState.get()

        /** T15-4 item 2: the in-memory log ring; flushed in bulk at session end. */
        internal val sayRing = SayRing()

        @Synchronized fun isRunning(): Boolean = running.get()

        /** Live session sockets; the harness `status` action and the stop proof use it. */
        fun liveCount(): Int = liveSessions.size

        /** True while an AOA accessory FD is held (USB attach user path). */
        fun accessoryOpen(): Boolean = accessoryPfd != null

        /** The 6-digit code the user must compare, or null when no PC is pairing. */
        fun pairingCode(): String? = pendingPairing.get()?.codeShown

        /** When the current PC connected (elapsedRealtime), or 0 when none is connected. */
        fun connectedSinceMs(): Long = connectedSince.get()

        /**
         * What the live PC link runs over: the socket's local interface. adb-forwarded
         * loopback is USB; rndis/usb/eth is USB tethering; wlan is Wi-Fi.
         */
        fun linkLabel(): String? = liveSessions.firstOrNull()?.let { live ->
            try {
                val a = live.sock.localAddress ?: return@let null
                if (a.isLoopbackAddress) return@let "USB"
                val name = java.net.NetworkInterface.getByInetAddress(a)?.name?.lowercase().orEmpty()
                when {
                    name.contains("wlan") -> "Wi-Fi"
                    name.contains("usb") || name.contains("rndis") || name.startsWith("eth") ->
                        "USB tethering"
                    a.isSiteLocalAddress -> "Local network"
                    else -> "Network"
                }
            } catch (_: Throwable) {
                null
            }
        }

    /** A plain, user-safe failure line for the home screen, or null. */
    fun lastFailure(): String? = lastState.get().let { s ->
        if (s.contains("FAIL", ignoreCase = true) || s.contains("refused", ignoreCase = true)) {
            "The connection stopped unexpectedly. Try again."
        } else null
    }

    /**
     * Audit B-142 (pure): should a forget with [fprPrefix] ("" = forget-all) cut the
     * live session whose stored fingerprint is [sessionFpr]? Case-insensitive, matching
     * the trust store's uppercase-prefix forget rule.
     */
    fun forgetShouldClose(fprPrefix: String, sessionFpr: String): Boolean =
        sessionFpr.startsWith(fprPrefix.uppercase())
    }

    /**
     * One accepted session socket as seen from outside its thread: the watchdog and
     * stopAll can force-close it so a thread blocked in read()/write() on a dead or
     * stalled link wakes up and logs SESSION_END.
     */
    class LiveSession(
        val sock: SSLSocket,
        val peerHex: String,
        val fingerprintHex: String,
        val id: Long,
    ) {
        @Volatile var lastInboundMs: Long = SystemClock.elapsedRealtime()

        /** The dead-link rule applies only after the session is paired (item 10 failover). */
        @Volatile var armed = false
        val closed = AtomicBoolean(false)
    }

    class Pairing(val codeShown: String, val clientFprHex: String) {
        val gate = java.util.concurrent.CountDownLatch(1)
        val decision = AtomicReference<Boolean?>(null)
        fun resolve(yes: Boolean) {
            decision.compareAndSet(null, yes)
            gate.countDown()
        }
    }

    // ------------------------------------------------------------ lifecycle

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startAll()
            ACTION_STOP -> stopAll()
            ACTION_STATUS -> say("status running=${running.get()} live=${liveSessions.size} last=$lastState pair=${pendingPairing.get() != null} acc=${accessoryPfd != null}")
            ACTION_PAIR_YES -> {
                // B-044: make the delivery path visible in p4.log. Cancel first: the answer
                // is in, so the heads-up must not linger.
                cancelPairingNotification()
                say("PAIR_YES action received (pending=${pendingPairing.get() != null})")
                pendingPairing.get()?.resolve(true)
            }
            ACTION_PAIR_NO -> {
                cancelPairingNotification()
                say("PAIR_NO action received (pending=${pendingPairing.get() != null})")
                pendingPairing.get()?.resolve(false)
            }
            ACTION_FORGET -> {
                val fpr = intent.getStringExtra("fpr") ?: ""
                val n = if (fpr.isEmpty()) {
                    val rows = Phase4Crypto.trustedList(this)
                    var c = 0
                    for (r in rows) if (Phase4Crypto.trustedForget(this, r.first.take(3))) c++
                    c
                } else if (Phase4Crypto.trustedForget(this, fpr)) 1 else 0
                // Audit B-142: forgetting must also cut the live connection (the contract
                // Phase4Crypto documents). An unpinned-but-connected PC kept a fully open
                // gate until its socket died on its own.
                var closed = 0
                val pfx = fpr.uppercase()
                for (s in liveSessions) {
                    if (forgetShouldClose(pfx, s.fingerprintHex)) {
                        forceClose(s, "forgotten")
                        closed++
                    }
                }
                say("FORGET count=$n closed=$closed prefixOrEmpty=${fpr.take(6)} pins=${Phase4Crypto.trustedList(this).size}")
            }
            ACTION_ACCESSORY -> adoptAccessory(intent)
            ACTION_P5TEST -> Thread({ p5SelfTest(intent.getIntExtra("seconds", 10)) }, "p5-selftest").start()
            else -> say("onStartCommand unknown action=${intent?.action}")
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?) = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Do not call stopSelf here: swiping the launcher task is not an explicit session stop.
        // START_NOT_STICKY is intentional; an OS kill must not resurrect a user-stopped link.
        say("TASK_REMOVED service kept alive running=${running.get()} live=${liveSessions.size}")
        super.onTaskRemoved(rootIntent)
    }

    override fun onTrimMemory(level: Int) {
        trimLevel = level
        say("TRIM_MEMORY level=$level")
        super.onTrimMemory(level)
    }

    override fun onDestroy() {
        stopping = true
        instance = null
        try { stopAll() } catch (t: Throwable) { say("DESTROY stop failed ${t.javaClass.simpleName}") }
        releaseSessionWakeLock("service destroyed")
        super.onDestroy()
    }

    private fun acquireSessionWakeLock(sessionId: Long) {
        synchronized(sessionGuard) {
            if (sessionWakeLock?.isHeld == true) return
            val pm = getSystemService(PowerManager::class.java)
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "unified-desktop:session")
            wl.setReferenceCounted(false)
            wl.acquire()
            sessionWakeLock = wl
            say("WAKELOCK acquire session=$sessionId")
        }
    }

    private fun releaseSessionWakeLock(why: String) {
        synchronized(sessionGuard) {
            val wl = sessionWakeLock ?: return
            try { if (wl.isHeld) wl.release() } catch (_: Throwable) {}
            sessionWakeLock = null
            say("WAKELOCK release why=$why")
        }
    }

    private fun releaseSessionWakeLockIfIdle(why: String) {
        if (liveSessions.isEmpty()) releaseSessionWakeLock(why)
    }

    private fun startGovernor() {
        if (governorThread?.isAlive == true) return
        governorThread = Thread({ governorLoop() }, "p10-governor").also { it.start() }
    }

    private fun governorLoop() {
        val am = getSystemService(ActivityManager::class.java)
        val pm = getSystemService(PowerManager::class.java)
        val info = ActivityManager.MemoryInfo()
        var lastLoggedOverride: Int? = null
        // Audit A-21: consecutive healthy samples before the ladder walks back one rung.
        var healthyStreak = 0
        while (running.get()) {
            try {
                if (currentLive == null && !desktopRuntime.isUp()) {
                    governorStage = Phase10GovernorStage.NORMAL
                    healthyStreak = 0
                    Thread.sleep(2_000L)
                    continue
                }
                if (debugThermalOverride != lastLoggedOverride) {
                    lastLoggedOverride = debugThermalOverride
                    say("GOVERNOR debug thermal override=$lastLoggedOverride (debug build only; null = the real PowerManager signal)")
                }
                am.getMemoryInfo(info)
                val input = Phase10GovernorInput(
                    lowMemory = info.lowMemory,
                    trimLevel = trimLevel,
                    memAvailableKb = info.availMem / 1024L,
                    thermalStatus = ThermalInjection.effectiveThermal(
                        if (android.os.Build.VERSION.SDK_INT >= 29) pm.currentThermalStatus else 0,
                        debugThermalOverride,
                    ),
                    desktopVisible = desktopRuntime.isUp(),
                    planFps = QualityPref.plan(this).fps,
                )
                val d = Phase10Governor.next(governorStage, input)
                if (d.action !is Phase10GovernorAction.None) {
                    governorStage = d.next
                    healthyStreak = 0
                    applyGovernor(d, input)
                } else if (Phase10Governor.pressure(input) == null) {
                    healthyStreak++
                    // Audit A-21: undo one ladder rung after RECOVERY_STREAK calm samples
                    // (about 10 s) so a hot spell does not keep the session slow forever.
                    if (healthyStreak >= Phase10Governor.RECOVERY_STREAK) {
                        val r = Phase10Governor.recover(governorStage, input.planFps)
                        if (r != null && r.action !is Phase10GovernorAction.None) {
                            governorStage = r.next
                            healthyStreak = 0
                            applyGovernor(r, input)
                        }
                    }
                } else healthyStreak = 0
            } catch (t: Throwable) {
                say("GOVERNOR sample failed ${t.javaClass.simpleName}: ${t.message}")
            }
            try { Thread.sleep(2_000L) } catch (_: InterruptedException) { break }
        }
    }

    private fun applyGovernor(
        decision: Phase10GovernorDecision,
        input: Phase10GovernorInput,
    ) {
        val s = currentPhase5 ?: Phase5Dispatch.session()
        val measured = "low=${input.lowMemory} trim=${input.trimLevel} " +
            "availKb=${input.memAvailableKb} thermal=${input.thermalStatus} visible=${input.desktopVisible}"
        say("GOVERNOR action=${decision.action} trigger=${decision.trigger} $measured")
        when (val action = decision.action) {
            Phase10GovernorAction.StopHiddenWindows -> s?.shell()?.stopRenderingHiddenWindows()
            is Phase10GovernorAction.SetFps -> s?.setTargetFps(action.fps)
            Phase10GovernorAction.LowerResolution -> s?.governorLowerResolution()
            Phase10GovernorAction.WarnPc -> s?.governorWarnPc(decision.trigger)
            Phase10GovernorAction.RestoreResolution -> s?.governorRestoreResolution()
            Phase10GovernorAction.ResumeHiddenWindows -> s?.shell()?.resumeHiddenWindows()
            Phase10GovernorAction.None -> Unit
        }
    }

    private fun say(line: String) {
        Log.i(TAG, line)
        lastState.set(line)
        // T15-4 item 2 (B-139b, manager design): no disk I/O on the hot path at all - every
        // line lands in the in-memory ring and is flushed in one bulk write at session end
        // (debug builds also flush every FLUSH_EVERY lines for crash evidence).
        val periodic = sayRing.add(line, System.currentTimeMillis())
        if (BuildConfig.DEBUG && (periodic || sayRing.atCapacity)) flushRing("periodic")
    }

    /** One bulk write of the ring to files/p4/p4.log (session end / periodic debug flush). */
    private fun flushRing(why: String) {
        try {
            val f = File("${filesDir}/p4")
            f.mkdirs()
            val text = sayRing.drain()
            if (text.isNotEmpty()) File(f, "p4.log").appendText(text)
        } catch (_: Throwable) {}
    }

    /**
     * Audit B-141b / T15-4 item 4: Android 15 stops a `dataSync` foreground service after
     * 6 h per 24 h and calls this a few seconds before killing it (the `connectedDevice`
     * primary type has no such limit; this only fires on phones where the fallback
     * engaged). The pure ladder in [FgsTimeout] picks the recovery type: connectedDevice
     * if it ever worked here, else mediaProjection while desktop audio is being captured,
     * else the honest "Session paused" notification (a tap reopens the app; the desktop
     * runtime survives via Phase10Runtime). FGS types are documented on the manifest
     * service entry: connectedDevice | dataSync | mediaProjection.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        super.onTimeout(startId, fgsType)
        val type = FgsTimeout.recoveryType(
            connectedDeviceWorkedBefore =
                foregroundBaseType != ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            captureActive = Phase11Audio.isActive(),
            connectedDevice = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            mediaProjection = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
        )
        say("FGS onTimeout type=$fgsType -> recovery=${type ?: "notify-only"}")
        val n = buildNotification(
            if (type == null) "Session paused by Android" else "Continuing after Android timeout",
            if (type == null) "Reopen PopToPC (or restart the PC app) to continue the session."
            else "The desktop session continues; if it drops, reopen PopToPC.",
            false,
            withStop = true,
        )
        if (type == null) {
            try { getSystemService(NotificationManager::class.java).notify(47613, n) } catch (_: Throwable) {}
            return
        }
        try {
            startForeground(47600, n, type)
            if (type == ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE) {
                foregroundBaseType = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            }
            say("FGS re-promoted type=$type after onTimeout")
        } catch (t: Throwable) {
            say("FGS re-promote failed ${t.javaClass.simpleName}; session will end with the service")
        }
    }

    /** AOA hand-off: the attach path (activity or permission receiver) sends the open FD. */
    private fun adoptAccessory(intent: Intent) {
        val fd = intent.getIntExtra("fd", -1)
        if (fd < 0) {
            say("ACC adopt: no fd in intent")
            return
        }
        try { accessoryPfd?.close() } catch (_: Throwable) {}
        accessoryPfd = ParcelFileDescriptor.adoptFd(fd)
        say("ACC adopted fd=$fd m=${intent.getStringExtra("m")} model=${intent.getStringExtra("model")}")
    }

    /**
     * Phase-5 dev probe (ACTION_P5TEST): runs the whole desktop+compositor+encoder path
     * against a discarding sink and reports the counters, so the video chain is verifiable
     * on the real phone without a PC. It never touches the network.
     */
    private fun p5SelfTest(seconds: Int) {
        try {
            say("P5TEST begin seconds=$seconds")
            val sink = object : java.io.OutputStream() {
                override fun write(b: Int) {}
                override fun write(b: ByteArray, off: Int, len: Int) {}
            }
            val s = Phase5Session(this, sink, { line -> say(line) })
            val ok = s.start(true)
            say("P5TEST start ok=$ok")
            // Up to an hour: the App Center round needs one live local shell for many apps,
            // and the phone-side p6:shot path does not need a PC receiver window.
            Thread.sleep((seconds.coerceIn(1, 3600) * 1000).toLong())
            say("P5TEST ${s.statsLine()}")
            s.stop("self-test done")
            say("P5TEST end")
        } catch (t: Throwable) {
            say("P5TEST fail ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun channels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("ud_p4_pairing", "PC pairing", NotificationManager.IMPORTANCE_HIGH)
        )
        nm.createNotificationChannel(
            NotificationChannel("ud_p4_session", "PC session", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun startAll() {
        ensureIdentity()
        if (!running.compareAndSet(false, true)) {
            say("already running")
            return
        }
        stopping = false
        governorStage = Phase10GovernorStage.NORMAL
        connectedSince.set(0)
        channels()
        // Phase 11 D-c: the Android clipboard is the desktop clipboard; CH_CLIP carries it.
        Phase11Clip.start(this) { bytes ->
            currentPhase5?.writer?.push(Phase4Protocol.Message.create(Phase4Protocol.CH_CLIP, bytes))
        }
        serverThread = Thread({ serverLoop() }, "p4-tcp-server").also { it.start() }
        watchdogThread = Thread({ watchdogLoop() }, "p4-watchdog").also { it.start() }
        startGovernor()
        registerNsd()
        val n = buildNotification(
            "Looking for your PC",
            "Open the PC app, or connect a USB cable.",
            false
        )
        startForegroundCompat(n)
        say("START ok port=$PORT")
    }

    private fun stopAll() {
        say("STOP begin")
        stopping = true
        running.set(false)
        try { serverSocket?.close() } catch (_: Throwable) {}
        val live = liveSessions.toList()
        for (s in live) forceClose(s, "service stop")
        if (live.isNotEmpty()) say("STOP force-closed ${live.size} live session(s)")
        try { watchdogThread?.interrupt() } catch (_: Throwable) {}
        try { governorThread?.interrupt() } catch (_: Throwable) {}
        unregisterNsd()
        pendingPairing.get()?.resolve(false)
        cancelPairingNotification()
        stopForeground(STOP_FOREGROUND_REMOVE)
        currentPhase5 = null
        currentLive = null
        connectedSince.set(0)
        Phase11Clip.stop(this)
        Phase11Audio.unbindSink(null, "service stop")
        desktopRuntime.stop()
        Phase5Dispatch.bind(null)
        releaseSessionWakeLock("service stop")
        flushRing("service stop")
        stopSelf()
    }

    // ------------------------------------------------------------ dead-link watchdog

    /**
     * Force-close one session socket from the outside (watchdog or stopAll). SO_LINGER(0)
     * + shutdown + close so a thread blocked in write() on a stalled link gets an error
     * instead of hanging forever; the session thread then logs SESSION_END.
     */
    private fun forceClose(s: LiveSession, why: String) {
        if (!s.closed.compareAndSet(false, true)) return
        say("SESSION force-close ($why) peer=${s.peerHex}")
        try { s.sock.setSoLinger(true, 0) } catch (_: Throwable) {}
        try { s.sock.shutdownInput() } catch (_: Throwable) {}
        try { s.sock.shutdownOutput() } catch (_: Throwable) {}
        try { s.sock.close() } catch (_: Throwable) {}
    }

    /** One supervisor for all live sessions: nothing inbound for 15 s -> dead link. */
    private fun watchdogLoop() {
        while (running.get()) {
            try {
                val now = SystemClock.elapsedRealtime()
                for (s in liveSessions) {
                    if (s.armed && Phase4Protocol.watchdogExpired(s.lastInboundMs, now)) {
                        forceClose(s, "no inbound for ${Phase4Protocol.DEAD_TIMEOUT_MS / 1000} s")
                    }
                }
            } catch (_: Throwable) {}
            try { Thread.sleep(5_000) } catch (_: InterruptedException) { break }
        }
    }

    private fun startForegroundCompat(n: Notification) {
        try {
            startForeground(47600, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            foregroundBaseType = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            say("FGS type connectedDevice")
        } catch (t: Throwable) {
            // Some phones refuse connectedDevice without an attached device. The session
            // itself is the Phase-4 requirement (B-027); dataSync keeps it alive on those.
            Log.w(TAG, "FGS connectedDevice failed: $t")
            try {
                startForeground(47600, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                foregroundBaseType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                say("FGS fallback dataSync (${t.javaClass.simpleName})")
            } catch (t2: Throwable) {
                say("FGS FAILED both: ${t2.javaClass.simpleName}")
                throw t2
            }
        }
    }

    /**
     * Phase 11 D-b: Android 14+ requires the foreground service to carry the mediaProjection
     * type BEFORE getMediaProjection is called. The consent itself is the owner's dialog.
     */
    private fun handleAudioConsent(resultCode: Int, data: Intent?) {
        if (resultCode != android.app.Activity.RESULT_OK || data == null) {
            say("P11AUDIO consent denied code=$resultCode")
            return
        }
        val n = buildNotification(
            "Desktop audio capture",
            "Capturing this phone's desktop sound for the PC",
            false
        )
        try {
            startForeground(
                47600,
                n,
                foregroundBaseType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
            say("FGS type mediaProjection added")
        } catch (t: Throwable) {
            say("P11AUDIO mediaProjection FGS FAILED ${t.javaClass.simpleName}: ${t.message}")
            return
        }
        Phase11Audio.storeConsent(this, resultCode, data)
        Phase11Audio.startWithStoredConsent()
    }

    // ------------------------------------------------------------ identity

    private fun ensureIdentity() {
        val dir = File("${filesDir}/p4").apply { mkdirs() }
        val cert = File(dir, "phone-cert.der")
        val legacyKey = File(dir, "phone-key.pkcs8.b64")
        val ksMarker = File(dir, "phone-key.keystore")
        if (cert.exists() && (legacyKey.exists() || ksMarker.exists())) return
        // Audit A-92: new identities are generated INSIDE AndroidKeyStore (non-exportable
        // private key). Existing identities keep their legacy file key so pins never break;
        // they migrate only when the user forgets/repairs deliberately.
        try {
            val kp = Phase4Crypto.generateKeystoreIdentity(Phase4Crypto.KEYSTORE_ALIAS)
            cert.writeBytes(kp.certDer())
            ksMarker.writeText("keystore-alias=${Phase4Crypto.KEYSTORE_ALIAS}\n")
            say("IDENTITY generated (AndroidKeyStore) fpr=${Phase4Crypto.sha256(kp.certDer()).joinToString("") { "%02X".format(it) }.take(16)}")
            return
        } catch (t: Throwable) {
            say("IDENTITY keystore unavailable ${t.javaClass.simpleName}: ${t.message} - legacy file key")
        }
        val id = Phase4Crypto.generatePhoneIdentity()
        cert.writeBytes(id.certDer())
        legacyKey.writeText(Base64.getEncoder().encodeToString(id.keyPair.private.encoded))
        ksMarker.delete()
        say("IDENTITY generated fpr=${Phase4Crypto.sha256(id.certDer()).joinToString("") { "%02X".format(it) }.take(16)}")
    }

    private fun loadIdentity(): Pair<X509Certificate, java.security.PrivateKey> {
        val dir = File("${filesDir}/p4")
        val cert = File(dir, "phone-cert.der")
        val key = File(dir, "phone-key.pkcs8.b64")
        val ksMarker = File(dir, "phone-key.keystore")
        if (!cert.exists() || (!key.exists() && !ksMarker.exists())) ensureIdentity()
        val kf = CertificateFactory.getInstance("X.509")
            .generateCertificate(cert.inputStream()) as X509Certificate
        if (ksMarker.exists()) {
            val priv = Phase4Crypto.keystorePrivateKey(Phase4Crypto.KEYSTORE_ALIAS)
                ?: throw IllegalStateException("AndroidKeyStore lost the identity key")
            return Pair(kf, priv)
        }
        val keyDer = Base64.getDecoder().decode(key.readText())
        val spec = java.security.spec.PKCS8EncodedKeySpec(keyDer)
        return Pair(kf, java.security.KeyFactory.getInstance("EC").generatePrivate(spec))
    }

    private fun identityCert(): X509Certificate {
        val dir = File("${filesDir}/p4")
        val cert = File(dir, "phone-cert.der")
        if (!cert.exists()) ensureIdentity()
        return CertificateFactory.getInstance("X.509").generateCertificate(cert.inputStream()) as X509Certificate
    }

    // ------------------------------------------------------------ TLS server

    private fun serverLoop() {
        try {
            val (cert, key) = loadIdentity()
            val ks = KeyStore.getInstance("PKCS12")
            ks.load(null)
            ks.setKeyEntry("phone", key, "unified".toCharArray(), arrayOf(cert))
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(ks, "unified".toCharArray())
            // Relaxed TrustManager: accept any valid self-signed client cert.
            // The pairing gate (fingerprint check + user Yes/No) enforces the policy.
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                    if (chain.isEmpty()) throw CertificateException("no client cert")
                    // Accept any cert that the platform can verify (self-signed is OK since we have no CA).
                    // The pairing logic at application layer decides trust.
                }
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    throw CertificateException("we are never a TLS client this phase")
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
            }
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(kmf.keyManagers, arrayOf<TrustManager>(tm), SecureRandom())
            val factory = ctx.serverSocketFactory
            val server = factory.createServerSocket(PORT) as SSLServerSocket
            serverSocket = server
            say("SERVER listening port=$PORT factory=$factory")
            while (running.get()) {
                try {
                    say("SERVER waiting for accept...")
                    val sock = server.accept() as SSLSocket
                    say("SERVER accepted connection from ${sock.inetAddress}")
                    sock.wantClientAuth = true
                    sock.useClientMode = false
                    sock.soTimeout = 30_000
                    Thread({
                        run {
                            try {
                                sessionThread(sock)
                            } catch (t: Throwable) {
                                say("SESSION fail ${t.javaClass.simpleName} ${t.message}")
                                try { sock.close() } catch (_: Throwable) {}
                            }
                        }
                    }, "p4-session").start()
                } catch (t: Throwable) {
                    if (running.get()) say("ACCEPT fail ${t.javaClass.simpleName}: ${t.message}")
                    break
                }
            }
            say("SERVER exit")
        } catch (t: Throwable) {
            say("SERVER LOOP FAIL ${t.javaClass.simpleName}: ${t.message}")
            t.printStackTrace()
        }
    }

    private fun sessionThread(sock: SSLSocket) {
        sock.startHandshake()
        // B-152: TCP_NODELAY is on by default (Nagle's delayed-ACK stall was part of the
        // 80-125 ms typing path); Phase12Tuning.tcpNoDelay can still switch it off.
        try { sock.tcpNoDelay = Phase12Tuning.tcpNoDelay } catch (t: Throwable) { say("TUNING nodelay failed ${t.message}") }
        sock.soTimeout = Phase4Protocol.DEAD_TIMEOUT_MS.toInt() // link-dead timeout
        val session = sock.session
        val client = session.peerCertificates.filterIsInstance<X509Certificate>().firstOrNull()
            ?: throw CertificateException("PC presented no client cert")
        val clientFpr = Phase4Crypto.hex(Phase4Crypto.sha256(client.encoded))
        val pinned = Phase4Crypto.trustedList(applicationContext)
        say(
            "TLS_UP role=server peer-fpr=${clientFpr.take(16)} pins=${pinned.size}" +
                " proto=${session.protocol} cipher=${session.cipherSuite.take(20)}" +
                // B-178: which SSLSocket implementation really reads and writes this link.
                " sock=${sock.javaClass.name}"
        )
        // Mutable: a user Yes in THIS session flips it, so the same session can then
        // pass data channels through the gate (manager review 2026-10-18).
        var paired = pinned.any { it.first == clientFpr }
        if (desktopRuntime.isUp() && !paired) {
            // B-116(c): say WHY, so the PC can show a plain message instead of reconnecting
            // blindly. The phone keeps its live desktop and never opens the gate.
            say("SESSION refused different PC while desktop is live fpr=${clientFpr.take(16)}")
            val why = "refused desktop-live"
            runCatching {
                val o = sock.outputStream
                o.write(Phase4Protocol.encodeFrame(Phase4Protocol.CH_CONTROL, 0, why.toByteArray()))
                o.flush()
            }
            try { sock.close() } catch (_: Throwable) {}
            return
        }

        // One pairing at a time: claim the slot atomically (compareAndSet); a second
        // unpaired connection is refused so the user's Yes is always bound to one PC.
        var decisionPending: Pairing? = null
        var pairCode: String? = null
        if (!paired) {
            // Audit B-144: a host that can reach the port can pop the pairing prompt at
            // will; throttle unauthenticated prompt attempts (the trusted reconnect path
            // never prompts, so real users are unaffected).
            val (throttled, allowed) = PairingThrottle.allow(pairingThrottle, SystemClock.elapsedRealtime())
            pairingThrottle = throttled
            if (!allowed) {
                say("PAIRING throttled (${PairingThrottle.MAX_PROMPTS}/${PairingThrottle.WINDOW_MS / 1000}s) - closing ${clientFpr.take(16)}")
                try { sock.close() } catch (_: Throwable) {}
                return
            }
            val code = Phase4Crypto.pairingCode(identityCert().encoded, client.encoded)
            pairCode = code
            val p = Pairing(code, clientFpr)
            if (!pendingPairing.compareAndSet(null, p)) {
                say("PAIRING busy - rejecting concurrent unpaired connection from ${clientFpr.take(16)}")
                try { sock.close() } catch (_: Throwable) {}
                return
            }
            showPairingNotification(code)
            decisionPending = p
            sock.soTimeout = 1_500 // during pairing we take a tick per second and a half
            say("PAIRING prompt code=$code client-fpr=${clientFpr.take(16)}")
        }
        // ---- pump
        // Register the socket for the watchdog/stopAll BEFORE the pump: a session that
        // stalls in write() must still be closable from the outside.
        val live = LiveSession(
            sock,
            clientFpr.take(16),
            clientFpr,
            sessionIds.incrementAndGet(),
        )
        live.armed = paired
        if (paired) markConnected()
        synchronized(sessionGuard) {
            val old = currentLive
            if (old != null && old.fingerprintHex != clientFpr) {
                say("SESSION refused second PC old=${old.peerHex} new=${clientFpr.take(16)}")
                try { sock.close() } catch (_: Throwable) {}
                return
            }
            // The guard is taken before replacing the old transport. The old session's finally
            // block cannot clear the new binding because it compares the LiveSession identity.
            if (old != null && old !== live) forceClose(old, "trusted reconnect replacement")
            currentLive = live
            liveSessions.add(live)
            acquireSessionWakeLock(live.id)
        }
        val input = sock.inputStream
        val output = sock.outputStream
        val dec = Phase4Protocol.Decoder()
        val buf = ByteArray(16384)
        // Phase 5: video + input ride the same session, over the same priority writer.
        val p5 = Phase5Session(this, output, { line -> say(line) })
        currentPhase5 = p5
        // Phase 11 D-d: this session can send files to the PC, and incoming files land in
        // files/desktop (verified before the .part file is renamed).
        val fileSink = Phase11Files.Sink(Phase11Files.desktopDir(this))
        Phase11Files.bindSender { bytes ->
            p5.writer.push(Phase4Protocol.Message.create(Phase4Protocol.CH_FILE, bytes))
        }
        // B-047: a paired session gets NO video until the PC asks with "video-on".
        p5.start(false)
        // B-131: from this accepted session on, the phone's own media volume is muted so a
        // PC session is PC-only audio; the capture taps pre-speaker audio, so the PC stream
        // is unaffected. The toggle lives in Settings (default ON).
        SessionAudioMute.startSession(this) { line -> say(line) }
        // B-116(a): the PC must not treat a pin alone as proof that this phone still trusts
        // it. Say "trusted" on a pinned session, or offer the code when the phone has
        // forgotten the PC. The PC shows the code screen and waits for Yes before it locks.
        if (paired) {
            p5.sendControl("trusted")
        } else if (pairCode != null) {
            p5.sendControl("pair $pairCode")
        }
        // Phase 11 D-b: phone sound -> PC on CH_AUDIO, only while this session is live.
        // Audit B-143: the session identity guards the teardown (the old session's finally
        // block can no longer stop the capture this session just bound).
        Phase11Audio.bindSink(live) { bytes ->
            p5.writer.push(Phase4Protocol.Message.create(Phase4Protocol.CH_AUDIO, bytes))
        }
        var camDropped = 0
        try {
            while (running.get()) {
                val n: Int
                // B-177 Part 1: stamp the moment the read returned, before the frame decoder.
                // The difference to onInputMessage is the phone's own loop cost; the rest of
                // pc>phone is the wait for this read to return.
                var readUs = 0L
                try {
                    n = input.read(buf)
                    readUs = System.nanoTime() / 1000
                    live.lastInboundMs = SystemClock.elapsedRealtime()
                    if (n < 0) break
                    // B-178: did this read return right after a (long) video write? Both
                    // stamps are phone nanoTime, so the gap is exact. Debug flag only.
                    if (Phase12Tuning.sockTrace) {
                        val w = p5.writer
                        val since = if (w.lastWriteEndUs > 0) readUs - w.lastWriteEndUs else -1
                        say(
                            "P5PROBE read n=$n sincewrite_us=$since" +
                                " writedur_us=${w.lastWriteDurUs} writebytes=${w.lastWriteBytes}"
                        )
                    }
                } catch (st: SocketTimeoutException) {
                    // tick: apply a pending pairing decision even if the PC sends nothing
                    val p = decisionPending
                    if (p != null) {
                        // B-126: a re-pair prompt starts mid-session (the phone already
                        // pinned this PC), so the Yes line must say so honestly.
                        val wasPaired = paired
                        when (p.decision.get()) {
                            true -> {
                                Phase4Crypto.trustedRemember(applicationContext, clientFpr, "PC")
                                p5.writer.push(
                                    Phase4Protocol.Message.create(
                                        Phase4Protocol.CH_CONTROL, "pair-ok".toByteArray()
                                    )
                                )
                                if (wasPaired) {
                                    say(
                                        "REPAIR stored fpr=${clientFpr.take(16)} pins=" +
                                            Phase4Crypto.trustedList(applicationContext).size
                                    )
                                } else {
                                    say(
                                        "PAIR_YES stored fpr=${clientFpr.take(16)} pins=" +
                                            Phase4Crypto.trustedList(applicationContext).size
                                    )
                                }
                                paired = true // same session: data channels now pass the gate
                                live.armed = true // dead-link watchdog applies from now on
                                markConnected()
                                decisionPending = null
                                pendingPairing.compareAndSet(p, null)
                                cancelPairingNotification()
                                sock.soTimeout = Phase4Protocol.DEAD_TIMEOUT_MS.toInt()
                                // B-047: video still waits for the PC's "video-on"
                                if (wasPaired) {
                                    say("P5 gate stays open, waiting for video-on")
                                } else {
                                    say("P5 gate open, waiting for video-on")
                                }
                            }
                            false -> {
                                p5.writer.push(
                                    Phase4Protocol.Message.create(
                                        Phase4Protocol.CH_CONTROL, "pair-no".toByteArray()
                                    )
                                )
                                say("PAIR_NO cut")
                                pendingPairing.compareAndSet(p, null)
                                cancelPairingNotification()
                                break
                            }
                            null -> { /* user has not tapped yet: keep ticking */ }
                        }
                    } else {
                        // no pairing pending: silence past the dead timeout closes the link
                        say("SESSION dead-timeout (no inbound in time)")
                        break
                    }
                    continue
                }
                val msgs = dec.feed(buf, n)
                for (m in msgs) {
                    // B-126: a fresh or re-pair prompt keeps the B-115 gate closed, even
                    // though the phone still pins this PC; Yes alone reopens it.
                    val gate = Phase4RePair.gate(paired, decisionPending != null)
                    if (!Phase4Protocol.mayProcessChannel(m.channel, gate)) {
                        say("DROP ${Phase4Protocol.channelName(m.channel)} (gate=$gate)")
                        continue
                    }
                    when {
                        m.channel == Phase4Protocol.CH_BENCH && m.payload.isNotEmpty() -> {
                            // bench echo: verbatim, same channel, no flags
                            p5.writer.push(Phase4Protocol.Message.create(Phase4Protocol.CH_BENCH, m.payload))
                        }
                        m.channel == Phase4Protocol.CH_CONTROL && m.payload.isEmpty() -> {
                            // keep-alive echo request -> echo with the flag
                            p5.writer.push(
                                Phase4Protocol.Message.create(
                                    Phase4Protocol.CH_CONTROL, m.payload, Phase4Protocol.FLAG_KEEPALIVE_ECHO
                                )
                            )
                        }
                        m.channel == Phase4Protocol.CH_INPUT && m.payload.isNotEmpty() -> {
                            // Phase 5: mouse + keyboard from the PC. B-177: readUs is the
                            // socket-read stamp, the true arrival time of this batch.
                            p5.onInputMessage(m.payload, readUs)
                        }
                        m.channel == Phase4Protocol.CH_CONTROL && m.payload.isNotEmpty() -> {
                            // Phase 5: need-keyframe / clock sync / release-all. B-115: a
                            // non-empty control line may start video or resize the desktop,
                            // so it is refused until the PC is trusted (or Yes was tapped).
                            // B-126: a PC that has forgotten this phone asks again with
                            // "pair-request"; show the code prompt even though the phone
                            // still pins this PC. The prompt keeps the B-115 gate closed
                            // until Yes: the PC waits for pair-ok before asking for video.
                            val controlText = String(m.payload, Charsets.UTF_8)
                            if (Phase4RePair.wanted(paired, decisionPending != null, controlText)) {
                                // Audit B-144: the same throttle covers the mid-session
                                // re-pair prompt (B-126), so a forgotten PC cannot spam it.
                                val (rthrottle, rallowed) = PairingThrottle.allow(
                                    pairingThrottle, SystemClock.elapsedRealtime(),
                                )
                                pairingThrottle = rthrottle
                                if (!rallowed) {
                                    say("PAIRING throttled (re-pair) - ignoring pair-request from ${clientFpr.take(16)}")
                                    continue
                                }
                                val code = Phase4Crypto.pairingCode(identityCert().encoded, client.encoded)
                                val p = Pairing(code, clientFpr)
                                if (pendingPairing.compareAndSet(null, p)) {
                                    decisionPending = p
                                    // Prompt window: the dead-link watchdog must not close
                                    // the session while the user compares codes.
                                    live.armed = false
                                    showPairingNotification(code)
                                    say("PAIRING prompt code=$code reason=pc-forgot")
                                    sock.soTimeout = 1_500
                                    continue
                                }
                            }
                            if (!Phase4Protocol.mayProcessControl(m.payload, gate)) {
                                say("DROP control \"${String(m.payload, Charsets.UTF_8).take(40)}\" (gate=$gate)")
                            } else {
                                p5.onControlMessage(
                                    String(m.payload, Charsets.UTF_8),
                                    gateOpen = gate == Phase4Protocol.Gate.PAIRED,
                                )
                            }
                        }
                        m.channel == Phase4Protocol.CH_CLIP && m.payload.isNotEmpty() -> {
                            // Phase 11 D-c: text from the PC clipboard
                            Phase11Clip.onRemote(m.payload)
                            p5.shell()?.toast(Toasts.COPIED)
                        }
                        m.channel == Phase4Protocol.CH_AUDIO && m.payload.isNotEmpty() -> {
                            // phone -> PC only; a PC must never push audio into our player
                            say("DROP audio from PC len=${m.payload.size}")
                        }
                        m.channel == Phase4Protocol.CH_CAM && m.payload.isNotEmpty() -> {
                            // Phase 11 D-e: PC webcam JPEG / mic PCM for the shim page
                            val web = p5.shell()?.cameraWeb()
                            if (web == null) {
                                camDropped++
                                if (camDropped % 100 == 1) {
                                    say("P11CAM no camera page open, dropping (${camDropped} msgs)")
                                }
                            } else if (!Phase11Media.handleCamMessage(web, m.payload)) {
                                say("P11CAM bad message kind=${m.payload[0].toInt() and 0xFF}")
                            }
                        }
                        m.channel == Phase4Protocol.CH_FILE && m.payload.isNotEmpty() -> {
                            // Phase 11 D-d: a file from the PC; the sink verifies its SHA-256
                            try {
                                val saved = fileSink.onMessage(m.payload)
                                if (saved != null) {
                                    say("P11FILE saved ${saved.file.name} ${saved.file.length()} B sha256=" +
                                        Phase11Files.sha256(saved.file).joinToString("") { "%02x".format(it) }.take(16))
                                    p5.shell()?.toast(Toasts.fileReceived(saved.file.name))
                                }
                            } catch (t: Throwable) {
                                say("P11FILE failed ${t.javaClass.simpleName}: ${t.message}")
                            }
                        }
                        else -> say("SKIP ${Phase4Protocol.channelName(m.channel)} len=${m.payload.size}")
                    }
                }
            }
        } catch (t: Throwable) {
            say("SESSION io ${t.javaClass.simpleName}: ${t.message?.take(60)}")
        } finally {
            if (!stopping) p5.shell()?.toast(Toasts.LINK_LOST)
            p5.stop(if (stopping) "service stop" else "link lost")
            // Audit B-143: pass the owner; a replaced (reconnect) session's teardown cannot
            // unbind the new session's audio capture. Service stop passes null (always ends).
            Phase11Audio.unbindSink(if (stopping) null else live, if (stopping) "service stop" else "session end")
            // B-131: every session-end path (clean exit, link death, session exception)
            // restores the pre-session media volume. Service stop also lands here (the
            // stop path joins the pump), so Stop link un-mutes too.
            SessionAudioMute.endSession(this, if (stopping) "service stop" else "session end") { line ->
                say(line)
            }
            liveSessions.remove(live)
            synchronized(sessionGuard) {
                if (currentLive === live) {
                    currentLive = null
                    currentPhase5 = null
                    Phase11Files.bindSender(null)
                }
            }
            releaseSessionWakeLockIfIdle("session ${live.id} ended")
            say("SESSION_END peer=${clientFpr.take(16)}")
            if (liveSessions.isEmpty()) {
                connectedSince.set(0)
                if (running.get() && !stopping) notifyLooking()
            }
            val p = decisionPending
            if (p != null) {
                // session died before the user decided: clear the slot and the prompt
                pendingPairing.compareAndSet(p, null)
                cancelPairingNotification()
            }
            // T15-4 item 2: one bulk ring flush per session end - the evidence the phone
            // rounds read via run-as lands here, with zero per-line disk I/O in between.
            flushRing("session end")
            try { sock.close() } catch (_: Throwable) {}
        }
    }

    // ------------------------------------------------------------ notifications

    private fun buildNotification(
        title: String,
        text: String,
        withActions: Boolean,
        withStop: Boolean = false,
    ): Notification {
        val b = Notification.Builder(
            this,
            if (withActions) "ud_p4_pairing" else "ud_p4_session"
        )
            .setSmallIcon(R.drawable.ic_stat_desktop)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 0,
                    Intent(this, HomeActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            )
        if (withActions) {
            // B-125: the code must be readable on a secure lock screen.
            b.setVisibility(Notification.VISIBILITY_PUBLIC)
            val yes = PendingIntent.getService(
                this, 1,
                Intent(this, Phase4LinkService::class.java).setAction(ACTION_PAIR_YES),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val no = PendingIntent.getService(
                this, 2,
                Intent(this, Phase4LinkService::class.java).setAction(ACTION_PAIR_NO),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            b.addAction(Notification.Action.Builder(android.R.drawable.ic_input_add, "Yes", yes).build())
            b.addAction(Notification.Action.Builder(android.R.drawable.ic_delete, "No", no).build())
        }
        if (withStop) {
            val stop = PendingIntent.getService(
                this, 3,
                Intent(this, Phase4LinkService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            b.addAction(Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stop).build())
        }
        return b.build()
    }

    /** P5: the running notification names the PC and carries a Stop action. */
    private fun markConnected() {
        connectedSince.compareAndSet(0L, SystemClock.elapsedRealtime())
        notifyRunning()
    }

    private fun notifyRunning() {
        if (!running.get()) return
        try {
            getSystemService(NotificationManager::class.java).notify(
                47600,
                buildNotification(
                    "Desktop running on Your PC",
                    "Tap Stop to end the session.",
                    false,
                    withStop = true,
                ),
            )
        } catch (t: Throwable) {
            Log.w(TAG, "notify running failed ${t.javaClass.simpleName}")
        }
    }

    private fun notifyLooking() {
        if (!running.get()) return
        try {
            getSystemService(NotificationManager::class.java).notify(
                47600,
                buildNotification(
                    "Looking for your PC",
                    "Open the PC app, or connect a USB cable.",
                    false,
                ),
            )
        } catch (t: Throwable) {
            Log.w(TAG, "notify looking failed ${t.javaClass.simpleName}")
        }
    }

    private fun showPairingNotification(code: String) {
        // B-125: the home screen shows the code and Yes/No only while the user can see it.
        // With the screen off or the keyguard up, the notification is the only prompt, so
        // skip it only when the app is truly in front and visible.
        val interactive = getSystemService(android.os.PowerManager::class.java)?.isInteractive ?: true
        val keyguardLocked = getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked ?: false
        if (!Phase4PairingPrompt.wanted(AppForeground.isForeground, interactive, keyguardLocked)) {
            say("PAIRING notification skipped: app in front (interactive=$interactive keyguard=$keyguardLocked)")
            return
        }
        say("PAIRING notification posted fg=${AppForeground.isForeground} interactive=$interactive keyguard=$keyguardLocked")
        val n = buildNotification(
            "Pair this PC?",
            "Does your PC show $code?",
            true
        )
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(47611, n)
    }

    private fun cancelPairingNotification() {
        try { getSystemService(NotificationManager::class.java).cancel(47611) } catch (_: Throwable) {}
    }

    // ------------------------------------------------------------ NSD

    private fun registerNsd() {
        try {
            val nm = getSystemService(NsdManager::class.java) as NsdManager
            nsdManager = nm
            val info = NsdServiceInfo()
            info.serviceName = NSD_NAME
            info.serviceType = NSD_TYPE
            info.port = PORT
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                    say("NSD registered ${serviceInfo.serviceName}")
                }
                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    say("NSD register FAILED errorCode=$errorCode")
                }
                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                    say("NSD unregistered")
                }
                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    say("NSD unregister FAILED errorCode=$errorCode")
                }
            }
            nm.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            nsdListener = listener
        } catch (t: Throwable) {
            say("NSD unavailable ${t.javaClass.simpleName} (non-fatal)")
        }
    }

    private fun unregisterNsd() {
        val l = nsdListener ?: return
        try {
            nsdManager?.unregisterService(l)
        } catch (t: Throwable) {
            say("NSD unregister failed ${t.javaClass.simpleName}")
        }
        nsdListener = null
    }
}
