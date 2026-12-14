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
            Log.i("SessionHub", "helper: reused the running helper")
            return true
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
