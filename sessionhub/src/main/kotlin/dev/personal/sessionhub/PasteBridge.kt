package dev.personal.sessionhub

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import top.niunaijun.blackbox.app.BActivityThread

/**
 * Paste papasok SA LOOB ng device (hindi sa keyboard).
 *
 * Ang mga clone ay tumatakbo sa mga ":pN" process ng sarili nating app, kaya ang code natin ay nasa
 * loob din ng process ng laro. Ang host ay nagpapadala ng broadcast (userId + teksto); ang receiver sa
 * clone process ng device na iyon ang naghahanap ng text field na naka-focus sa app at nagpapasok ng teksto
 * (EditText: diretso; iba pang editor: sa pamamagitan ng InputConnection ng view).
 *
 * HINDI pa nasusubukan sa phone. Tingnan ang log "paste:" sa Diagnostics.
 */
object PasteBridge {
    const val ACTION = "dev.personal.sessionhub.PASTE"
    private var registered = false

    /** Host (main process): ipadala ang teksto sa device na may ganitong userId. */
    fun send(ctx: Context, userId: Int, text: String) {
        val i = Intent(ACTION)
        i.setPackage(ctx.packageName)
        i.putExtra("userId", userId)
        i.putExtra("text", if (text.length > 20000) text.substring(0, 20000) else text)
        ctx.sendBroadcast(i)
        Log.i("SessionHub", "paste: sent ${text.length} chars to device ${userId + 1}")
    }

    /** Clone process (:pN): tawagin sa SessionHubApp.onCreate. Sa ibang process ay walang ginagawa. */
    fun registerInClone(app: Application) {
        if (registered) return
        val proc = try {
            Application.getProcessName() ?: ""
        } catch (t: Throwable) {
            ""
        }
        if (!Regex(":p\\d+$").containsMatchIn(proc)) return
        registered = true
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val want = i.getIntExtra("userId", -1)
                val me = try {
                    BActivityThread.getUserId()
                } catch (t: Throwable) {
                    -2
                }
                if (want != me) return
                val text = i.getStringExtra("text") ?: return
                val result = try {
                    paste(text)
                } catch (t: Throwable) {
                    "error: $t"
                }
                Log.i("SessionHub", "paste: user $me process=$proc -> $result")
            }
        }
        try {
            app.registerReceiver(r, IntentFilter(ACTION), Context.RECEIVER_NOT_EXPORTED)
            Log.i("SessionHub", "paste: receiver ready in $proc")
        } catch (t: Throwable) {
            Log.w("SessionHub", "paste: register failed in $proc: $t")
        }
    }

    // ---------- loob ng clone process ----------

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
        // huling paraan: hanapin sa view tree ang editor na may focus
        val root = act.window?.decorView ?: return null
        return scan(root)
    }

    private fun scan(v: View): View? {
        if (v.isFocused && v.onCheckIsTextEditor()) return v
        if (v is ViewGroup) {
            for (k in 0 until v.childCount) {
                scan(v.getChildAt(k))?.let { return it }
            }
        }
        return null
    }

    private fun paste(text: String): String {
        val act = topActivity() ?: return "no active activity in this process"
        val v = findEditor(act) ?: return "no focused text field in ${act.javaClass.simpleName}"
        if (v is EditText) {
            val ed = v.text
            val a = v.selectionStart.coerceAtLeast(0)
            val b = v.selectionEnd.coerceAtLeast(0)
            ed.replace(minOf(a, b), maxOf(a, b), text)
            return "ok EditText in ${act.javaClass.simpleName}"
        }
        val ic = v.onCreateInputConnection(EditorInfo())
            ?: return "view ${v.javaClass.simpleName} has no InputConnection"
        val ok = ic.commitText(text, 1)
        return "commitText=$ok via ${v.javaClass.simpleName} in ${act.javaClass.simpleName}"
    }
}
