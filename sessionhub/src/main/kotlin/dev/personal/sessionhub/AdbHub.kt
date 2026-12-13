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
import java.util.concurrent.atomic.AtomicBoolean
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
    private var stopPairDiscovery: (() -> Unit)? = null
    private var instance: SessionAdb? = null
    @Volatile private var appCtx: Context? = null
    private val io = Executors.newSingleThreadExecutor()
    private val connLock = Any()
    private val connectBusy = AtomicBoolean(false)
    @Volatile private var processNoted = false

    /** Writes a line to logcat (tag SessionHub) so Diagnostics can show why the connection dropped. */
    private fun logEvent(text: String) {
        Log.i("SessionHub", "adb: $text")
    }

    private fun isAlive(): Boolean = try {
        instance?.isConnected() == true
    } catch (t: Throwable) {
        false
    }

    @Synchronized
    private fun manager(app: Context): SessionAdb {
        appCtx = app
        var m = instance
        if (!processNoted) {
            processNoted = true
            try {
                val p = app.getSharedPreferences("sessionhub_adb", Context.MODE_PRIVATE)
                val last = p.getLong("alive_ts", 0L)
                if (last > 0L) {
                    val ago = (System.currentTimeMillis() - last) / 1000
                    logEvent("app process started; the last heartbeat of the previous process was ${ago}s ago")
                }
            } catch (t: Throwable) {
            }
        }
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
        if (state == AdbState.CONNECTED) {
            val alive = try {
                m != null && m.isConnected()
            } catch (t: Throwable) {
                false
            }
            if (alive) return
            state = AdbState.DISCONNECTED
            message = "Connection lost - reconnecting..."
        }
        if (state == AdbState.DISCONNECTED) {
            val prefs = app.getSharedPreferences("sessionhub_adb", Context.MODE_PRIVATE)
            if (prefs.getInt("last_port", -1) > 0) connect(app, -1, false)
        }
    }

    fun connect(ctx: Context, port: Int = -1, scan: Boolean = true) {
        val app = ctx.applicationContext
        if (!connectBusy.compareAndSet(false, true)) return
        Thread {
            try {
                connectNow(app, port, scan)
            } finally {
                connectBusy.set(false)
            }
        }.start()
    }

    /** Only one connect runs at a time, so they cannot fight each other. */
    private fun connectNow(app: Context, manualPort: Int = -1, scan: Boolean = true) {
        synchronized(connLock) { connectLocked(app, manualPort, scan) }
    }

    private fun connectLocked(app: Context, manualPort: Int, scan: Boolean) {
        if (state == AdbState.CONNECTED && isAlive()) return
        logEvent("connecting (manualPort=$manualPort scan=$scan)")
        state = AdbState.CONNECTING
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
                    message = "Wireless debugging connected (port $port)"
                    logEvent("connected on port $port")
                    KeepAliveService.start(app)
                    return true
                }
                lastErr = "the shell did not answer"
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
        if (attempt(found)) return
        // 3) scan this phone's own local ports (127.0.0.1 only); skipped for automatic reconnects
        val open = if (scan) {
            message = "Scanning local ports for Wireless debugging..."
            scanLocalPorts()
        } else {
            emptyList()
        }
        Log.i("SessionHub", "local open ports: $open")
        var n = 0
        for (port in open) {
            if (port == pairPort) continue
            if (n >= 8) break
            n++
            message = "Trying port $port..."
            if (attempt(port)) return
        }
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
        logEvent("disconnect() called")
        try {
            instance?.disconnect()
        } catch (t: Throwable) {
        }
        state = AdbState.DISCONNECTED
        message = "Disconnected"
        appCtx?.let { KeepAliveService.stop(it) }
    }

    // ---------- input ----------

    fun tap(display: Int, x: Int, y: Int) = input("input -d $display tap $x $y")

    fun swipe(display: Int, x1: Int, y1: Int, x2: Int, y2: Int, ms: Long) =
        input("input -d $display swipe $x1 $y1 $x2 $y2 $ms")

    fun key(display: Int, code: Int) = input("input -d $display keyevent $code")

    /** Blocking. Call from a background thread. Reconnects by itself if the connection dropped. Returns the shell output, or null. */
    fun execBlocking(cmd: String): String? {
        val app = appCtx
        for (round in 0..1) {
            if (state != AdbState.CONNECTED || !isAlive()) {
                if (app == null) return null
                logEvent("exec: not connected, reconnecting (round $round)")
                connectNow(app, -1, false)
                if (state != AdbState.CONNECTED) return null
            }
            val m = instance ?: return null
            try {
                return runShell(m, cmd)
            } catch (t: Throwable) {
                logEvent("exec failed: $t")
                state = AdbState.DISCONNECTED
                message = "Connection lost: ${t.message}"
            }
        }
        return null
    }

    /** Called every few seconds by KeepAliveService: proves the connection is alive, or reconnects. Background thread only. */
    fun heartbeat(ctx: Context) {
        val app = ctx.applicationContext
        try {
            app.getSharedPreferences("sessionhub_adb", Context.MODE_PRIVATE)
                .edit().putLong("alive_ts", System.currentTimeMillis()).apply()
        } catch (t: Throwable) {
        }
        if (state == AdbState.CONNECTING || state == AdbState.PAIRING) return
        if (state == AdbState.CONNECTED) {
            val ok = try {
                val m = instance
                m != null && m.isConnected() && runShell(m, "echo hb").contains("hb")
            } catch (t: Throwable) {
                logEvent("heartbeat failed: $t")
                false
            }
            if (ok) return
            state = AdbState.DISCONNECTED
            message = "Connection lost - reconnecting..."
        }
        refresh(app)
    }

    private fun input(cmd: String) {
        if (state != AdbState.CONNECTED) return
        val m = instance ?: return
        io.execute {
            try {
                runShell(m, cmd)
            } catch (t: Throwable) {
                logEvent("input failed: $t")
                state = AdbState.DISCONNECTED
                message = "Connection lost: ${t.message}"
                appCtx?.let { connect(it, -1, false) }
            }
        }
    }

    private fun runShell(m: AbsAdbConnectionManager, cmd: String): String {
        val st = m.openStream("shell:$cmd")
        try {
            return st.openInputStream().use { String(it.readBytes()) }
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
