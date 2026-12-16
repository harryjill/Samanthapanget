package dev.personal.sessionhub

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Pag-type at key sa loob ng device. Isang pila (isang thread) para laging sunod-sunod.
 * Una: PasteBridge (sa loob ng clone process, may ACK). Kapag walang sumagot o walang naka-focus
 * na text field: adb (`input -d <display> ...`) gaya ng dati. Hindi nilo-log ang laman, haba lang.
 */
object DeviceTyper {
    private const val ACK_WAIT_MS = 700L
    private const val SILENT_LIMIT = 3
    private const val SILENT_PAUSE_MS = 20000L

    private val exec = Executors.newSingleThreadExecutor()
    private val misses = ConcurrentHashMap<Int, Int>()
    private val pausedUntil = ConcurrentHashMap<Int, Long>()
    private val lastInfo = ConcurrentHashMap<Int, String>()

    fun text(ctx: Context, targets: List<Session>, txt: String, problem: (String) -> Unit) {
        if (txt.isEmpty()) return
        val app = ctx.applicationContext
        val list = ArrayList(targets)
        exec.execute {
            for (t in list) {
                try {
                    if (!viaBridge(app, t, PasteBridge.OP_TEXT, txt, -1, 1)) adbText(t, txt, problem)
                } catch (e: Throwable) {
                    Log.w("SessionHub", "type: failed for session ${t.index + 1}: $e")
                }
            }
        }
    }

    fun key(ctx: Context, targets: List<Session>, code: Int, times: Int, problem: (String) -> Unit) {
        val app = ctx.applicationContext
        val list = ArrayList(targets)
        val n = times.coerceIn(1, 100)
        exec.execute {
            for (t in list) {
                try {
                    if (!viaBridge(app, t, PasteBridge.OP_KEY, "", code, n)) adbKey(t, code, n, problem)
                } catch (e: Throwable) {
                    Log.w("SessionHub", "type: key failed for session ${t.index + 1}: $e")
                }
            }
        }
    }

    private fun viaBridge(app: Context, t: Session, op: String, txt: String, code: Int, times: Int): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now < (pausedUntil[t.userId] ?: 0L)) return false
        val ack = PasteBridge.request(app, t.userId, op, txt, code, times, ACK_WAIT_MS)
        if (ack == null) {
            val n = (misses[t.userId] ?: 0) + 1
            misses[t.userId] = n
            Log.i("SessionHub", "type: device ${t.index + 1} bridge did not answer ($n/$SILENT_LIMIT) -> adb")
            if (n >= SILENT_LIMIT) {
                misses[t.userId] = 0
                pausedUntil[t.userId] = now + SILENT_PAUSE_MS
                Log.i("SessionHub", "type: device ${t.index + 1} bridge silent, using adb only for 20 s")
            }
            return false
        }
        misses[t.userId] = 0
        val tag = (if (ack.ok) "ok " else "no ") + ack.info
        if (lastInfo[t.userId] != tag) {
            lastInfo[t.userId] = tag
            Log.i("SessionHub", "type: device ${t.index + 1} bridge ${if (ack.ok) "ok" else "refused"}: ${ack.info}")
        }
        return ack.ok
    }

    // ---------- adb fallback ----------

    private fun keyCodeFor(c: Char): Int = when (c) {
        in 'a'..'z' -> 29 + (c - 'a')
        in '0'..'9' -> 7 + (c - '0')
        ' ' -> 62
        '.' -> 56
        ',' -> 55
        '-' -> 69
        '\n' -> 66
        else -> -1
    }

    private fun adbReady(t: Session, problem: (String) -> Unit): Boolean {
        if (AdbHub.state != AdbState.CONNECTED) {
            problem("Controls not connected. Dashboard > Connect controls.")
            return false
        }
        return t.displayId >= 0
    }

    private fun adbKey(t: Session, code: Int, times: Int, problem: (String) -> Unit) {
        if (!adbReady(t, problem)) return
        for (i in 0 until times) AdbHub.key(t.displayId, code)
        Log.i("SessionHub", "type: adb key $code x$times to device ${t.index + 1}")
    }

    private fun adbText(t: Session, txt: String, problem: (String) -> Unit) {
        if (!adbReady(t, problem)) return
        var skipped = 0
        for (c in txt) {
            if (c != '\n' && c != '\t' && (c.code < 32 || c.code > 126)) skipped++
        }
        if (txt.length > 60) {
            AdbHub.typeText(t.displayId, txt)
        } else {
            val run = StringBuilder()
            for (c in txt) {
                val kc = keyCodeFor(c)
                if (kc >= 0) {
                    if (run.isNotEmpty()) {
                        AdbHub.typeText(t.displayId, run.toString())
                        run.setLength(0)
                    }
                    AdbHub.key(t.displayId, kc)
                } else {
                    run.append(c)
                }
            }
            if (run.isNotEmpty()) AdbHub.typeText(t.displayId, run.toString())
        }
        Log.i("SessionHub", "type: adb text ${txt.length} chars to device ${t.index + 1} (skipped $skipped non-ASCII)")
        if (skipped > 0) problem("$skipped character(s) (emoji/accents) can't be typed through adb and were skipped.")
    }
}
