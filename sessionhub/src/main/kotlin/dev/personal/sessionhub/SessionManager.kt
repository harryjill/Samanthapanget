package dev.personal.sessionhub

import android.app.ActivityOptions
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
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import top.niunaijun.blackbox.BlackBoxCore
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

class Preset(val label: String, val w: Int, val h: Int, val dpi: Int)

object Presets {
    val ALL = listOf(
        Preset("Low", 360, 640, 213),
        Preset("Medium", 540, 960, 280),
        Preset("High", 720, 1280, 320)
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
    @Volatile var tileView: View? = null
    @Volatile var fullView: View? = null
    var display: VirtualDisplay? = null
    var reader: ImageReader? = null
    var scratch: Bitmap? = null
    val launched = LinkedHashSet<String>()
}

class SessionManager(private val app: Context) {

    val sessions: List<Session> = List(8) { Session(it) }
    val frames = AtomicInteger(0)
    var onChange: (() -> Unit)? = null

    private val prefs = app.getSharedPreferences("sessionhub", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val frameThread = HandlerThread("SessionHub-frames").also { it.start() }
    private val frameHandler = Handler(frameThread.looper)
    private val cores = Runtime.getRuntime().availableProcessors()

    private var lastTicks = 0L
    private var lastTime = 0L
    private var lastFrames = 0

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

    /** Launches a package of this clone on the session's own virtual display. */
    fun launchApp(s: Session, pkg: String) {
        try {
            ensureDisplay(s)
            val intent = BlackBoxCore.getBPackageManager().getLaunchIntentForPackage(pkg, s.userId)
            if (intent == null) {
                s.error = "no launch intent for $pkg"
                notifyChange()
                return
            }
            intent.putExtra("sessionhub.display_id", s.displayId)
            BlackBoxCore.get().startActivity(intent, s.userId)
            s.launched.add(pkg)
            if (s.state != State.RUNNING) s.startedAt = SystemClock.elapsedRealtime()
            s.state = State.RUNNING
            notifyChange()
        } catch (t: Throwable) {
            Log.e("SessionHub", "launch stack", t)
            s.error = "launch failed: ${why(t)}"
            notifyChange()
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
        val reader = ImageReader.newInstance(p.w, p.h, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ r -> onImage(s, r) }, frameHandler)
        val dm = app.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val vd = dm.createVirtualDisplay(
            "SessionHub-${s.index + 1}", p.w, p.h, p.dpi, reader.surface,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        )
        if (vd == null) {
            reader.close()
            throw IllegalStateException("createVirtualDisplay returned null")
        }
        val bmp = Bitmap.createBitmap(p.w, p.h, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.BLACK)
        s.reader = reader
        s.display = vd
        s.displayId = vd.display.displayId
        s.frame = bmp
        Log.i("SessionHub", "session ${s.index + 1}: display id ${s.displayId} (${p.w}x${p.h})")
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
            val interval = if (s.fullView != null) 66L else 1000L / fps
            if (now - s.lastFrameAt < interval) return
            s.lastFrameAt = now

            val frame = s.frame ?: return
            val plane = img.planes[0]
            val stridePx = plane.rowStride / plane.pixelStride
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

    fun readLog(): String = try {
        val p = ProcessBuilder("logcat", "-d", "-v", "threadtime", "-t", "30000")
            .redirectErrorStream(true).start()
        val mine = "dev.personal.sessionhub"
        val lines = p.inputStream.bufferedReader().readLines()
        p.destroy()
        lines
            .filter { l ->
                l.contains("SessionHub") ||
                    l.contains("AndroidRuntime") ||
                    l.contains("FATAL") ||
                    l.contains("BlackBox") ||
                    ((l.contains("ActivityManager") || l.contains("ActivityTaskManager") ||
                        l.contains("lowmemorykiller") || l.contains("am_kill") ||
                        l.contains("am_proc_died")) && l.contains(mine))
            }
            .takeLast(150)
            .joinToString("\n")
            .takeLast(14000)
            .ifEmpty { "(no matching log lines)" }
    } catch (t: Throwable) {
        "logcat failed: $t"
    }
}
