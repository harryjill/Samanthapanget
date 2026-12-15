package dev.personal.sessionhub

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * Roblox recovery (sariling disenyo). Bawat device ay may sariling "rejoin target"
 * (game link o place ID) at may shared target na fallback.
 *
 * Tatlong paraan ng recovery:
 *  1) Namatay ang clone process  -> binubuksan ulit ang Roblox diretso sa target (tinatawag ng SessionManager).
 *  2) Scheduled force rejoin     -> tuwing N minuto/oras, isinasara at binubuksan ulit ang Roblox sa target.
 *  3) Unchanged screen           -> kapag walang nagbago sa larawan sa loob ng N minuto, rejoin.
 *
 * Ang mga rejoin ay pinipila: may agwat (restart interval, 10-120 s) sa pagitan ng dalawang device.
 * HINDI pa nasusubukan sa phone. Wala pang "rejoin after network/IP change".
 */
class RobloxRecovery(private val ctx: Context, private val mgr: SessionManager) {

    companion object {
        /** Mga package na kinikilala bilang Roblox. */
        val PACKAGES = listOf("com.roblox.client", "free.noka9", "com.asahi.clienb")

        /** Game link / place ID -> Uri na naiintindihan ng Roblox. null kapag hindi maintindihan. */
        fun parseTarget(raw: String?): Uri? {
            val t = raw?.trim().orEmpty()
            if (t.isEmpty()) return null
            if (t.all { it.isDigit() }) return Uri.parse("roblox://placeId=$t")
            if (t.startsWith("roblox:", true)) return Uri.parse(t)
            if (t.startsWith("http", true)) {
                val u = Uri.parse(t)
                val host = u.host ?: return null
                if (!host.endsWith("roblox.com")) return null
                val segs = u.pathSegments ?: emptyList()
                val gi = segs.indexOf("games")
                if (gi >= 0 && gi + 1 < segs.size && segs[gi + 1].all { it.isDigit() } && segs[gi + 1].isNotEmpty()) {
                    val sb = StringBuilder("roblox://placeId=").append(segs[gi + 1])
                    u.getQueryParameter("privateServerLinkCode")?.let { sb.append("&linkCode=").append(it) }
                    return Uri.parse(sb.toString())
                }
                u.getQueryParameter("placeId")?.takeIf { it.isNotEmpty() && it.all { c -> c.isDigit() } }?.let {
                    return Uri.parse("roblox://placeId=$it")
                }
                // share link (roblox.com/share?code=...) at iba pa: ipasa ayon sa pagkakasulat
                return u
            }
            return null
        }
    }

    private val prefs = ctx.getSharedPreferences("sessionhub_roblox", Context.MODE_PRIVATE)
    private val h = Handler(Looper.getMainLooper())

    private val lastSig = IntArray(8)
    private val sameSince = LongArray(8)
    private val nextForce = LongArray(8)
    private var nextSlot = 0L
    private var started = false

    // ---------- settings ----------

    var master: Boolean
        get() = prefs.getBoolean("master", false)
        set(v) { prefs.edit().putBoolean("master", v).apply() }

    fun enabled(i: Int): Boolean = prefs.getBoolean("on_$i", false)
    fun setEnabled(i: Int, v: Boolean) { prefs.edit().putBoolean("on_$i", v).apply() }

    fun target(i: Int): String = prefs.getString("target_$i", "") ?: ""
    fun setTarget(i: Int, v: String) { prefs.edit().putString("target_$i", v.trim()).apply() }

    var sharedTarget: String
        get() = prefs.getString("shared_target", "") ?: ""
        set(v) { prefs.edit().putString("shared_target", v.trim()).apply() }

    var restartExited: Boolean
        get() = prefs.getBoolean("restart_exited", true)
        set(v) { prefs.edit().putBoolean("restart_exited", v).apply() }

    var forceRejoin: Boolean
        get() = prefs.getBoolean("force", false)
        set(v) { prefs.edit().putBoolean("force", v).apply() }

    var forceEvery: Int
        get() = prefs.getInt("force_every", 18).coerceIn(1, 999)
        set(v) { prefs.edit().putInt("force_every", v.coerceIn(1, 999)).apply() }

    var forceHours: Boolean
        get() = prefs.getBoolean("force_hours", false)
        set(v) { prefs.edit().putBoolean("force_hours", v).apply() }

    var unchangedMin: Int
        get() = prefs.getInt("unchanged_min", 10).coerceIn(1, 180)
        set(v) { prefs.edit().putInt("unchanged_min", v.coerceIn(1, 180)).apply() }

    var gapSec: Int
        get() = prefs.getInt("gap_sec", 20).coerceIn(10, 120)
        set(v) { prefs.edit().putInt("gap_sec", v.coerceIn(10, 120)).apply() }

    private fun forceMs(): Long = forceEvery * (if (forceHours) 3600_000L else 60_000L)

    /** Roblox package na bukas sa session na ito, o null. */
    fun packageOf(s: Session): String? = s.launched.firstOrNull { it in PACKAGES }

    /** Uri na gagamitin sa recovery ng device na ito (sariling target, kung wala ay shared). null = walang target. */
    fun targetUri(index: Int): Uri? = parseTarget(target(index).ifBlank { sharedTarget })

    /** Para sa SessionManager (namatay ang process): may Uri lang kapag naka-on ang recovery ng device. */
    fun linkForCrash(s: Session, pkg: String): Uri? {
        if (pkg !in PACKAGES || !master || !enabled(s.index) || !restartExited) return null
        return targetUri(s.index)
    }

    // ---------- loop ----------

    fun start() {
        if (started) return
        started = true
        h.postDelayed(tick, 10_000L)
    }

    private val tick = object : Runnable {
        override fun run() {
            try {
                check()
            } catch (t: Throwable) {
                Log.w("SessionHub", "roblox recovery tick failed: $t")
            }
            h.postDelayed(this, 10_000L)
        }
    }

    private fun check() {
        val now = SystemClock.elapsedRealtime()
        for (i in 0 until mgr.count) {
            val s = mgr.sessions[i]
            if (!master || !enabled(i) || s.state != State.RUNNING) {
                nextForce[i] = 0L
                sameSince[i] = 0L
                continue
            }
            val pkg = packageOf(s)
            if (pkg == null) {
                nextForce[i] = 0L
                sameSince[i] = 0L
                continue
            }
            // unchanged screen
            val sig = signature(s.frame)
            if (sameSince[i] == 0L || sig != lastSig[i]) {
                lastSig[i] = sig
                sameSince[i] = now
            } else if (now - sameSince[i] >= unchangedMin * 60_000L) {
                sameSince[i] = now
                queue(s, pkg, "screen unchanged for $unchangedMin min")
            }
            // scheduled force rejoin
            if (forceRejoin) {
                if (nextForce[i] == 0L) {
                    nextForce[i] = now + forceMs()
                } else if (now >= nextForce[i]) {
                    nextForce[i] = now + forceMs()
                    queue(s, pkg, "scheduled force rejoin")
                }
            } else {
                nextForce[i] = 0L
            }
        }
    }

    private fun signature(b: Bitmap?): Int {
        if (b == null || b.width < 10 || b.height < 14) return 0
        var x = 17
        try {
            for (yy in 1..12) for (xx in 1..8) {
                x = x * 31 + b.getPixel(b.width * xx / 9, b.height * yy / 13)
            }
        } catch (t: Throwable) {
        }
        return x
    }

    private fun queue(s: Session, pkg: String, why: String) {
        val now = SystemClock.elapsedRealtime()
        val at = maxOf(now, nextSlot)
        nextSlot = at + gapSec * 1000L
        Log.i("SessionHub", "roblox: session ${s.index + 1} rejoin queued ($why), in ${(at - now) / 1000}s")
        h.postDelayed({
            if (s.state == State.RUNNING && master && enabled(s.index)) {
                val link = targetUri(s.index)
                if (link == null) {
                    Log.i("SessionHub", "roblox: session ${s.index + 1} has no target, plain restart")
                }
                mgr.rejoin(s, pkg, link)
            }
        }, at - now)
    }

    // ---------- screens ----------

    fun showScreen(act: Activity) {
        val pad = Ui.dp(act, 16)
        val col = LinearLayout(act)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(pad, pad, pad, pad)
        col.setBackgroundColor(Ui.SURFACE)

        col.addView(Ui.text(act, "Roblox recovery", 20f, Ui.TEXT, true))

        val sw = Switch(act)
        sw.text = "Auto recovery"
        sw.setTextColor(Ui.TEXT)
        sw.isChecked = master
        sw.setOnCheckedChangeListener { _, on -> master = on }
        col.addView(sw, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(
            Ui.text(
                act,
                "Works for official Roblox, Noka and Air (com.roblox.client, free.noka9, com.asahi.clienb). " +
                    "Pick a target for each device and switch the device on. The device must already have Roblox open.",
                12f, Ui.MUTED
            )
        )

        for (i in 0 until mgr.count) {
            val row = LinearLayout(act)
            row.orientation = LinearLayout.VERTICAL
            row.setPadding(0, Ui.dp(act, 10), 0, 0)
            val on = Switch(act)
            on.text = "Roblox - Device ${i + 1}"
            on.setTextColor(Ui.TEXT)
            on.isChecked = enabled(i)
            on.setOnCheckedChangeListener { _, v -> setEnabled(i, v) }
            row.addView(on, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            val tv = Ui.button(act, targetLabel(target(i))) { }
            tv.setOnClickListener {
                askText(act, "Rejoin target - Device ${i + 1}", target(i)) { v ->
                    setTarget(i, v)
                    tv.text = targetLabel(v)
                }
            }
            row.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            col.addView(row)
        }

        col.addView(Ui.text(act, "Shared target (used when a device has none)", 13f, Ui.MUTED).also {
            it.setPadding(0, Ui.dp(act, 14), 0, 0)
        })
        val shared = Ui.button(act, targetLabel(sharedTarget)) { }
        shared.setOnClickListener {
            askText(act, "Shared target", sharedTarget) { v ->
                sharedTarget = v
                shared.text = targetLabel(v)
            }
        }
        col.addView(shared, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        col.addView(Ui.button(act, "Advanced options") { showAdvanced(act) }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).also { it.topMargin = Ui.dp(act, 14) })

        val sv = ScrollView(act)
        sv.addView(col)
        AlertDialog.Builder(act, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
            .setView(sv)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun targetLabel(v: String): String =
        if (v.isBlank()) "Rejoin target: not set (tap to set)" else "Target: " + (if (v.length > 46) v.take(46) + "..." else v)

    private fun askText(act: Activity, title: String, current: String, onSave: (String) -> Unit) {
        val input = EditText(act)
        input.setText(current)
        input.hint = "Game link or place ID"
        input.setTextColor(Ui.TEXT)
        input.setHintTextColor(Ui.MUTED)
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        input.setSelection(input.text.length)
        AlertDialog.Builder(act, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
            .setTitle(title)
            .setMessage("Paste a Roblox game link or a place ID. A private server link also works.")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val v = input.text.toString().trim()
                if (v.isNotEmpty() && parseTarget(v) == null) {
                    Toast.makeText(act, "Not a Roblox link or place ID. Saved anyway but it will not be used.", Toast.LENGTH_LONG).show()
                }
                onSave(v)
            }
            .setNeutralButton("Paste") { _, _ ->
                val cm = act.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val txt = cm.primaryClip?.getItemAt(0)?.coerceToText(act)?.toString()?.trim().orEmpty()
                onSave(txt)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showAdvanced(act: Activity) {
        val pad = Ui.dp(act, 16)
        val col = LinearLayout(act)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(pad, pad, pad, pad)
        col.setBackgroundColor(Ui.SURFACE)
        col.addView(Ui.text(act, "Advanced recovery", 20f, Ui.TEXT, true))

        fun sw(label: String, v: Boolean, set: (Boolean) -> Unit): Switch {
            val s = Switch(act)
            s.text = label
            s.setTextColor(Ui.TEXT)
            s.isChecked = v
            s.setOnCheckedChangeListener { _, on -> set(on) }
            col.addView(s, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            return s
        }

        fun num(label: String, v: Int): EditText {
            col.addView(Ui.text(act, label, 13f, Ui.MUTED).also { it.setPadding(0, Ui.dp(act, 12), 0, 0) })
            val e = EditText(act)
            e.setText(v.toString())
            e.setTextColor(Ui.TEXT)
            e.inputType = InputType.TYPE_CLASS_NUMBER
            col.addView(e, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            return e
        }

        sw("Restart exited games (open Roblox again if its process dies)", restartExited) { restartExited = it }
        sw("Scheduled force rejoin", forceRejoin) { forceRejoin = it }
        val every = num("Rejoin every", forceEvery)
        var hours = forceHours
        val unit = Ui.button(act, if (hours) "Unit: Hours" else "Unit: Minutes") { }
        unit.setOnClickListener {
            hours = !hours
            unit.text = if (hours) "Unit: Hours" else "Unit: Minutes"
        }
        col.addView(unit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(Ui.text(act, "Tip: about 18 minutes is a good start. Rejoining closes Roblox and opens it again on the target.", 12f, Ui.MUTED))
        val wait = num("Unchanged screen wait (minutes, 1-180)", unchangedMin)
        val gap = num("Restart interval between devices (seconds, 10-120)", gapSec)

        val sv = ScrollView(act)
        sv.addView(col)
        AlertDialog.Builder(act, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
            .setView(sv)
            .setPositiveButton("Save") { _, _ ->
                every.text.toString().toIntOrNull()?.let { forceEvery = it }
                forceHours = hours
                wait.text.toString().toIntOrNull()?.let { unchangedMin = it }
                gap.text.toString().toIntOrNull()?.let { gapSec = it }
                java.util.Arrays.fill(nextForce, 0L)
                Toast.makeText(act, "Saved", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
