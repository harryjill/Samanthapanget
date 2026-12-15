package dev.personal.sessionhub

import android.content.Context
import android.util.Log
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * Maliit na helper na tumatakbo sa SHELL (sinisimulan ng Wireless debugging gamit ang app_process).
 * Walang Context dito. Tumatanggap lang ng "input ..." at "am start ..." sa localhost, may token.
 * Kapag walang kumausap dito nang 5 minuto, kusa itong lumalabas.
 */
private const val HELPER_VER = "2"

/**
 * Direktang nag-iinject ng touch/key sa isang display (parehong paraan ng scrcpy), kaya hindi na
 * kailangang mag-spawn ng bagong `input` process sa bawat tap. Kapag pumalya, ang helper ay babalik
 * sa dating paraan (ProcessBuilder), kaya hindi ito nakakasira.
 */
private object Injector {
    private var im: Any? = null
    private var inject: java.lang.reflect.Method? = null
    private var setDisplay: java.lang.reflect.Method? = null
    @Volatile private var broken = false

    @Synchronized
    private fun init(): Boolean {
        if (broken) return false
        if (inject != null) return true
        return try {
            val c = Class.forName("android.hardware.input.InputManager")
            im = c.getMethod("getInstance").invoke(null)
            inject = c.getMethod(
                "injectInputEvent",
                android.view.InputEvent::class.java,
                Int::class.javaPrimitiveType
            )
            setDisplay = android.view.InputEvent::class.java.getMethod(
                "setDisplayId",
                Int::class.javaPrimitiveType
            )
            true
        } catch (t: Throwable) {
            broken = true
            false
        }
    }

    private fun send(ev: android.view.InputEvent, display: Int) {
        setDisplay!!.invoke(ev, display)
        inject!!.invoke(im, ev, 0)
    }

    private fun touch(action: Int, down: Long, x: Float, y: Float, display: Int) {
        val now = android.os.SystemClock.uptimeMillis()
        val p = if (action == android.view.MotionEvent.ACTION_UP) 0f else 1f
        val ev = android.view.MotionEvent.obtain(down, now, action, x, y, p, 1f, 0, 1f, 1f, 0, 0)
        ev.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        try {
            send(ev, display)
        } finally {
            ev.recycle()
        }
    }

    private fun key(code: Int, action: Int, display: Int) {
        val now = android.os.SystemClock.uptimeMillis()
        val ev = android.view.KeyEvent(
            now, now, action, code, 0, 0,
            android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0,
            android.view.InputDevice.SOURCE_KEYBOARD
        )
        send(ev, display)
    }

    /** Returns "" if handled, or null if it is not a command we handle (or injection failed). */
    fun tryRun(parts: List<String>): String? {
        // input -d <display> tap x y | swipe x1 y1 x2 y2 ms | keyevent code
        val display = parts.getOrNull(2)?.toIntOrNull() ?: return null
        if (!init()) return null
        return try {
            when (parts[3]) {
                "tap" -> {
                    if (parts.size != 6) return null
                    val x = parts[4].toFloat()
                    val y = parts[5].toFloat()
                    val down = android.os.SystemClock.uptimeMillis()
                    touch(android.view.MotionEvent.ACTION_DOWN, down, x, y, display)
                    Thread.sleep(15L)
                    touch(android.view.MotionEvent.ACTION_UP, down, x, y, display)
                    ""
                }
                "swipe" -> {
                    if (parts.size != 9) return null
                    val x1 = parts[4].toFloat()
                    val y1 = parts[5].toFloat()
                    val x2 = parts[6].toFloat()
                    val y2 = parts[7].toFloat()
                    val ms = parts[8].toLong().coerceIn(30L, 3000L)
                    val steps = (ms / 16L).toInt().coerceIn(2, 60)
                    val pause = ms / steps
                    val down = android.os.SystemClock.uptimeMillis()
                    touch(android.view.MotionEvent.ACTION_DOWN, down, x1, y1, display)
                    for (i in 1 until steps) {
                        Thread.sleep(pause)
                        val f = i.toFloat() / steps
                        touch(android.view.MotionEvent.ACTION_MOVE, down, x1 + (x2 - x1) * f, y1 + (y2 - y1) * f, display)
                    }
                    Thread.sleep(pause)
                    touch(android.view.MotionEvent.ACTION_UP, down, x2, y2, display)
                    ""
                }
                "keyevent" -> {
                    if (parts.size != 5) return null
                    val code = parts[4].toIntOrNull() ?: return null
                    key(code, android.view.KeyEvent.ACTION_DOWN, display)
                    key(code, android.view.KeyEvent.ACTION_UP, display)
                    ""
                }
                else -> null
            }
        } catch (t: Throwable) {
            null
        }
    }
}

object HelperMain {
    @Volatile private var lastSeen = System.currentTimeMillis()

    private val BAD = listOf(';', '|', '&', '$', '`', '<', '>', '"', '\'', '\\', '\n')

    @JvmStatic
    fun main(args: Array<String>) {
        try {
            val port = args[0].toInt()
            val token = args[1]
            val server = ServerSocket()
            server.reuseAddress = true
            server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
            val wd = Thread {
                while (true) {
                    try {
                        Thread.sleep(30_000L)
                    } catch (e: InterruptedException) {
                    }
                    if (System.currentTimeMillis() - lastSeen > 5 * 60_000L) System.exit(0)
                }
            }
            wd.isDaemon = true
            wd.start()
            while (true) {
                val c = server.accept()
                Thread { serve(c, token) }.start()
            }
        } catch (t: Throwable) {
            System.exit(1)
        }
    }

    private fun serve(c: Socket, token: String) {
        try {
            c.soTimeout = 20_000
            val inp = DataInputStream(c.getInputStream())
            val out = DataOutputStream(c.getOutputStream())
            val t = inp.readUTF()
            val cmd = inp.readUTF()
            if (t != token) {
                out.writeUTF("ERR auth")
                out.flush()
                return
            }
            lastSeen = System.currentTimeMillis()
            out.writeUTF(run(cmd))
            out.flush()
        } catch (e: Throwable) {
        } finally {
            try {
                c.close()
            } catch (e: Throwable) {
            }
        }
    }

    private fun run(cmd: String): String {
        if (cmd == "ping") return "pong"
        if (cmd == "ver") return HELPER_VER
        if (cmd == "quit") {
            Thread {
                try {
                    Thread.sleep(200L)
                } catch (e: InterruptedException) {
                }
                System.exit(0)
            }.start()
            return "bye"
        }
        val parts = cmd.trim().split(" ").filter { it.isNotEmpty() }
        val allowed = parts.isNotEmpty() &&
            (parts[0] == "input" || (parts[0] == "am" && parts.size > 1 && parts[1] == "start"))
        if (!allowed) return "ERR not allowed"
        for (p in parts) {
            if (p.any { it in BAD }) return "ERR bad char"
        }
        if (parts.size >= 5 && parts[0] == "input" && parts[1] == "-d") {
            val fast = Injector.tryRun(parts)
            if (fast != null) return fast
        }
        return try {
            val pb = ProcessBuilder(parts)
            pb.redirectErrorStream(true)
            val p = pb.start()
            val txt = p.inputStream.bufferedReader().readText()
            if (!p.waitFor(15, TimeUnit.SECONDS)) p.destroy()
            txt.take(8000)
        } catch (e: Throwable) {
            "ERR $e"
        }
    }
}

/** Panig-app: nakikipag-usap sa helper sa 127.0.0.1. Gawin lang sa background thread. */
object Helper {
    @Volatile var alive: Boolean = false
        private set

    private fun prefs(app: Context) =
        app.getSharedPreferences("sessionhub_helper", Context.MODE_PRIVATE)

    /** Nagpapadala ng utos. Null kapag hindi maabot ang helper. */
    fun call(app: Context, cmd: String, timeoutMs: Int = 15000): String? {
        val p = prefs(app)
        val port = p.getInt("port", -1)
        val token = p.getString("token", null) ?: return null
        if (port <= 0) return null
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", port), 1500)
                s.soTimeout = timeoutMs
                val out = DataOutputStream(s.getOutputStream())
                val inp = DataInputStream(s.getInputStream())
                out.writeUTF(token)
                out.writeUTF(cmd)
                out.flush()
                inp.readUTF()
            }
        } catch (t: Throwable) {
            null
        }
    }

    fun ping(app: Context): Boolean {
        val ok = call(app, "ping", 2500) == "pong"
        alive = ok
        return ok
    }

    fun quit(app: Context) {
        call(app, "quit", 2000)
        alive = false
    }

    /**
     * Siguraduhing may buhay na helper. Kung wala, gamitin ang `shell` (adb shell) para simulan ito.
     * Gawin lang sa background thread.
     */
    fun ensure(app: Context, shell: (String) -> String): Boolean {
        if (ping(app)) {
            if (call(app, "ver", 2000) == HELPER_VER) {
                Log.i("SessionHub", "helper: reused the running helper")
                return true
            }
            Log.i("SessionHub", "helper: old version running, restarting it")
            quit(app)
            try {
                Thread.sleep(700L)
            } catch (e: InterruptedException) {
            }
        }
        val port = 40000 + SecureRandom().nextInt(20000)
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        val token = bytes.joinToString("") { "%02x".format(it) }
        prefs(app).edit().putInt("port", port).putString("token", token).apply()
        val apk = app.applicationInfo.sourceDir
        val script = "export CLASSPATH='$apk'; S=; command -v setsid >/dev/null 2>&1 && S=setsid; " +
            "\$S nohup /system/bin/app_process /system/bin dev.personal.sessionhub.HelperMain $port $token " +
            "</dev/null >/dev/null 2>&1 &"
        try {
            shell(script)
        } catch (t: Throwable) {
            Log.i("SessionHub", "helper: start command failed: $t")
            return false
        }
        for (i in 0 until 12) {
            try {
                Thread.sleep(500L)
            } catch (e: InterruptedException) {
            }
            if (ping(app)) {
                Log.i("SessionHub", "helper: started on port $port (after ${(i + 1) * 500}ms)")
                return true
            }
        }
        Log.i("SessionHub", "helper: did not answer after start (port $port)")
        return false
    }
}
