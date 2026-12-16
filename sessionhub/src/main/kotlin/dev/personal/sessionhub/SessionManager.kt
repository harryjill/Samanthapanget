package dev.personal.sessionhub

import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import top.niunaijun.blackbox.BlackBoxCore
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

class Preset(val label: String, val w: Int, val h: Int, val dpi: Int)

object Presets {
    val ALL = listOf(
        // Lahat ay 360x800 dp (px * 160 / dpi). Ang dating Low (360x640 @213) ay 270x480 dp lang,
        // mas makitid kaysa sa pinakamaliit na phone, kaya hiwa ang layout ng mga app.
        Preset("Low", 360, 800, 160),
        Preset("Medium", 540, 1200, 240),
        Preset("High", 720, 1600, 320)
    )

    fun byName(name: String?): Preset = ALL.firstOrNull { it.label == name } ?: ALL[0]
}

enum class State { STOPPED, STARTING, RUNNING }

class Stats(val cpu: Double, val ups: Double, val cores: Int)

class Session(val index: Int) {
    val userId: Int get() = index
    @Volatile var state: State = State.STOPPED
    @Volatile var error: String? = null
    @Volatile var displayId: Int = -1
    @Volatile var frame: Bitmap? = null
    @Volatile var lastFrameAt: Long = 0L
    @Volatile var framesSeen: Int = 0
    @Volatile var startedAt: Long = 0L
    @Volatile var landscape: Boolean = false
    @Volatile var tileView: View? = null
    @Volatile var fullView: View? = null
    var display: VirtualDisplay? = null
    var reader: ImageReader? = null
    var scratch: Bitmap? = null
    val launched = LinkedHashSet<String>()
    val recoverTimes = ArrayList<Long>()
}

class SessionManager(private val app: Context) {

    val sessions: List<Session> = List(8) { Session(it) }
    val frames = AtomicInteger(0)
    var onChange: (() -> Unit)? = null

    private val prefs = app.getSharedPreferences("sessionhub", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val frameThread = HandlerThread("SessionHub-frames").also { it.start() }
    private val frameHandler = Handler(frameThread.looper)
    // Slow engine/binder calls (opening an app) run here, never on the UI thread.
    private val workThread = HandlerThread("SessionHub-work").also { it.start() }
    private val work = Handler(workThread.looper)
    private val cores = Runtime.getRuntime().availableProcessors()

    /** Roblox recovery: rejoin target, scheduled rejoin, unchanged screen. */
    val roblox = RobloxRecovery(app, this)

    private var lastTicks = 0L
    private var lastTime = 0L
    private var lastFrames = 0

    // Auto recovery state
    @Volatile private var lastStopAt = 0L
    @Volatile private var liveClones = 0
    private var lastClonePids: Set<Int> = emptySet()
    private val pendingGone = HashSet<Int>()
    private var recoveryPending = false

    init {
        app.cacheDir.listFiles()?.forEach {
            if (it.name.startsWith("install-")) it.delete()
        }
    }

    // ---------- settings ----------

    var count: Int
        get() = prefs.getInt("count", 2).coerceIn(1, 8)
        private set(v) {
            prefs.edit().putInt("count", v.coerceIn(1, 8)).apply()
        }

    /** Optional: an installed app that is cloned and opened automatically in new sessions. */
    var target: String?
        get() = prefs.getString("target", null)
        set(v) {
            prefs.edit().putString("target", v).apply()
        }

    var keepAwake: Boolean
        get() = prefs.getBoolean("keep_awake", true)
        set(v) {
            prefs.edit().putBoolean("keep_awake", v).apply()
        }

    var touchSync: Boolean
        get() = prefs.getBoolean("touch_sync", false)
        set(v) {
            prefs.edit().putBoolean("touch_sync", v).apply()
        }

    /** Relaunch the apps of a session when their clone process was killed (not when the user stopped it). */
    var autoRecover: Boolean
        get() = prefs.getBoolean("auto_recover", true)
        set(v) {
            prefs.edit().putBoolean("auto_recover", v).apply()
        }

    /** Frame rate of the full (big) view. */
    var fullFps: Int
        get() = prefs.getInt("full_fps", 15).coerceIn(5, 30)
        set(v) {
            prefs.edit().putInt("full_fps", v.coerceIn(5, 30)).apply()
        }

    /** Memory guard: do not open an app when free RAM is below this many MB (0 = off). */
    var minFreeMb: Int
        get() = prefs.getInt("min_free_mb", 800).coerceIn(0, 4000)
        set(v) {
            prefs.edit().putInt("min_free_mb", v.coerceIn(0, 4000)).apply()
        }

    /** Per-device identity shown to the apps inside a session: Triple(brand, manufacturer, model). Blank = real phone. */
    fun deviceInfo(index: Int): Triple<String, String, String> = Triple(
        prefs.getString("dev_brand_$index", "") ?: "",
        prefs.getString("dev_mfr_$index", "") ?: "",
        prefs.getString("dev_model_$index", "") ?: ""
    )

    /** Saves the values and writes the file that the patched engine reads when a clone process starts. */
    fun setDeviceInfo(index: Int, brand0: String, mfr0: String, model0: String) {
        val brand = brand0.replace('\n', ' ').replace('=', ' ').trim().take(40)
        val mfr = mfr0.replace('\n', ' ').replace('=', ' ').trim().take(40)
        val model = model0.replace('\n', ' ').replace('=', ' ').trim().take(40)
        prefs.edit()
            .putString("dev_brand_$index", brand)
            .putString("dev_mfr_$index", mfr)
            .putString("dev_model_$index", model)
            .apply()
        val f = File(app.filesDir, "sessionhub_device_$index.txt")
        try {
            if (brand.isEmpty() && mfr.isEmpty() && model.isEmpty()) {
                f.delete()
            } else {
                val sb = StringBuilder()
                if (brand.isNotEmpty()) sb.append("BRAND=").append(brand).append('\n')
                if (mfr.isNotEmpty()) sb.append("MANUFACTURER=").append(mfr).append('\n')
                if (model.isNotEmpty()) sb.append("MODEL=").append(model).append('\n')
                f.writeText(sb.toString())
            }
            Log.i("SessionHub", "device info saved for session ${index + 1} (brand=${brand.isNotEmpty()} mfr=${mfr.isNotEmpty()} model=${model.isNotEmpty()})")
        } catch (t: Throwable) {
            Log.w("SessionHub", "device info save failed: $t")
        }
    }

    var fps: Int
        get() = prefs.getInt("fps", 4).coerceIn(1, 15)
        set(v) {
            prefs.edit().putInt("fps", v.coerceIn(1, 15)).apply()
        }

    fun preset(i: Int): Preset = Presets.byName(prefs.getString("preset_$i", "Low"))

    fun setPreset(s: Session, p: Preset) {
        prefs.edit().putString("preset_${s.index}", p.label).apply()
        if (s.state != State.STOPPED) restart(s)
        notifyChange()
    }

    fun setAllPresets(p: Preset) {
        for (s in sessions) setPreset(s, p)
    }

    // @JvmName avoids a JVM clash with the property setter setCount(int) of "var count".
    @JvmName("applyCount")
    fun setCount(v: Int) {
        val n = v.coerceIn(1, 8)
        count = n
        for (i in n until 8) {
            if (sessions[i].state != State.STOPPED) stop(sessions[i])
        }
        notifyChange()
    }

    fun running(): Int = sessions.take(count).count { it.state == State.RUNNING }

    // ---------- start / stop ----------

    /** Starts the session's own screen and shows its home screen on it. */
    fun start(s: Session) {
        if (s.state != State.STOPPED) return
        s.error = null
        s.state = State.STARTING
        s.framesSeen = 0
        notifyChange()
        main.post {
            try {
                ensureDisplay(s)
                launchHome(s)
                s.startedAt = SystemClock.elapsedRealtime()
                s.state = State.RUNNING
                notifyChange()
            } catch (t: Throwable) {
                Log.e("SessionHub", "start stack", t)
                fail(s, "start failed: ${why(t)}")
            }
        }
    }

    fun startAll() {
        for (i in 0 until count) {
            val s = sessions[i]
            main.postDelayed({ start(s) }, i * 1500L)
        }
    }

    fun stopAll() {
        for (s in sessions) {
            if (s.state != State.STOPPED) stop(s)
        }
    }

    fun stop(s: Session) {
        lastStopAt = SystemClock.elapsedRealtime()
        val pkgs = LinkedHashSet<String>(s.launched)
        target?.let { pkgs.add(it) }
        for (p in pkgs) {
            try {
                BlackBoxCore.get().stopPackage(p, s.userId)
            } catch (t: Throwable) {
                Log.w("SessionHub", "stop $p failed: $t")
            }
        }
        s.launched.clear()
        releaseDisplay(s)
        s.state = State.STOPPED
        notifyChange()
    }

    fun restart(s: Session) {
        stop(s)
        main.postDelayed({ start(s) }, 1200)
    }

    /**
     * Shows this session's own home screen on its virtual display.
     * Android 13 does not let a normal app start its first activity on its own (untrusted)
     * virtual display, but the adb shell may, so this goes through Wireless debugging.
     * Once this activity is on the display, the engine can open clone apps there too.
     */
    fun launchHome(s: Session) {
        if (s.displayId < 0) return
        if (AdbHub.state != AdbState.CONNECTED) {
            fail(s, "Connect controls first (Dashboard > Start pairing), then Start again.")
            return
        }
        val id = s.displayId
        val idx = s.index
        val cmd = "am start --display $id --activity-multiple-task " +
            "-n ${app.packageName}/dev.personal.sessionhub.HomeActivity " +
            "-d sessionhub://home/$idx --ei index $idx"
        Thread {
            val out = AdbHub.execBlocking(cmd)
            Log.i("SessionHub", "home launch via adb: $out")
            if (out == null) {
                Log.i("SessionHub", "session ${idx + 1}: home launch got null, adb=${AdbHub.state}, pid=${android.os.Process.myPid()}")
                fail(s, "home launch failed: controls disconnected")
            } else if (out.contains("Error") || out.contains("Exception")) {
                fail(s, "home launch failed: ${out.trim().take(400)}")
            }
        }.start()
    }

    private fun autoOpen(s: Session) {
        val pkg = target ?: return
        Thread {
            try {
                val inst: Any? = BlackBoxCore.get().isInstalled(pkg, s.userId)
                if (inst != true) {
                    BlackBoxCore.get().installPackageAsUser(pkg, s.userId)
                }
                main.postDelayed({ if (s.state == State.RUNNING) launchApp(s, pkg) }, 1500)
            } catch (t: Throwable) {
                Log.w("SessionHub", "auto-open failed: $t")
            }
        }.start()
    }

    /** Launches a package of this clone on the session's own virtual display. Safe to call from any thread. */
    fun launchApp(s: Session, pkg: String, link: Uri? = null) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { launchApp(s, pkg, link) }
            return
        }
        try {
            ensureDisplay(s)
        } catch (t: Throwable) {
            Log.e("SessionHub", "launch display failed", t)
            s.error = "launch failed: ${why(t)}"
            notifyChange()
            return
        }
        val displayId = s.displayId
        work.post { launchAppNow(s, pkg, displayId, link) }
    }

    /**
     * Roblox rejoin: isara ang app ng session na ito, maghintay sandali, buksan ulit.
     * May link = diretso sa game/server na iyon.
     */
    fun rejoin(s: Session, pkg: String, link: Uri?) {
        lastStopAt = SystemClock.elapsedRealtime()
        work.post {
            Log.i("SessionHub", "session ${s.index + 1}: rejoin $pkg link=${if (link != null) "yes" else "no"}")
            try {
                BlackBoxCore.get().stopPackage(pkg, s.userId)
            } catch (t: Throwable) {
                Log.w("SessionHub", "rejoin stop $pkg failed: $t")
            }
            SystemClock.sleep(1800L)
            val d = s.displayId
            if (s.state == State.RUNNING && d >= 0) launchAppNow(s, pkg, d, link)
        }
    }

    /** Runs on the work thread: a slow startActivity can no longer freeze the UI (ANR). */
    private fun launchAppNow(s: Session, pkg: String, displayId: Int, link: Uri? = null) {
        val t0 = SystemClock.elapsedRealtime()
        try {
            val guard = minFreeMb
            if (guard > 0) {
                val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val mi = ActivityManager.MemoryInfo()
                am.getMemoryInfo(mi)
                val free = mi.availMem / 1048576
                if (mi.lowMemory || free < guard) {
                    Log.w("SessionHub", "session ${s.index + 1}: launch of $pkg blocked by memory guard, free=${free}M limit=${guard}M low=${mi.lowMemory}")
                    main.post {
                        s.error = "Low memory: ${free} MB free (limit $guard MB). Close another device first."
                        notifyChange()
                    }
                    return
                }
            }
            val intent = BlackBoxCore.getBPackageManager().getLaunchIntentForPackage(pkg, s.userId)
            if (intent == null) {
                main.post {
                    s.error = "no launch intent for $pkg"
                    notifyChange()
                }
                return
            }
            intent.putExtra("sessionhub.display_id", displayId)
            var opened = false
            if (link != null) {
                try {
                    val view = Intent(Intent.ACTION_VIEW, link)
                    view.setPackage(pkg)
                    view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    view.putExtra("sessionhub.display_id", displayId)
                    BlackBoxCore.get().startActivity(view, s.userId)
                    opened = true
                    Log.i("SessionHub", "session ${s.index + 1}: opened $pkg with link")
                } catch (t: Throwable) {
                    Log.w("SessionHub", "session ${s.index + 1}: link launch failed, normal launch: ${why(t)}")
                }
            }
            if (!opened) BlackBoxCore.get().startActivity(intent, s.userId)
            Log.i("SessionHub", "session ${s.index + 1}: startActivity $pkg took ${SystemClock.elapsedRealtime() - t0}ms")
            main.post {
                s.launched.add(pkg)
                s.error = null
                if (s.state != State.RUNNING) s.startedAt = SystemClock.elapsedRealtime()
                s.state = State.RUNNING
                notifyChange()
            }
        } catch (t: Throwable) {
            Log.e("SessionHub", "launch stack", t)
            main.post {
                s.error = "launch failed: ${why(t)}"
                notifyChange()
            }
        }
    }

    // ---------- apps inside a session ----------

    fun installedIn(s: Session): List<Pair<String, String>> {
        val raw: Any? = try {
            BlackBoxCore.get().getInstalledPackages(0, s.userId)
        } catch (t: Throwable) {
            null
        }
        val out = ArrayList<Pair<String, String>>()
        val list: List<*> = (raw as? List<*>) ?: emptyList<Any?>()
        for (item in list) {
            val pkg: String = when (item) {
                is PackageInfo -> item.packageName
                is ApplicationInfo -> item.packageName
                else -> null
            } ?: continue
            out.add(labelFor(pkg) to pkg)
        }
        return out.sortedBy { it.first.lowercase() }
    }

    private fun labelFor(pkg: String): String = try {
        val pm = app.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (t: Throwable) {
        pkg
    }

    /** Tinatanggal ang app sa loob ng session na ito (hindi ang app sa host phone). */
    fun uninstallApp(s: Session, pkg: String, done: (String) -> Unit) {
        Thread {
            val msg = try {
                try {
                    BlackBoxCore.get().stopPackage(pkg, s.userId)
                } catch (t: Throwable) {
                    Log.w("SessionHub", "stop before uninstall $pkg failed: $t")
                }
                BlackBoxCore.get().uninstallPackageAsUser(pkg, s.userId)
                s.launched.remove(pkg)
                Log.i("SessionHub", "session ${s.index + 1}: uninstalled $pkg")
                "Deleted $pkg"
            } catch (t: Throwable) {
                Log.e("SessionHub", "uninstall $pkg failed", t)
                "Delete failed: $t"
            }
            main.post {
                done(msg)
                notifyChange()
            }
        }.start()
    }

    fun cloneApp(s: Session, pkg: String, done: (String) -> Unit) {
        Thread {
            val msg = try {
                val r = BlackBoxCore.get().installPackageAsUser(pkg, s.userId)
                "Added $pkg: ${describe(r)}"
            } catch (t: Throwable) {
                "Add failed: $t"
            }
            main.post { done(msg) }
        }.start()
    }

    fun installApk(s: Session, uri: Uri, done: (String) -> Unit) {
        Thread {
            val msg = try {
                val f = File(app.cacheDir, "install-${System.currentTimeMillis()}.apk")
                app.contentResolver.openInputStream(uri).use { input ->
                    if (input == null) error("cannot open the file")
                    f.outputStream().use { out -> input.copyTo(out) }
                }
                val r = BlackBoxCore.get().installPackageAsUser(f, s.userId)
                "APK install finished: ${describe(r)}"
            } catch (t: Throwable) {
                "APK install failed: $t"
            }
            main.post { done(msg) }
        }.start()
    }

    private fun describe(r: Any?): String {
        if (r == null) return "null"
        return try {
            val fs = r.javaClass.fields.filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }
            if (fs.isEmpty()) r.toString()
            else fs.joinToString(", ") { "${it.name}=${it.get(r)}" }
        } catch (t: Throwable) {
            r.toString()
        }
    }

    // ---------- virtual display + frames ----------

    private fun ensureDisplay(s: Session) {
        if (s.display != null) return
        val p = preset(s.index)
        val pw = if (s.landscape) p.h else p.w
        val ph = if (s.landscape) p.w else p.h
        val reader = ImageReader.newInstance(pw, ph, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ r -> onImage(s, r) }, frameHandler)
        val dm = app.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val vd = dm.createVirtualDisplay(
            "SessionHub-${s.index + 1}", pw, ph, p.dpi, reader.surface,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        )
        if (vd == null) {
            reader.close()
            throw IllegalStateException("createVirtualDisplay returned null")
        }
        val bmp = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.BLACK)
        s.reader = reader
        s.display = vd
        s.displayId = vd.display.displayId
        s.frame = bmp
        Log.i("SessionHub", "session ${s.index + 1}: display id ${s.displayId} (${pw}x${ph} px, dpi ${p.dpi} = ${pw * 160 / p.dpi}x${ph * 160 / p.dpi} dp)")
    }

    /**
     * Palitan ang portrait/landscape ng session. v15: hindi na simpleng resize ng VirtualDisplay
     * (ang app sa loob ay hindi nagre-layout kaya hiwa/magulo ang larawan). Ngayon: isinasara ang
     * apps ng session, gumagawa ng BAGONG display sa bagong laki, ipinapakita ulit ang home,
     * at binubuksan ulit ang mga app (Roblox na may rejoin target ay babalik sa target).
     * HINDI pa nasusubukan sa X6837: tingnan ang log "rotate:".
     */
    fun rotate(s: Session) {
        s.landscape = !s.landscape
        if (s.display == null || s.state != State.RUNNING) {
            Log.i("SessionHub", "rotate: session ${s.index + 1} landscape=${s.landscape} (display not running, applies on next start)")
            notifyChange()
            return
        }
        val pkgs = ArrayList<String>(s.launched)
        Log.i("SessionHub", "rotate: session ${s.index + 1} -> landscape=${s.landscape}, recreate display, reopen ${pkgs.size} app(s)")
        lastStopAt = SystemClock.elapsedRealtime()
        for (p in pkgs) {
            try {
                BlackBoxCore.get().stopPackage(p, s.userId)
            } catch (t: Throwable) {
                Log.w("SessionHub", "rotate: stop $p failed: $t")
            }
        }
        s.launched.clear()
        releaseDisplay(s)
        try {
            ensureDisplay(s)
        } catch (t: Throwable) {
            s.landscape = !s.landscape
            Log.w("SessionHub", "rotate: FAILED to recreate display: ${why(t)}")
            fail(s, "rotate failed: ${why(t)}")
            return
        }
        launchHome(s)
        var delay = 3000L
        for (p in pkgs) {
            val d = delay
            main.postDelayed({
                if (s.state == State.RUNNING) {
                    val link = if (p in RobloxRecovery.PACKAGES && roblox.master && roblox.enabled(s.index)) roblox.targetUri(s.index) else null
                    launchApp(s, p, link)
                }
            }, d)
            delay += 2500L
        }
        notifyChange()
    }

    private fun releaseDisplay(s: Session) {
        try { s.display?.release() } catch (t: Throwable) { }
        try { s.reader?.close() } catch (t: Throwable) { }
        s.display = null
        s.reader = null
        s.displayId = -1
        s.frame = null
        s.scratch = null
    }

    private fun onImage(s: Session, reader: ImageReader) {
        val img = try {
            reader.acquireLatestImage()
        } catch (t: Throwable) {
            null
        } ?: return
        try {
            val now = SystemClock.elapsedRealtime()
            val interval = if (s.fullView != null) 1000L / fullFps else 1000L / fps
            if (now - s.lastFrameAt < interval) return
            s.lastFrameAt = now

            val frame = s.frame ?: return
            if (s.framesSeen == 0) {
                Log.i("SessionHub", "session ${s.index + 1}: first frame image ${img.width}x${img.height}, bitmap ${frame.width}x${frame.height}")
            }
            val plane = img.planes[0]
            val stridePx = plane.rowStride / plane.pixelStride
            if (stridePx == frame.width && img.height == frame.height) {
                val direct = plane.buffer
                direct.rewind()
                if (direct.remaining() >= frame.byteCount) {
                    frame.copyPixelsFromBuffer(direct)
                    s.framesSeen++
                    frames.incrementAndGet()
                    s.tileView?.postInvalidate()
                    s.fullView?.postInvalidate()
                    return
                }
            }
            var scratch = s.scratch
            if (scratch == null || scratch.width != stridePx || scratch.height != img.height) {
                scratch = Bitmap.createBitmap(stridePx, img.height, Bitmap.Config.ARGB_8888)
                s.scratch = scratch
            }
            val buf = plane.buffer
            buf.rewind()
            val need = scratch.byteCount
            val src: ByteBuffer = if (buf.remaining() >= need) {
                buf
            } else {
                val b = ByteBuffer.allocate(need)
                b.put(buf)
                b.rewind()
                b
            }
            scratch.copyPixelsFromBuffer(src)
            Canvas(frame).drawBitmap(scratch, 0f, 0f, null)
            s.framesSeen++
            frames.incrementAndGet()
            s.tileView?.postInvalidate()
            s.fullView?.postInvalidate()
        } catch (t: Throwable) {
            Log.w("SessionHub", "frame copy failed: $t")
        } finally {
            img.close()
        }
    }

    /** Prints the whole cause chain, because the engine wraps the real error in "Oops!". */
    private fun why(t: Throwable): String {
        val sb = StringBuilder()
        var c: Throwable? = t
        var n = 0
        while (c != null && n < 6) {
            sb.append(c.javaClass.simpleName).append(": ").append(c.message)
            val top = c.stackTrace.firstOrNull()
            if (top != null) sb.append(" @").append(top.className.substringAfterLast('.')).append('.').append(top.methodName)
            sb.append(" <- ")
            c = c.cause
            n++
        }
        return sb.toString()
    }

    private fun fail(s: Session, msg: String) {
        Log.e("SessionHub", "session ${s.index + 1}: $msg")
        main.post {
            s.error = msg
            releaseDisplay(s)
            s.state = State.STOPPED
            notifyChange()
        }
    }

    private fun notifyChange() {
        main.post { onChange?.invoke() }
    }

    // ---------- stats + log ----------

    /** Total CPU ticks of every process of this app (host, engine and clones share our uid). */
    private fun procTicks(): Long {
        var total = 0L
        val dirs = File("/proc").listFiles() ?: return 0L
        for (d in dirs) {
            val n = d.name
            if (n.isEmpty() || !n[0].isDigit()) continue
            try {
                val line = File(d, "stat").readText()
                val rest = line.substring(line.lastIndexOf(')') + 2).split(' ')
                total += rest[11].toLong() + rest[12].toLong()
            } catch (t: Throwable) {
            }
        }
        return total
    }

    fun sample(): Stats {
        val now = SystemClock.elapsedRealtime()
        val ticks = procTicks()
        val fr = frames.get()
        val dt = (now - lastTime) / 1000.0
        var cpu = 0.0
        var ups = 0.0
        if (lastTime != 0L && dt > 0.2) {
            val delta = (ticks - lastTicks).coerceAtLeast(0L)
            cpu = (delta / 100.0) / dt / cores * 100.0
            ups = (fr - lastFrames) / dt
        }
        lastTime = now
        lastTicks = ticks
        lastFrames = fr
        return Stats(cpu, ups, cores)
    }

    // ---------- diagnostics (logging only; walang binago sa logic ng koneksyon) ----------

    private val logFile = File(app.filesDir, "sessionhub-log.txt")
    private val logOld = File(app.filesDir, "sessionhub-log.old")
    private val logLock = Any()

    init {
        if (isMainProcess()) {
            startRecorder()
            startHeartbeat()
            roblox.start()
        }
    }

    private fun isMainProcess(): Boolean = try {
        Application.getProcessName() == app.packageName
    } catch (t: Throwable) {
        true
    }

    private fun fmtTime(ms: Long): String =
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(ms))

    private fun keep(l: String): Boolean =
        l.contains("SessionHub") || l.contains("AndroidRuntime") ||
            l.contains("FATAL") || l.contains("BlackBox") ||
            l.contains("Fatal signal") || l.contains(" libc ")

    private fun appendLog(line: String) {
        synchronized(logLock) {
            try {
                if (logFile.length() > 400_000L) {
                    logOld.delete()
                    logFile.renameTo(logOld)
                }
                logFile.appendText(line + "\n")
            } catch (t: Throwable) {
            }
        }
    }

    /** Sinasalo ang logcat ng sariling app (kasama ang :pN) sa file, para hindi matabunan ng ingay ng laro. */
    private fun startRecorder() {
        val pid = android.os.Process.myPid()
        val lastPid = prefs.getInt("last_pid", -1)
        val lastBeat = prefs.getLong("last_beat", 0L)
        val ago = if (lastBeat > 0L) "${(System.currentTimeMillis() - lastBeat) / 1000}s" else "n/a"
        Log.i("SessionHub", "manager: started pid=$pid, previous pid=$lastPid, last heartbeat $ago ago")
        prefs.edit().putInt("last_pid", pid).apply()
        val t = Thread {
            try {
                val dump = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "threadtime"))
                val old = dump.inputStream.bufferedReader().readLines().filter { keep(it) }.takeLast(300)
                dump.destroy()
                appendLog("=== buffer at start, pid=$pid ===")
                for (l in old) appendLog(l)
                appendLog("=== live ===")
                val p = Runtime.getRuntime().exec(arrayOf("logcat", "-T", "1", "-v", "threadtime"))
                p.inputStream.bufferedReader().forEachLine { l -> if (keep(l)) appendLog(l) }
            } catch (e: Throwable) {
                Log.w("SessionHub", "log recorder stopped: $e")
            }
        }
        t.isDaemon = true
        t.name = "SessionHub-logrec"
        t.start()
    }

    /** Bawat 5 segundo: pid, adb state, RAM. Ito ang timeline bago mag-disconnect. */
    private fun startHeartbeat() {
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val ht = HandlerThread("SessionHub-hb")
        ht.start()
        val h = Handler(ht.looper)
        h.post(object : Runnable {
            override fun run() {
                try {
                    val mi = ActivityManager.MemoryInfo()
                    am.getMemoryInfo(mi)
                    val mine = am.runningAppProcesses
                        ?.filter { it.pkgList?.contains(app.packageName) == true } ?: emptyList()
                    var pssKb = 0
                    val parts = ArrayList<String>()
                    if (mine.isNotEmpty()) {
                        val infos = am.getProcessMemoryInfo(mine.map { it.pid }.toIntArray())
                        for (i in mine.indices) {
                            val kb = infos[i].totalPss
                            pssKb += kb
                            parts.add("${mine[i].processName.substringAfter(':', "main")}=${kb / 1024}M")
                        }
                    }
                    Log.i(
                        "SessionHubHB",
                        "hb pid=${android.os.Process.myPid()} adb=${AdbHub.state} " +
                            "avail=${mi.availMem / 1048576}M low=${mi.lowMemory} thr=${mi.threshold / 1048576}M " +
                            "procs=${mine.size} pss=${pssKb / 1024}M [${parts.joinToString(" ")}] running=${running()} " +
                            "frameAge=[${sessions.filter { it.state == State.RUNNING }.joinToString(" ") { "${it.index + 1}:${(SystemClock.elapsedRealtime() - it.lastFrameAt) / 1000}s" }}]"
                    )
                    checkRecovery(
                        mine.filter { Regex(":p\\d+$").containsMatchIn(it.processName) }.map { it.pid }.toSet()
                    )
                    prefs.edit().putLong("last_beat", System.currentTimeMillis()).apply()
                } catch (e: Throwable) {
                    Log.w("SessionHubHB", "hb failed: $e")
                }
                h.postDelayed(this, 5000L)
            }
        })
    }

    /** Runs on the heartbeat thread: notice that a clone process (:pN) disappeared. */
    private fun checkRecovery(now: Set<Int>) {
        val gone = lastClonePids - now
        lastClonePids = now
        liveClones = now.size
        if (gone.isEmpty() || !autoRecover) return
        if (SystemClock.elapsedRealtime() - lastStopAt < 15000L) return
        Log.i("SessionHub", "recovery: clone process gone pids=$gone, live=${now.size}")
        main.post {
            pendingGone.addAll(gone)
            scheduleRecovery()
        }
    }

    private fun scheduleRecovery() {
        if (recoveryPending) return
        recoveryPending = true
        main.postDelayed({
            recoveryPending = false
            val gonePids = HashSet<Int>(pendingGone)
            pendingGone.clear()
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val infos = try {
                am.getHistoricalProcessExitReasons(app.packageName, 0, 10).filter { it.pid in gonePids }
            } catch (t: Throwable) {
                emptyList()
            }
            val normal = setOf(
                ApplicationExitInfo.REASON_EXIT_SELF,
                ApplicationExitInfo.REASON_USER_REQUESTED,
                ApplicationExitInfo.REASON_USER_STOPPED
            )
            val abnormal = infos.isEmpty() || infos.any { it.reason !in normal }
            if (!abnormal) {
                Log.i("SessionHub", "recovery: process ended normally, nothing to do")
                return@postDelayed
            }
            val expected = sessions.filter { it.state == State.RUNNING }.sumOf { it.launched.size }
            if (expected == 0 || liveClones >= expected) {
                Log.i("SessionHub", "recovery: live=$liveClones expected=$expected, nothing to relaunch")
                return@postDelayed
            }
            val t0 = SystemClock.elapsedRealtime()
            var delay = 0L
            for (s in sessions) {
                if (s.state != State.RUNNING || s.launched.isEmpty() || s.display == null) continue
                s.recoverTimes.removeAll { t0 - it > 600000L }
                if (s.recoverTimes.size >= 3) {
                    Log.w("SessionHub", "session ${s.index + 1}: auto recovery gave up (3 tries in 10 min)")
                    s.error = "Auto recovery stopped after 3 tries in 10 minutes"
                    continue
                }
                s.recoverTimes.add(t0)
                for (pkg in ArrayList(s.launched)) {
                    val d = delay
                    main.postDelayed({
                        if (s.state == State.RUNNING) {
                            Log.i("SessionHub", "session ${s.index + 1}: auto recovery relaunch $pkg (try ${s.recoverTimes.size})")
                            launchApp(s, pkg, roblox.linkForCrash(s, pkg))
                        }
                    }, d)
                    delay += 2500L
                }
            }
            notifyChange()
        }, 8000L)
    }

    private fun reasonName(r: Int): String = when (r) {
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED(killed)"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_FREEZER -> "FREEZER"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        else -> "reason=$r"
    }

    /** Opisyal na talaan ng Android kung bakit namatay ang mga process ng app (hal. LOW_MEMORY). */
    private fun exitReasons(): String = try {
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val list = am.getHistoricalProcessExitReasons(app.packageName, 0, 10)
        if (list.isEmpty()) {
            "(walang naitala)"
        } else {
            list.joinToString("\n") { e ->
                "${fmtTime(e.timestamp)} pid=${e.pid} ${e.processName} ${reasonName(e.reason)} " +
                    "imp=${e.importance} pss=${e.pss / 1024}M ${e.description ?: ""}"
            }
        }
    } catch (e: Throwable) {
        "exit reasons failed: $e"
    }

    private fun readRecorded(): List<String> = synchronized(logLock) {
        try {
            val out = ArrayList<String>()
            if (logOld.exists()) out.addAll(logOld.readLines())
            if (logFile.exists()) out.addAll(logFile.readLines())
            out
        } catch (e: Throwable) {
            emptyList()
        }
    }

    private fun cut(l: String): String = if (l.length > 200) l.take(200) + "..." else l

    fun readLog(): String = try {
        val sb = StringBuilder()
        sb.append("now ${fmtTime(System.currentTimeMillis())}  pid=${android.os.Process.myPid()}\n")
        sb.append("adb=${AdbHub.state} / ${AdbHub.message}\n")
        sb.append("${Build.MODEL}  sdk=${Build.VERSION.SDK_INT}\n")
        sb.append("\n[A] PROCESS EXITS (talaan ng Android)\n").append(exitReasons()).append("\n")
        val all = readRecorded()
        if (all.isEmpty()) {
            sb.append("\n(recorder file walang laman - baka hinaharang ang logcat)\n")
        } else {
            val quiet = { l: String ->
                l.contains("adb: refresh called") || l.contains("adb: probe ok") ||
                    l.contains("alias com.roblox") || l.contains("paste:") || l.contains("type:") ||
                    l.contains("ime probe") || l.contains("orient probe")
            }
            val ev = all.filter { it.contains("SessionHub") && !it.contains("SessionHubHB") && !quiet(it) }.takeLast(60)
            sb.append("\n[B] EVENTS (adb, session, mem)\n")
            for (l in ev) sb.append(cut(l)).append("\n")
            val typ = all.filter { it.contains("paste:") || it.contains("type:") || it.contains("display probe") || it.contains("first frame") || it.contains(": display id") }.takeLast(50)
            sb.append("\n[F] TYPING / DISPLAY\n")
            for (l in typ) sb.append(cut(l)).append("\n")
            val ime = all.filter { it.contains("ime probe") }.takeLast(6)
            sb.append("\n[G] IME PROBE\n")
            for (l in ime) sb.append(l.take(400)).append("\n")
            val nat = all.filter { it.contains("Fatal signal") || it.contains(" libc ") }.takeLast(12)
            sb.append("\n[H] NATIVE CRASH\n")
            for (l in nat) sb.append(cut(l)).append("\n")
            val hb = all.filter { it.contains("SessionHubHB") }.takeLast(25)
            sb.append("\n[C] HEARTBEAT (bawat 5s)\n")
            for (l in hb) sb.append(cut(l)).append("\n")
            val crash = all.filter { it.contains("AndroidRuntime") || it.contains("FATAL") }.takeLast(15)
            sb.append("\n[D] CRASH\n")
            for (l in crash) sb.append(cut(l)).append("\n")
            val eng = all.filter { it.contains("BlackBox") }.takeLast(15)
            sb.append("\n[E] ENGINE\n")
            for (l in eng) sb.append(cut(l)).append("\n")
        }
        sb.toString()
    } catch (t: Throwable) {
        "readLog failed: $t"
    }
}
