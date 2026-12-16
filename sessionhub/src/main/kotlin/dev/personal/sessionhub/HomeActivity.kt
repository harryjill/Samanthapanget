package dev.personal.sessionhub

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView

/** The home screen of one session. It runs on that session's own virtual display. */
class HomeActivity : Activity() {

    private var session: Session? = null
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        session = SessionHubApp.manager.sessions.getOrNull(intent.getIntExtra("index", 0))
        val dm = resources.displayMetrics
        val cf = resources.configuration
        Log.i("SessionHub", "display probe: device ${(session?.index ?: 0) + 1} ${dm.widthPixels}x${dm.heightPixels} px, dpi ${dm.densityDpi}, ${cf.screenWidthDp}x${cf.screenHeightDp} dp")
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Ui.BG)
        val p = Ui.dp(this, 12)
        root.setPadding(p, p, p, p)
        root.addView(Ui.text(this, "Device ${(session?.index ?: 0) + 1}", 18f, Ui.TEXT, true))
        root.addView(Ui.text(this, "Own screen and apps. Internet comes from this phone.", 11f, Ui.MUTED))
        list = LinearLayout(this)
        list.orientation = LinearLayout.VERTICAL
        val sv = ScrollView(this)
        sv.addView(list)
        root.addView(sv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun row(label: String, onClick: () -> Unit, onLong: (() -> Unit)? = null) {
        val t = Ui.text(this, label, 13f, Ui.TEXT)
        t.background = Ui.round(this, Ui.SURFACE, 10)
        val pad = Ui.dp(this, 10)
        t.setPadding(pad, pad, pad, pad)
        t.setOnClickListener { onClick() }
        if (onLong != null) {
            t.setOnLongClickListener {
                onLong()
                true
            }
        }
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = Ui.dp(this, 6)
        list.addView(t, lp)
    }

    private fun refresh() {
        val s = session ?: return
        Thread {
            val apps = SessionHubApp.manager.installedIn(s)
            runOnUiThread {
                list.removeAllViews()
                row("Refresh", { refresh() })
                if (apps.isEmpty()) {
                    list.addView(
                        Ui.text(
                            this,
                            "No apps yet. In SessionHub open the 3-dot menu > Apps / home screen > Install APK file (a browser first, then your game). Long-press an app to delete it.",
                            12f, Ui.MUTED
                        )
                    )
                }
                for (a in apps) {
                    row("${a.first}\n${a.second}", { SessionHubApp.manager.launchApp(s, a.second) }, {
                        android.app.AlertDialog.Builder(this, android.app.AlertDialog.THEME_DEVICE_DEFAULT_DARK)
                            .setTitle("Delete ${a.first}?")
                            .setMessage("Aalisin sa device na ito lang, pati ang data nito.")
                            .setPositiveButton("Delete") { _, _ ->
                                SessionHubApp.manager.uninstallApp(s, a.second) { refresh() }
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    })
                }
            }
        }.start()
    }
}
