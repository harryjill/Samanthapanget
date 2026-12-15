package dev.personal.sessionhub

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Base64
import android.util.Log
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import android.sun.security.x509.AlgorithmId
import android.sun.security.x509.CertificateAlgorithmId
import android.sun.security.x509.CertificateExtensions
import android.sun.security.x509.CertificateIssuerName
import android.sun.security.x509.CertificateSerialNumber
import android.sun.security.x509.CertificateSubjectName
import android.sun.security.x509.CertificateValidity
import android.sun.security.x509.CertificateVersion
import android.sun.security.x509.CertificateX509Key
import android.sun.security.x509.KeyIdentifier
import android.sun.security.x509.PrivateKeyUsageExtension
import android.sun.security.x509.SubjectKeyIdentifierExtension
import android.sun.security.x509.X500Name
import android.sun.security.x509.X509CertImpl
import android.sun.security.x509.X509CertInfo
import java.io.ByteArrayInputStream
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Random
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

enum class AdbState { DISCONNECTED, PAIRING, CONNECTING, CONNECTED }

/** adb key + certificate, stored privately in this app. The pairing code is never stored. */
class SessionAdb(appCtx: Context) : AbsAdbConnectionManager() {
    private val privKey: PrivateKey
    private val certObj: Certificate

    init {
        setApi(Build.VERSION.SDK_INT)
        val prefs = appCtx.getSharedPreferences("sessionhub_adb", Context.MODE_PRIVATE)
        var k: PrivateKey? = null
        var c: Certificate? = null
        try {
            val kb = prefs.getString("key", null)
            val cb = prefs.getString("cert", null)
            if (kb != null && cb != null) {
                k = KeyFactory.getInstance("RSA")
                    .generatePrivate(PKCS8EncodedKeySpec(Base64.decode(kb, Base64.NO_WRAP)))
                c = CertificateFactory.getInstance("X.509")
                    .generateCertificate(ByteArrayInputStream(Base64.decode(cb, Base64.NO_WRAP)))
            }
        } catch (t: Throwable) {
            k = null
            c = null
        }
        if (k == null || c == null) {
            val gen = KeyPairGenerator.getInstance("RSA")
            gen.initialize(2048, SecureRandom())
            val pair = gen.generateKeyPair()
            val pub = pair.public
            val pr = pair.private
            val algo = "SHA512withRSA"
            val subject = X500Name("CN=SessionHub")
            val notBefore = Date()
            val notAfter = Date(System.currentTimeMillis() + 10L * 365L * 24L * 3600L * 1000L)
            val ext = CertificateExtensions()
            ext.set("SubjectKeyIdentifier", SubjectKeyIdentifierExtension(KeyIdentifier(pub).identifier))
            ext.set("PrivateKeyUsage", PrivateKeyUsageExtension(notBefore, notAfter))
            val info = X509CertInfo()
            info.set("version", CertificateVersion(2))
            info.set("serialNumber", CertificateSerialNumber(Random().nextInt() and Int.MAX_VALUE))
            info.set("algorithmID", CertificateAlgorithmId(AlgorithmId.get(algo)))
            info.set("subject", CertificateSubjectName(subject))
            info.set("key", CertificateX509Key(pub))
            info.set("validity", CertificateValidity(notBefore, notAfter))
            info.set("issuer", CertificateIssuerName(subject))
            info.set("extensions", ext)
            val impl = X509CertImpl(info)
            impl.sign(pr, algo)
            k = pr
            c = impl
            prefs.edit()
                .putString("key", Base64.encodeToString(pr.encoded, Base64.NO_WRAP))
                .putString("cert", Base64.encodeToString(impl.encoded, Base64.NO_WRAP))
                .apply()
        }
        privKey = k!!
        certObj = c!!
    }

    override fun getPrivateKey(): PrivateKey = privKey

    override fun getCertificate(): Certificate = certObj

    override fun getDeviceName(): String = "SessionHub"
}

object AdbHub {
    const val KEY_CODE = "pairing_code"
    const val ACTION_PAIR = "dev.personal.sessionhub.PAIR"
    private const val CHANNEL = "pairing"
    private const val NOTIF_ID = 4242

    @Volatile var state: AdbState = AdbState.DISCONNECTED
    @Volatile var message: String = "Not connected"
    @Volatile private var pairPort: Int = -1
    /** True kapag root (su) ang ginagamit sa halip na Wireless debugging. */
    @Volatile var rootMode: Boolean = false
    private var stopPairDiscovery: (() -> Unit)? = null
    private var instance: SessionAdb? = null
    @Volatile private var appCtx: Context? = null
    private val io = Executors.newSingleThreadExecutor()

    // ---------- keepalive probe (idea: panatilihing aktibo ang koneksyon + malaman kung kailan ito namatay) ----------

    private val probeIo = Executors.newSingleThreadExecutor { r ->
        val t = Thread(r, "SessionHub-probe")
        t.isDaemon = true
        t
    }
    @Volatile private var probeGen = 0

    /** Sinusubukan ang totoong koneksyon: isang maliit na "echo". Null kapag ok; text ng dahilan kapag hindi. */
    private fun probeOnce(m: AbsAdbConnectionManager): String? {
        val f = probeIo.submit<String> { runShell(m, "echo sessionhub-hb", 3000L) }
        return try {
            val out = f.get(5, TimeUnit.SECONDS)
            if (out.contains("sessionhub-hb")) null else "unexpected reply"
        } catch (e: java.util.concurrent.TimeoutException) {
            f.cancel(true)
            "timeout 5s (walang sagot)"
        } catch (e: java.util.concurrent.ExecutionException) {
            "${e.cause}"
        } catch (e: Throwable) {
            "$e"
        }
    }

    /**
     * Bawat 5s habang CONNECTED: ping sa helper (kung buhay) at probe sa adb.
     * Hindi nagre-reconnect. Kapag patay ang adb pero buhay ang helper, tuloy ang controls.
     */
    private fun startProbe() {
        val gen = synchronized(this) { ++probeGen }
        val t = Thread {
            var n = 0
            var adbDead = false
            while (probeGen == gen && state == AdbState.CONNECTED) {
                try {
                    Thread.sleep(5000L)
                } catch (e: InterruptedException) {
                    return@Thread
                }
                if (probeGen != gen || state != AdbState.CONNECTED) break
                n++
                val app = appCtx
                if (app != null && Helper.alive) {
                    if (!Helper.ping(app)) {
                        Log.i("SessionHub", "helper: ping FAILED (#$n), pid=${android.os.Process.myPid()}")
                    }
                }
                if (!adbDead) {
                    val m = instance
                    if (m == null) {
                        adbDead = true
                    } else {
                        val t0 = android.os.SystemClock.elapsedRealtime()
                        val bad = probeOnce(m)
                        val ms = android.os.SystemClock.elapsedRealtime() - t0
                        if (bad == null) {
                            if (n == 1 || n % 6 == 0) {
                                Log.i("SessionHub", "adb: probe ok ${ms}ms (#$n, helper=${Helper.alive}, pid=${android.os.Process.myPid()})")
                            }
                        } else {
                            adbDead = true
                            Log.i("SessionHub", "adb: probe FAILED after ${ms}ms (#$n): $bad, helper=${Helper.alive}, state=$state, pid=${android.os.Process.myPid()}")
                        }
                    }
                }
                if (adbDead) {
                    if (Helper.alive) {
                        if (probeGen == gen && state == AdbState.CONNECTED) {
                            message = "Controls ready (helper). adb is not needed now."
                        }
                    } else {
                        if (probeGen == gen && state == AdbState.CONNECTED) {
                            state = AdbState.DISCONNECTED
                            message = "Connection lost (probe)"
                        }
                        break
                    }
                }
            }
        }
        t.isDaemon = true
        t.name = "SessionHub-probe-loop"
        t.start()
    }

    private fun startHelper(app: Context, m: AbsAdbConnectionManager) {
        val t = Thread {
            val ok = Helper.ensure(app) { cmd -> runShell(m, cmd) }
            Log.i("SessionHub", "helper: ensure -> $ok, pid=${android.os.Process.myPid()}")
        }
        t.isDaemon = true
        t.name = "SessionHub-helper-start"
        t.start()
    }

    @Synchronized
    private fun manager(app: Context): SessionAdb {
        appCtx = app
        var m = instance
        if (m == null) {
            m = SessionAdb(app)
            m.setTimeout(6, TimeUnit.SECONDS)
            instance = m
        }
        return m
    }

    // ---------- pairing ----------

    fun startPairing(ctx: Context) {
        val app = ctx.applicationContext
        stopPairing()
        pairPort = -1
        state = AdbState.PAIRING
        message = "Waiting for the pairing service. In Wireless debugging tap 'Pair device with pairing code'."
        stopPairDiscovery = discover(app, "_adb-tls-pairing._tcp") { port ->
            pairPort = port
            notifyPair(app, "Pairing service found. Enter the six-digit code", true)
        }
    }

    fun stopPairing() {
        stopPairDiscovery?.invoke()
        stopPairDiscovery = null
    }

    /** Blocking. Call from a background thread. The code is used once and never stored or logged. */
    fun pairWithCode(ctx: Context, code: String?) {
        val app = ctx.applicationContext
        val c = (code ?: "").filter { it.isDigit() }
        if (c.length != 6) {
            message = "The code must be 6 digits."
            notifyPair(app, "The code must be 6 digits. Try again.", true)
            return
        }
        val port = pairPort
        if (port < 0) {
            message = "Pairing service not found yet. Open 'Pair device with pairing code' first."
            notifyPair(app, "Pairing service not found yet", false)
            return
        }
        try {
            state = AdbState.PAIRING
            message = "Pairing..."
            manager(app).pair("127.0.0.1", port, c)
            stopPairing()
        } catch (t: Throwable) {
            state = AdbState.DISCONNECTED
            message = "Pairing failed: ${t.message}"
            Log.w("SessionHub", "pairing failed: $t")
            notifyPair(app, "Pairing failed. Start pairing again.", false)
            return
        }
        connectNow(app)
        notifyPair(app, if (state == AdbState.CONNECTED) "Wireless debugging connected" else message, false)
    }

    // ---------- connect ----------

    /** Call when the app comes back to the screen: drops a dead connection and reconnects by itself if this phone was connected before. */
    fun refresh(ctx: Context) {
        val app = ctx.applicationContext
        val m = instance
        appCtx = app
        Log.i("SessionHub", "adb: refresh called, state=$state, helper=${Helper.alive}, pid=${android.os.Process.myPid()}")
        if (state == AdbState.CONNECTED && (Helper.alive || rootMode)) return
        if (state == AdbState.DISCONNECTED &&
            app.getSharedPreferences("sessionhub_adb", Context.MODE_PRIVATE).getBoolean("root_mode", false)
        ) {
            connectRoot(app)
            return
        }
        if (state == AdbState.CONNECTED) {
            val alive = try {
                m != null && m.isConnected()
            } catch (t: Throwable) {
                false
            }
            if (alive) return
            Log.i("SessionHub", "adb: refresh found a dead connection")
            state = AdbState.DISCONNECTED
            message = "Connection lost - reconnecting..."
        }
        if (state == AdbState.DISCONNECTED) {
            val prefs = app.getSharedPreferences("sessionhub_adb", Context.MODE_PRIVATE)
            Thread {
                if (state == AdbState.DISCONNECTED && Helper.ping(app)) {
                    state = AdbState.CONNECTED
                    message = "Controls ready (helper)"
                    Log.i("SessionHub", "helper: still running, controls restored without adb, pid=${android.os.Process.myPid()}")
                    startProbe()
                    KeepAliveService.start(app)
                } else if (state == AdbState.DISCONNECTED && prefs.getInt("last_port", -1) > 0) {
                    connect(app)
                }
            }.start()
        }
    }

    /** Runs one command as root (`su -c`). Throws if su is missing or the command times out. */
    private fun runRoot(cmd: String, timeoutMs: Long = 8000L): String {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        val sb = StringBuilder()
        val reader = Thread {
            try {
                p.inputStream.bufferedReader().use { r ->
                    val buf = CharArray(1024)
                    while (true) {
                        val n = r.read(buf)
                        if (n < 0) break
                        sb.append(buf, 0, n)
                    }
                }
            } catch (t: Throwable) {
            }
        }
        reader.start()
        if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            p.destroyForcibly()
            throw java.io.IOException("root shell timeout")
        }
        reader.join(500)
        return sb.toString()
    }

    /** Root mode: para sa device na may root (hal. cloud phone). Walang pairing o Wireless debugging. */
    fun connectRoot(ctx: Context) {
        val app = ctx.applicationContext
        appCtx = app
        Thread {
            state = AdbState.CONNECTING
            message = "Checking root..."
            Log.i("SessionHub", "root: check start, pid=${android.os.Process.myPid()}")
            try {
                val out = runRoot("id", 15000L)
                if (out.contains("uid=0")) {
                    rootMode = true
                    state = AdbState.CONNECTED
                    message = "Root - controls ready"
                    app.getSharedPreferences("sessionhub_adb", Context.MODE_PRIVATE)
                        .edit().putBoolean("root_mode", true).apply()
                    Log.i("SessionHub", "root: OK")
                    KeepAliveService.start(app)
                    val ok = Helper.ensure(app) { c -> runRoot(c) }
                    Log.i("SessionHub", "root: helper ensure -> $ok")
                } else {
                    rootMode = false
                    state = AdbState.DISCONNECTED
                    message = "Root denied or not available"
                    Log.i("SessionHub", "root: not uid 0")
                }
            } catch (t: Throwable) {
                rootMode = false
                state = AdbState.DISCONNECTED
                message = "No root: ${t.message}"
                Log.i("SessionHub", "root: failed: $t")
            }
        }.start()
    }

    fun connect(ctx: Context, port: Int = -1) {
        val app = ctx.applicationContext
        Log.i("SessionHub", "adb: connect() called, port=$port, state=$state, pid=${android.os.Process.myPid()}")
        Thread { connectNow(app, port) }.start()
    }

    private fun connectNow(app: Context, manualPort: Int = -1) {
        state = AdbState.CONNECTING
        Log.i("SessionHub", "adb: connectNow start, manualPort=$manualPort, thread=${Thread.currentThread().name}")
        val prefs = app.getSharedPreferences("sessionhub_adb", Context.MODE_PRIVATE)
        val tried = HashSet<Int>()
        var lastErr = ""

        fun attempt(port: Int): Boolean {
            if (port <= 0 || !tried.add(port)) return false
            try {
                val m = manager(app)
                m.connect("127.0.0.1", port)
                val out = runShell(m, "echo sessionhub-ok")
                if (out.contains("sessionhub-ok")) {
                    prefs.edit().putInt("last_port", port).apply()
                    state = AdbState.CONNECTED
                    Log.i("SessionHub", "adb: connected on port $port")
                    startProbe()
                    startHelper(app, m)
                    message = "Wireless debugging connected (port $port)"
                    KeepAliveService.start(app)
                    return true
                }
                lastErr = "the shell did not answer"
                Log.i("SessionHub", "adb: shell did not answer on port $port")
            } catch (t: Throwable) {
                lastErr = "${t.message}"
                Log.w("SessionHub", "connect to $port failed: $t")
            }
            return false
        }

        if (manualPort > 0) {
            message = "Connecting to port $manualPort..."
            if (attempt(manualPort)) return
            state = AdbState.DISCONNECTED
            message = "Connect failed on port $manualPort: $lastErr"
            Log.i("SessionHub", "adb: gave up (manual port $manualPort): $lastErr")
            return
        }

        // 1) last port that worked (fast when Wireless debugging was not toggled)
        val saved = prefs.getInt("last_port", -1)
        if (saved > 0) {
            message = "Trying the last known port..."
            if (attempt(saved)) return
        }
        // 2) mDNS discovery
        message = "Searching for Wireless debugging (mDNS)..."
        val found = discoverOnce(app, "_adb-tls-connect._tcp", 6000)
        Log.i("SessionHub", "adb: mDNS found port=$found")
        if (attempt(found)) return
        // 3) scan this phone's own local ports (127.0.0.1 only)
        message = "Scanning local ports for Wireless debugging..."
        val open = scanLocalPorts()
        Log.i("SessionHub", "local open ports: $open")
        var n = 0
        for (port in open) {
            if (port == pairPort) continue
            if (n >= 8) break
            n++
            message = "Trying port $port..."
            if (attempt(port)) return
        }
        Log.i("SessionHub", "adb: gave up after scan: $lastErr")
        state = AdbState.DISCONNECTED
        message = if (open.isEmpty() && found <= 0)
            "Wireless debugging not found. Make sure it is ON (Wi-Fi), then tap Connect again. Or use Connect with port."
        else
            "Connect failed: $lastErr. Make sure this phone is paired (Start pairing) and Wireless debugging is ON."
    }

    /** Open TCP ports on this phone's own loopback in the range where Wireless debugging picks its port. */
    private fun scanLocalPorts(): List<Int> {
        val open = ConcurrentLinkedQueue<Int>()
        val pool = Executors.newFixedThreadPool(64)
        for (p in 32768..65535) {
            pool.execute {
                try {
                    Socket().use { sock ->
                        sock.connect(InetSocketAddress("127.0.0.1", p), 250)
                        open.add(p)
                    }
                } catch (t: Throwable) {
                }
            }
        }
        pool.shutdown()
        try {
            pool.awaitTermination(25, TimeUnit.SECONDS)
        } catch (t: Throwable) {
        }
        pool.shutdownNow()
        return open.toList().sorted()
    }

    fun disconnect() {
        Log.i("SessionHub", "adb: disconnect() called")
        rootMode = false
        appCtx?.getSharedPreferences("sessionhub_adb", Context.MODE_PRIVATE)
            ?.edit()?.putBoolean("root_mode", false)?.apply()
        try {
            instance?.disconnect()
        } catch (t: Throwable) {
        }
        state = AdbState.DISCONNECTED
        message = "Disconnected"
        appCtx?.let { a ->
            Thread { Helper.quit(a) }.start()
            KeepAliveService.stop(a)
        }
    }

    // ---------- input ----------

    private const val MAX_TYPE_CHARS = 2000

    fun tap(display: Int, x: Int, y: Int) = input("input -d $display tap $x $y")

    fun swipe(display: Int, x1: Int, y1: Int, x2: Int, y2: Int, ms: Long) =
        input("input -d $display swipe $x1 $y1 $x2 $y2 $ms")

    fun key(display: Int, code: Int) = input("input -d $display keyevent $code")

    private fun isSafeChar(c: Char): Boolean =
        c.isDigit() || (c in 'a'..'z') || (c in 'A'..'Z') || ".,:_/@+=~-".indexOf(c) >= 0

    /**
     * Nagta-type ng teksto sa naka-focus na field ng display (`input text`). ASCII lang.
     * Newline = Enter, tab = Tab, ang ibang char na hindi ASCII ay nilalaktawan.
     * Hindi nilo-log ang laman ng teksto.
     */
    fun typeText(display: Int, text0: String) {
        val text = if (text0.length > MAX_TYPE_CHARS) {
            Log.i("SessionHub", "text: too long (${text0.length}), cut to $MAX_TYPE_CHARS chars")
            text0.take(MAX_TYPE_CHARS)
        } else text0
        val sb = StringBuilder()
        for (ch in text) {
            when {
                ch == '\n' -> {
                    sendChunk(display, sb.toString())
                    sb.setLength(0)
                    key(display, 66)
                }
                ch == '\t' -> {
                    sendChunk(display, sb.toString())
                    sb.setLength(0)
                    key(display, 61)
                }
                ch.code in 32..126 -> {
                    sb.append(ch)
                    if (sb.length >= 100) {
                        sendChunk(display, sb.toString())
                        sb.setLength(0)
                    }
                }
                else -> {
                }
            }
        }
        sendChunk(display, sb.toString())
    }

    private fun sendChunk(display: Int, s: String) {
        if (s.isEmpty()) return
        val body = s.replace(" ", "%s")
        val plain = s.all { it == ' ' || isSafeChar(it) }
        val cmd = if (plain) {
            "input -d $display text $body"
        } else {
            "input -d $display text '" + body.replace("'", "'\\''") + "'"
        }
        input(cmd)
    }

    /** Blocking. Call from a background thread. Returns the shell output, or null if not connected. */
    fun execBlocking(cmd: String): String? {
        if (state != AdbState.CONNECTED) return null
        if (rootMode) {
            val a = appCtx
            if (a != null && Helper.alive) {
                val r = Helper.call(a, cmd)
                if (r != null && !r.startsWith("ERR")) return r
            }
            return try {
                runRoot(cmd)
            } catch (t: Throwable) {
                Log.i("SessionHub", "root: exec failed: $t")
                null
            }
        }
        val app0 = appCtx
        if (app0 != null && Helper.alive) {
            val r = Helper.call(app0, cmd)
            if (r != null && !r.startsWith("ERR")) return r
            Log.i("SessionHub", "helper: exec failed ($r), trying adb")
        }
        val m = instance ?: return null
        return try {
            runShell(m, cmd)
        } catch (t: Throwable) {
            Log.i("SessionHub", "adb: exec failed: $t")
            if (Helper.alive) {
                message = "adb lost, helper active: ${t.message}"
                return null
            }
            state = AdbState.DISCONNECTED
            message = "Connection lost: ${t.message}"
            val app = appCtx
            if (app == null) {
                null
            } else {
                connectNow(app)
                val m2 = instance
                if (state == AdbState.CONNECTED && m2 != null) {
                    try {
                        runShell(m2, cmd)
                    } catch (t2: Throwable) {
                        null
                    }
                } else {
                    null
                }
            }
        }
    }

    /** Nilo-log ang output ng `input` kung may laman (error ng shell). Hindi nilo-log ang tina-type. */
    private fun logInputOut(via: String, cmd: String, out: String) {
        val o = out.trim()
        if (o.isEmpty()) return
        val kind = if (cmd.contains(" text ")) "text" else "input"
        Log.i("SessionHub", "$via: $kind output: " + o.take(120))
    }

    private val pendingInput = java.util.concurrent.atomic.AtomicInteger(0)
    private val inputFails = java.util.concurrent.atomic.AtomicInteger(0)

    private fun input(cmd: String) {
        if (state != AdbState.CONNECTED) return
        val isText = cmd.contains(" text ")
        // Stale taps/swipes are dropped when the queue is backed up, so it never piles up behind a slow command.
        if (!isText && pendingInput.get() > 12) return
        val app0 = appCtx
        pendingInput.incrementAndGet()
        io.execute {
            try {
                inputNow(cmd, app0)
            } finally {
                pendingInput.decrementAndGet()
            }
        }
    }

    private fun inputNow(cmd: String, app0: Context?) {
        if (rootMode) {
            if (app0 != null && Helper.alive) {
                val r = Helper.call(app0, cmd, 4000)
                if (r != null && !r.startsWith("ERR")) {
                    logInputOut("helper", cmd, r)
                    return
                }
            }
            try {
                logInputOut("root", cmd, runRoot(cmd, 4000L))
            } catch (t: Throwable) {
                Log.i("SessionHub", "root: input failed: $t")
            }
            return
        }
        if (app0 != null && Helper.alive) {
            val r = Helper.call(app0, cmd, 4000)
            if (r != null && !r.startsWith("ERR")) {
                inputFails.set(0)
                logInputOut("helper", cmd, r)
                return
            }
            Log.i("SessionHub", "helper: input failed ($r), trying adb")
        }
        val m = instance ?: return
        try {
            logInputOut("adb", cmd, runShell(m, cmd, 3000L))
            inputFails.set(0)
        } catch (t: Throwable) {
            Log.i("SessionHub", "adb: input failed: $t")
            if (Helper.alive) {
                message = "adb lost, helper active: ${t.message}"
            } else if (inputFails.incrementAndGet() >= 3) {
                // one slow command is not a lost connection; only 3 failures in a row are
                state = AdbState.DISCONNECTED
                message = "Connection lost: ${t.message}"
            }
        }
    }

    /**
     * Binabasa ang output ng shell nang hindi gumagamit ng readBytes().
     * Ang libadb-android 3.1.1 ay may bug: kapag nag-close ang peer, ang read() ay minsan
     * nagtatapon ng "Stream closed." (kahit normal na tapos lang ang command) at minsan
     * nakabitin nang walang hanggan. Kaya: poll gamit ang available(), ituring na EOF ang
     * "Stream closed", at tapusin kapag tahimik na nang 300ms pagkatapos may data.
     */
    private fun runShell(m: AbsAdbConnectionManager, cmd: String, timeoutMs: Long = 8000L): String {
        val st = m.openStream("shell:$cmd")
        try {
            val inp = st.openInputStream()
            val buf = ByteArray(65536)
            val out = java.io.ByteArrayOutputStream()
            val t0 = android.os.SystemClock.elapsedRealtime()
            var lastData = -1L
            while (true) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - t0 > timeoutMs) {
                    if (out.size() > 0) break
                    throw java.io.IOException("shell timeout ${timeoutMs}ms")
                }
                if (out.size() > 0 && lastData > 0L && now - lastData > 300L) break
                val n = try {
                    inp.available()
                } catch (e: java.io.IOException) {
                    -2
                }
                if (n == -2) {
                    // sarado na; baka may natira pang data sa buffer
                    try {
                        val r = inp.read(buf, 0, buf.size)
                        if (r > 0) {
                            out.write(buf, 0, r)
                            lastData = android.os.SystemClock.elapsedRealtime()
                            continue
                        }
                    } catch (e: java.io.IOException) {
                    }
                    break
                }
                if (n > 0) {
                    val r = try {
                        inp.read(buf, 0, minOf(buf.size, n))
                    } catch (e: java.io.IOException) {
                        -1
                    }
                    if (r < 0) break
                    out.write(buf, 0, r)
                    lastData = android.os.SystemClock.elapsedRealtime()
                } else {
                    Thread.sleep(20L)
                }
            }
            return String(out.toByteArray())
        } finally {
            try {
                st.close()
            } catch (t: Throwable) {
            }
        }
    }

    // ---------- mDNS discovery ----------

    private fun discoverOnce(app: Context, type: String, timeoutMs: Long): Int {
        val latch = CountDownLatch(1)
        val found = AtomicInteger(-1)
        var ml: WifiManager.MulticastLock? = null
        try {
            val wm = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ml = wm?.createMulticastLock("sessionhub-mdns")
            ml?.setReferenceCounted(false)
            ml?.acquire()
        } catch (t: Throwable) {
            Log.w("SessionHub", "multicast lock failed: $t")
        }
        val stop = discover(app, type) { p ->
            if (found.get() < 0) {
                found.set(p)
                latch.countDown()
            }
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        stop()
        try {
            ml?.release()
        } catch (t: Throwable) {
        }
        return found.get()
    }

    private fun discover(app: Context, type: String, onPort: (Int) -> Unit): () -> Unit {
        val nsd = app.getSystemService(Context.NSD_SERVICE) as NsdManager
        val lock = Any()
        val pending = ArrayList<NsdServiceInfo>()
        var busy = false
        var stopped = false

        fun next() {
            val info: NsdServiceInfo = synchronized(lock) {
                if (busy || stopped || pending.isEmpty()) return
                busy = true
                pending.removeAt(0)
            }
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    synchronized(lock) { busy = false }
                    next()
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    synchronized(lock) { busy = false }
                    onPort(serviceInfo.port)
                    next()
                }
            })
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                synchronized(lock) { pending.add(serviceInfo) }
                next()
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w("SessionHub", "mDNS start failed: $errorCode")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
        return {
            synchronized(lock) { stopped = true }
            try {
                nsd.stopServiceDiscovery(listener)
            } catch (t: Throwable) {
            }
        }
    }

    // ---------- notification ----------

    private fun notifyPair(app: Context, text: String, withInput: Boolean) {
        try {
            val nm = app.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Pairing", NotificationManager.IMPORTANCE_HIGH)
            )
            val b = Notification.Builder(app, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("SessionHub")
                .setContentText(text)
                .setOnlyAlertOnce(true)
            if (withInput) {
                val remote = RemoteInput.Builder(KEY_CODE).setLabel("Six-digit code").build()
                val i = Intent(app, PairReceiver::class.java).setAction(ACTION_PAIR)
                val pi = PendingIntent.getBroadcast(
                    app, 1, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                )
                val action = Notification.Action.Builder(
                    Icon.createWithResource(app, android.R.drawable.ic_menu_edit),
                    "Enter pairing code", pi
                ).addRemoteInput(remote).build()
                b.addAction(action)
            }
            nm.notify(NOTIF_ID, b.build())
        } catch (t: Throwable) {
            Log.w("SessionHub", "notification failed: $t")
        }
    }
}
