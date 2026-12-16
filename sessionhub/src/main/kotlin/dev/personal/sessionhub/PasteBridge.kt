package dev.personal.sessionhub

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.util.Log
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import top.niunaijun.blackbox.app.BActivityThread
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Teksto at key papasok SA LOOB ng device (hindi sa adb).
 *
 * Ang mga clone ay tumatakbo sa mga ":pN" process ng sarili nating app, kaya ang code natin ay nasa
 * loob din ng process ng laro. Host -> clone: broadcast (userId, op, seq, text/keyCode).
 * Clone -> host: broadcast na ACK (seq, ok, reachable, info) para malaman ng host kung tumalab.
 * Kapag walang ACK o hindi tumalab, ang DeviceTyper ang gagamit ng adb bilang fallback.
 *
 * HINDI pa nasusubukan sa phone. Tingnan ang mga log na "paste:" at "type:" sa Diagnostics.
 * Hindi nilo-log ang laman ng tinype, haba lang.
 */
object PasteBridge {
    const val ACTION = "dev.personal.sessionhub.PASTE"
    const val ACTION_ACK = "dev.personal.sessionhub.PASTE_ACK"
    const val OP_TEXT = "text"
    const val OP_KEY = "key"

    class Ack(val ok: Boolean, val reachable: Boolean, val info: String)

    private class Res(val ok: Boolean, val reachable: Boolean, val info: String)

    private var cloneRegistered = false
    private var hostRegistered = false
    private val seqGen = AtomicLong(1L)
    private val waiting = ConcurrentHashMap<Long, CountDownLatch>()
    private val results = ConcurrentHashMap<Long, Ack>()

    private fun processName(): String = try {
        Application.getProcessName() ?: ""
    } catch (t: Throwable) {
        ""
    }

    // ---------- host (main process) ----------

    /** Main process lang: tumatanggap ng ACK mula sa mga clone process. */
    fun registerInHost(app: Application) {
        if (hostRegistered) return
        if (processName() != app.packageName) return
        hostRegistered = true
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val seq = i.getLongExtra("seq", -1L)
                if (seq < 0L) return
                results[seq] = Ack(
                    i.getBooleanExtra("ok", false),
                    i.getBooleanExtra("reachable", false),
                    i.getStringExtra("info") ?: ""
                )
                waiting[seq]?.countDown()
            }
        }
        try {
            app.registerReceiver(r, IntentFilter(ACTION_ACK), Context.RECEIVER_NOT_EXPORTED)
            Log.i("SessionHub", "paste: ack receiver ready in ${processName()}")
            startAckServer(app.packageName)
        } catch (t: Throwable) {
            hostRegistered = false
            Log.w("SessionHub", "paste: ack register failed: $t")
        }
    }

    private fun sockName(pkg: String) = "sessionhub.ack.$pkg"

    /** Ikalawang daan ng ACK: abstract unix socket (hindi dumadaan sa broadcast na maaaring harangin ng engine). */
    private fun startAckServer(pkg: String) {
        Thread {
            try {
                val server = LocalServerSocket(sockName(pkg))
                Log.i("SessionHub", "paste: ack socket ready")
                while (true) {
                    val c = server.accept()
                    try {
                        val line = c.inputStream.bufferedReader().readLine() ?: ""
                        val p = line.split("|", limit = 4)
                        if (p.size >= 3) {
                            val seq = p[0].toLongOrNull()
                            if (seq != null) {
                                results[seq] = Ack(p[1] == "1", p[2] == "1", if (p.size > 3) p[3] else "")
                                waiting[seq]?.countDown()
                            }
                        }
                    } catch (t: Throwable) {
                    } finally {
                        try { c.close() } catch (t: Throwable) { }
                    }
                }
            } catch (t: Throwable) {
                Log.w("SessionHub", "paste: ack socket failed: $t")
            }
        }.apply { isDaemon = true; name = "paste-ack" }.start()
    }

    private fun sendAckSocket(pkg: String, seq: Long, res: Res): Boolean {
        return try {
            val ls = LocalSocket()
            ls.connect(LocalSocketAddress(sockName(pkg), LocalSocketAddress.Namespace.ABSTRACT))
            val info = res.info.replace('\n', ' ').replace('|', '/').take(200)
            ls.outputStream.write("$seq|${if (res.ok) 1 else 0}|${if (res.reachable) 1 else 0}|$info\n".toByteArray())
            ls.outputStream.flush()
            ls.close()
            true
        } catch (t: Throwable) {
            Log.w("SessionHub", "paste: ack socket send failed: $t")
            false
        }
    }

    /**
     * Blocking: tawagin sa background thread. Ipinapadala ang op sa device na may userId at hinihintay
     * ang ACK. Null = walang sumagot sa loob ng timeoutMs (hindi nakarating o hindi nagrehistro ang clone).
     */
    fun request(ctx: Context, userId: Int, op: String, text: String, keyCode: Int, times: Int, timeoutMs: Long): Ack? {
        val seq = seqGen.getAndIncrement()
        val latch = CountDownLatch(1)
        waiting[seq] = latch
        try {
            val i = Intent(ACTION)
            i.setPackage(ctx.packageName)
            i.putExtra("userId", userId)
            i.putExtra("op", op)
            i.putExtra("seq", seq)
            i.putExtra("text", if (text.length > 20000) text.substring(0, 20000) else text)
            i.putExtra("keyCode", keyCode)
            i.putExtra("times", times)
            ctx.sendBroadcast(i)
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) return null
            return results[seq]
        } catch (t: Throwable) {
            Log.w("SessionHub", "paste: request failed: $t")
            return null
        } finally {
            waiting.remove(seq)
            results.remove(seq)
        }
    }

    // ---------- clone process (:pN) ----------

    /** Tawagin sa SessionHubApp.onCreate. Sa ibang process ay walang ginagawa. */
    fun registerInClone(app: Application) {
        if (cloneRegistered) return
        val proc = processName()
        if (!Regex(":p\\d+$").containsMatchIn(proc)) return
        cloneRegistered = true
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val want = i.getIntExtra("userId", -1)
                val me = try {
                    BActivityThread.getUserId()
                } catch (t: Throwable) {
                    -2
                }
                if (want != me) return
                val seq = i.getLongExtra("seq", -1L)
                val op = i.getStringExtra("op") ?: OP_TEXT
                val res = try {
                    if (op == OP_KEY) {
                        pressKey(i.getIntExtra("keyCode", -1), i.getIntExtra("times", 1).coerceIn(1, 100))
                    } else {
                        paste(i.getStringExtra("text") ?: "")
                    }
                } catch (t: Throwable) {
                    Res(false, true, "error: $t")
                }
                Log.i("SessionHub", "paste: user $me process=$proc op=$op -> ${if (res.ok) "ok" else "FAIL"} ${res.info}")
                if (seq >= 0L) {
                    val viaSock = sendAckSocket(app.packageName, seq, res)
                    if (!viaSock) try {
                        val a = Intent(ACTION_ACK)
                        a.setPackage(app.packageName)
                        a.putExtra("seq", seq)
                        a.putExtra("ok", res.ok)
                        a.putExtra("reachable", res.reachable)
                        a.putExtra("info", res.info.take(200))
                        app.sendBroadcast(a)
                    } catch (t: Throwable) {
                        Log.w("SessionHub", "paste: ack send failed in $proc: $t")
                    }
                }
            }
        }
        try {
            app.registerReceiver(r, IntentFilter(ACTION), Context.RECEIVER_NOT_EXPORTED)
            Log.i("SessionHub", "paste: receiver ready in $proc")
        } catch (t: Throwable) {
            cloneRegistered = false
            Log.w("SessionHub", "paste: register failed in $proc: $t")
        }
    }

    /** Ang activity ng app na nakikita ngayon (hindi paused) sa process na ito. */
    private fun topActivity(): Activity? {
        val atCls = Class.forName("android.app.ActivityThread")
        val at = atCls.getMethod("currentActivityThread").invoke(null) ?: return null
        val f = atCls.getDeclaredField("mActivities")
        f.isAccessible = true
        val map = f.get(at) as? Map<*, *> ?: return null
        var best: Activity? = null
        for (rec in map.values) {
            if (rec == null) continue
            val rc = rec.javaClass
            val fa = rc.getDeclaredField("activity")
            fa.isAccessible = true
            val act = fa.get(rec) as? Activity ?: continue
            val fp = rc.getDeclaredField("paused")
            fp.isAccessible = true
            if (!fp.getBoolean(rec)) best = act
        }
        return best
    }

    private fun rootViews(act: Activity): List<View> {
        val out = ArrayList<View>()
        act.window?.decorView?.let { out.add(it) }
        try {
            val cls = Class.forName("android.view.WindowManagerGlobal")
            val g = cls.getMethod("getInstance").invoke(null)
            val f = cls.getDeclaredField("mViews")
            f.isAccessible = true
            val l = f.get(g) as? List<*>
            if (l != null) for (v in l) if (v is View && !out.contains(v)) out.add(v)
        } catch (t: Throwable) {
        }
        return out
    }

    private fun findEditor(act: Activity): View? {
        val cf = act.currentFocus
        if (cf != null && cf.onCheckIsTextEditor()) return cf
        // ang view na kasalukuyang pinaglilingkuran ng keyboard
        try {
            val imm = act.getSystemService(Context.INPUT_METHOD_SERVICE)
            val f = imm.javaClass.getDeclaredField("mServedView")
            f.isAccessible = true
            val v = f.get(imm) as? View
            if (v != null && v.onCheckIsTextEditor()) return v
        } catch (t: Throwable) {
        }
        val roots = rootViews(act)
        for (r in roots) scan(r, true)?.let { return it }
        for (r in roots) scan(r, false)?.let { return it }
        return null
    }

    private fun scan(v: View, needFocus: Boolean): View? {
        if (v.onCheckIsTextEditor() && (if (needFocus) v.isFocused else v.isShown)) return v
        if (v is ViewGroup) {
            for (k in 0 until v.childCount) {
                scan(v.getChildAt(k), needFocus)?.let { return it }
            }
        }
        return null
    }

    private fun countEditors(v: View): Int {
        var n = if (v.onCheckIsTextEditor()) 1 else 0
        if (v is ViewGroup) for (k in 0 until v.childCount) n += countEditors(v.getChildAt(k))
        return n
    }

    /** Maikling paglalarawan para sa log kapag walang makitang editor (walang laman ng teksto). */
    private fun describe(act: Activity): String {
        val roots = rootViews(act)
        var editors = 0
        for (r in roots) editors += countEditors(r)
        val cf = act.currentFocus
        return "focus=${cf?.javaClass?.simpleName ?: "none"} roots=${roots.size} editors=$editors"
    }

    /** Kapag walang editor view: ipadala bilang key events sa activity (parang hardware keyboard). */
    private fun typeAsKeys(act: Activity, text: String): Res {
        val map = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
        val evs = map.getEvents(text.toCharArray()) ?: return Res(false, true, "no key events for text; ${describe(act)}")
        var handled = 0
        for (e in evs) if (act.dispatchKeyEvent(e)) handled++
        val ok = evs.isNotEmpty() && handled == evs.size
        return Res(ok, true, "key events to ${act.javaClass.simpleName}: handled $handled/${evs.size}; ${describe(act)}")
    }

    private fun paste(text: String): Res {
        val act = topActivity() ?: return Res(false, false, "no active activity in this process")
        val v = findEditor(act) ?: return typeAsKeys(act, text)
        if (v is EditText) {
            val ed = v.text
            val a = v.selectionStart.coerceAtLeast(0)
            val b = v.selectionEnd.coerceAtLeast(0)
            ed.replace(minOf(a, b), maxOf(a, b), text)
            return Res(true, true, "EditText in ${act.javaClass.simpleName} (${text.length} chars)")
        }
        val ic = v.onCreateInputConnection(EditorInfo())
            ?: return Res(false, true, "view ${v.javaClass.simpleName} has no InputConnection")
        val ok = ic.commitText(text, 1)
        return Res(ok, true, "commitText=$ok via ${v.javaClass.simpleName} in ${act.javaClass.simpleName} (${text.length} chars)")
    }

    private fun pressKey(code: Int, times: Int): Res {
        if (code < 0) return Res(false, true, "bad key code")
        val act = topActivity() ?: return Res(false, false, "no active activity in this process")
        val v = findEditor(act) ?: run {
            var okAll = true
            var n = 0
            for (i in 0 until times) {
                val d = act.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
                val u = act.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
                okAll = d && u && okAll
                n++
            }
            return Res(okAll, true, "key $code x$n to ${act.javaClass.simpleName} handled=$okAll; ${describe(act)}")
        }
        val ic = if (v is EditText) null else v.onCreateInputConnection(EditorInfo())
        if (v !is EditText && ic == null) {
            return Res(false, true, "view ${v.javaClass.simpleName} has no InputConnection")
        }
        var okAll = true
        for (n in 0 until times) {
            val down = KeyEvent(KeyEvent.ACTION_DOWN, code)
            val up = KeyEvent(KeyEvent.ACTION_UP, code)
            if (ic != null) {
                okAll = ic.sendKeyEvent(down) && ic.sendKeyEvent(up) && okAll
            } else {
                okAll = v.dispatchKeyEvent(down) && v.dispatchKeyEvent(up) && okAll
            }
        }
        return Res(okAll, true, "key $code x$times via ${v.javaClass.simpleName} handled=$okAll")
    }
}
