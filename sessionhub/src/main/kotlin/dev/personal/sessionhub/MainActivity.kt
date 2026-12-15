package dev.personal.sessionhub

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import kotlin.math.hypot

private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
private const val REQ_APK = 77
private const val DARK = AlertDialog.THEME_DEVICE_DEFAULT_DARK

class MainActivity : Activity() {

    private lateinit var mgr: SessionManager
    private lateinit var content: FrameLayout
    private lateinit var overlay: FrameLayout
    private val ui = Handler(Looper.getMainLooper())
    private val navButtons = ArrayList<TextView>()
    private val tiles = ArrayList<Tile>()
    private val hostApps = ArrayList<Pair<String, String>>()
    private var statusLine: TextView? = null
    private var connectStatus: TextView? = null
    private var syncBanner: TextView? = null
    private var connBar: TextView? = null
    private var fullIndex = -1
    private var fullToggle: Button? = null
    private var fullImage: ImageView? = null
    private var fullZoomText: TextView? = null
    private var zScale = 1f
    private var zTx = 0f
    private var zTy = 0f
    private var pendingInstall = -1
    private var boxPct = 60
    private var liveOn = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mgr = SessionHubApp.manager
        window.statusBarColor = Ui.BG
        window.navigationBarColor = Ui.BG
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        val ui0 = getSharedPreferences("sessionhub_ui", Context.MODE_PRIVATE)
        boxPct = ui0.getInt("box_pct", 60)
        liveOn = ui0.getBoolean("live_type", true)
        loadHostApps()

        val stack = FrameLayout(this)
        stack.setBackgroundColor(Ui.BG)
        val column = LinearLayout(this)
        column.orientation = LinearLayout.VERTICAL
        content = FrameLayout(this)
        column.addView(content, LinearLayout.LayoutParams(MATCH, 0, 1f))
        val cb = Ui.text(this, "", 13f, Ui.MUTED, true)
        cb.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8))
        cb.setBackgroundColor(Ui.SURFACE2)
        cb.setOnClickListener { show(0) }
        connBar = cb
        column.addView(cb, LinearLayout.LayoutParams(MATCH, WRAP))
        column.addView(buildNav(), LinearLayout.LayoutParams(MATCH, WRAP))
        overlay = FrameLayout(this)
        overlay.setBackgroundColor(Color.BLACK)
        overlay.visibility = View.GONE
        overlay.isClickable = true
        stack.addView(column, FrameLayout.LayoutParams(MATCH, MATCH))
        stack.addView(overlay, FrameLayout.LayoutParams(MATCH, MATCH))
        setContentView(stack)
        show(0)
    }

    override fun onResume() {
        super.onResume()
        applyAwake()
        mgr.onChange = { refreshAll() }
        ui.post(tick)
        AdbHub.refresh(this)
        updateConnBar()
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(tick)
        mgr.onChange = null
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (fullIndex >= 0) {
            val i = fullIndex
            ui.post { openFull(i) }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (fullIndex >= 0) closeFull() else super.onBackPressed()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_APK && resultCode == RESULT_OK) {
            val uri = data?.data
            val s = mgr.sessions.getOrNull(pendingInstall)
            if (uri != null && s != null) {
                toast("Installing into device ${s.index + 1}...")
                mgr.installApk(s, uri) { toast(it) }
            }
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            val st = mgr.sample()
            val cpu = "%.1f".format(st.cpu)
            val ups = "%.1f".format(st.ups)
            statusLine?.text =
                "${mgr.count} sessions, ${mgr.running()} running - ${st.cores} CPU cores, CPU $cpu% - $ups updates/s"
            connectStatus?.text = "Status: ${AdbHub.state.name.lowercase()} - ${AdbHub.message}"
            syncBanner?.text = syncText()
            updateConnBar()
            refreshAll()
            ui.postDelayed(this, 1000)
        }
    }

    private fun updateConnBar() {
        val b = connBar ?: return
        when (AdbHub.state) {
            AdbState.CONNECTED -> {
                b.text = "\u25CF Connected - controls ready"
                b.setTextColor(Ui.OK)
            }
            AdbState.CONNECTING, AdbState.PAIRING -> {
                b.text = "\u25CF ${AdbHub.state.name.lowercase().replaceFirstChar { it.uppercase() }}... ${AdbHub.message}"
                b.setTextColor(Ui.ACCENT)
            }
            else -> {
                b.text = "\u25CF Not connected - tap to open Connect controls"
                b.setTextColor(Ui.BAD)
            }
        }
    }

    private fun refreshAll() {
        for (t in tiles) t.refresh()
        val i = fullIndex
        if (i >= 0) {
            fullToggle?.text = if (mgr.sessions[i].state == State.STOPPED) "Start" else "Stop"
            val img = fullImage
            val fr = mgr.sessions[i].frame
            if (img != null && img.tag !== fr) {
                img.tag = fr
                img.setImageBitmap(fr)
                applyZoom()
            }
        }
    }

    private fun applyAwake() {
        if (mgr.keepAwake) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    private fun loadHostApps() {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val found = packageManager.queryIntentActivities(intent, 0)
            .map { it.loadLabel(packageManager).toString() to it.activityInfo.packageName }
            .filter { it.second != packageName }
            .distinctBy { it.second }
            .sortedBy { it.first.lowercase() }
        hostApps.addAll(found)
    }

    // ---------- navigation ----------

    private fun buildNav(): LinearLayout {
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.setBackgroundColor(Ui.SURFACE)
        val names = listOf("Dashboard", "Sessions", "About")
        navButtons.clear()
        names.forEachIndexed { i, n ->
            val t = Ui.text(this, n, 14f, Ui.MUTED, true)
            t.gravity = Gravity.CENTER
            t.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 14))
            t.setOnClickListener { show(i) }
            navButtons.add(t)
            bar.addView(t, LinearLayout.LayoutParams(0, WRAP, 1f))
        }
        return bar
    }

    private fun show(p: Int) {
        for (s in mgr.sessions) s.tileView = null
        tiles.clear()
        statusLine = null
        connectStatus = null
        syncBanner = null
        content.removeAllViews()
        val v: View = when (p) {
            0 -> dashboardView()
            1 -> sessionsView()
            else -> aboutView()
        }
        content.addView(v, FrameLayout.LayoutParams(MATCH, MATCH))
        navButtons.forEachIndexed { i, t -> t.setTextColor(if (i == p) Ui.ACCENT else Ui.MUTED) }
    }

    private fun pageColumn(): LinearLayout {
        val c = LinearLayout(this)
        c.orientation = LinearLayout.VERTICAL
        val pad = Ui.dp(this, 16)
        c.setPadding(pad, pad, pad, pad)
        return c
    }

    private fun cardParams(): LinearLayout.LayoutParams {
        val lp = LinearLayout.LayoutParams(MATCH, WRAP)
        lp.topMargin = Ui.dp(this, 12)
        return lp
    }

    private fun rowParams(weight: Float = 0f): LinearLayout.LayoutParams {
        val lp = LinearLayout.LayoutParams(if (weight > 0f) 0 else WRAP, WRAP, weight)
        lp.leftMargin = Ui.dp(this, 4)
        lp.rightMargin = Ui.dp(this, 4)
        return lp
    }

    private fun buttonRow(vararg buttons: Button): LinearLayout {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        for (b in buttons) row.addView(b, rowParams(1f))
        return row
    }

    // ---------- dashboard ----------

    private fun targetLabel(): String {
        val t = mgr.target ?: return "Auto-open app: none"
        val name = hostApps.firstOrNull { it.second == t }?.first ?: t
        return "Auto-open app: $name"
    }

    private fun pickHostApp(title: String, onPick: (String) -> Unit) {
        val labels = hostApps.map { "${it.first}  (${it.second})" }.toTypedArray()
        AlertDialog.Builder(this, DARK)
            .setTitle(title)
            .setItems(labels) { _, which -> onPick(hostApps[which].second) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun askNotifications() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 5)
        }
    }

    private fun openDeveloperOptions() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        } catch (t: Throwable) {
            toast("Open Settings > Developer options > Wireless debugging yourself.")
        }
    }

    private fun enterCodeDialog() {
        val input = EditText(this)
        input.inputType = InputType.TYPE_CLASS_NUMBER
        input.hint = "6-digit code"
        AlertDialog.Builder(this, DARK)
            .setTitle("Pairing code")
            .setView(input)
            .setPositiveButton("Pair") { _, _ ->
                val code = input.text.toString()
                val app = applicationContext
                Thread { AdbHub.pairWithCode(app, code) }.start()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun allowBackground() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                toast("Already allowed")
                return
            }
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(android.net.Uri.parse("package:$packageName"))
            )
        } catch (t: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (t2: Throwable) {
                toast("Settings > Apps > SessionHub > Battery > No restrictions")
            }
        }
    }

    private fun connectPortDialog() {
        val input = EditText(this)
        input.inputType = InputType.TYPE_CLASS_NUMBER
        input.hint = "Port (5 digits, from Wireless debugging)"
        AlertDialog.Builder(this, DARK)
            .setTitle("Connect with port")
            .setView(input)
            .setPositiveButton("Connect") { _, _ ->
                val port = input.text.toString().trim().toIntOrNull()
                if (port == null || port < 1024 || port > 65535) {
                    toast("Type the port number, e.g. 38457")
                } else {
                    AdbHub.connect(applicationContext, port)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun dashboardView(): View {
        val col = pageColumn()
        col.addView(Ui.text(this, "Samantha vargas", 24f, Ui.TEXT, true))
        col.addView(Ui.text(this, "Sessions that act like small phones: own screen, own home screen, own apps.", 13f, Ui.MUTED))

        val c1 = Ui.card(this)
        c1.addView(Ui.text(this, "Connect controls", 16f, Ui.TEXT, true))
        val cs = Ui.text(this, "", 13f, Ui.MUTED)
        connectStatus = cs
        c1.addView(cs)
        c1.addView(
            Ui.text(
                this,
                "1) Developer options > Wireless debugging ON (needs Wi-Fi).\n" +
                    "2) Tap Start pairing.\n" +
                    "3) In Wireless debugging tap 'Pair device with pairing code'.\n" +
                    "4) Type the 6-digit code in the notification (or tap Enter code).\n" +
                    "5) Tap Connect. If it says not found, tap Connect with port and type the port from Wireless debugging (IP address & Port).",
                12f, Ui.MUTED
            )
        )
        c1.addView(buttonRow(
            Ui.button(this, "Developer options") { openDeveloperOptions() },
            Ui.button(this, "Start pairing", true) {
                askNotifications()
                AdbHub.startPairing(this)
            }
        ))
        c1.addView(buttonRow(
            Ui.button(this, "Enter code") { enterCodeDialog() },
            Ui.button(this, "Connect") { AdbHub.connect(this) },
            Ui.button(this, "Disconnect") { AdbHub.disconnect() }
        ))
        c1.addView(buttonRow(
            Ui.button(this, "Connect with port") { connectPortDialog() },
            Ui.button(this, "Connect as root") { AdbHub.connectRoot(this) },
            Ui.button(this, "Allow background") { allowBackground() }
        ))
        col.addView(c1, cardParams())

        val c3 = Ui.card(this)
        c3.addView(Ui.text(this, "Number of sessions (1-8)", 16f, Ui.TEXT, true))
        val countText = Ui.text(this, "${mgr.count}", 20f, Ui.TEXT, true)
        countText.gravity = Gravity.CENTER
        val row3 = LinearLayout(this)
        row3.orientation = LinearLayout.HORIZONTAL
        row3.gravity = Gravity.CENTER_VERTICAL
        row3.addView(Ui.button(this, "-") {
            mgr.setCount(mgr.count - 1)
            countText.text = "${mgr.count}"
        }, rowParams())
        row3.addView(countText, rowParams(1f))
        row3.addView(Ui.button(this, "+") {
            mgr.setCount(mgr.count + 1)
            countText.text = "${mgr.count}"
        }, rowParams())
        c3.addView(row3, LinearLayout.LayoutParams(MATCH, WRAP))
        col.addView(c3, cardParams())

        val c4 = Ui.card(this)
        c4.addView(Ui.text(this, "Quality for all sessions", 16f, Ui.TEXT, true))
        c4.addView(Ui.text(this, "Lower quality = less lag with many sessions. Running sessions restart.", 13f, Ui.MUTED))
        val row4 = LinearLayout(this)
        row4.orientation = LinearLayout.HORIZONTAL
        for (p in Presets.ALL) {
            row4.addView(Ui.button(this, p.label) {
                mgr.setAllPresets(p)
                toast("Quality: ${p.label} ${p.w}x${p.h}")
            }, rowParams(1f))
        }
        c4.addView(row4, LinearLayout.LayoutParams(MATCH, WRAP))
        col.addView(c4, cardParams())

        val c5 = Ui.card(this)
        c5.addView(Ui.text(this, "Settings", 16f, Ui.TEXT, true))
        val sw = Switch(this)
        sw.text = "Keep screen on"
        sw.setTextColor(Ui.TEXT)
        sw.isChecked = mgr.keepAwake
        sw.setOnCheckedChangeListener { _, on ->
            mgr.keepAwake = on
            applyAwake()
        }
        c5.addView(sw, LinearLayout.LayoutParams(MATCH, WRAP))
        c5.addView(Ui.text(this, "Preview rate (frames per second per tile)", 13f, Ui.MUTED))
        val row5 = LinearLayout(this)
        row5.orientation = LinearLayout.HORIZONTAL
        for (f in listOf(2, 4, 8)) {
            row5.addView(Ui.button(this, "$f fps") {
                mgr.fps = f
                toast("Preview rate: $f fps")
            }, rowParams(1f))
        }
        c5.addView(row5, LinearLayout.LayoutParams(MATCH, WRAP))

        c5.addView(Ui.text(this, "Big view rate (smoothness, uses more CPU)", 13f, Ui.MUTED))
        val rowFull = LinearLayout(this)
        rowFull.orientation = LinearLayout.HORIZONTAL
        for (f in listOf(10, 15, 30)) {
            rowFull.addView(Ui.button(this, "$f fps") {
                mgr.fullFps = f
                toast("Big view rate: $f fps")
            }, rowParams(1f))
        }
        c5.addView(rowFull, LinearLayout.LayoutParams(MATCH, WRAP))

        c5.addView(Ui.text(this, "Memory guard: do not open an app when free RAM is below", 13f, Ui.MUTED))
        val rowMem = LinearLayout(this)
        rowMem.orientation = LinearLayout.HORIZONTAL
        for (m in listOf(0, 600, 1000, 1500)) {
            rowMem.addView(Ui.button(this, if (m == 0) "Off" else "$m MB") {
                mgr.minFreeMb = m
                toast(if (m == 0) "Memory guard off" else "Memory guard: $m MB")
            }, rowParams(1f))
        }
        c5.addView(rowMem, LinearLayout.LayoutParams(MATCH, WRAP))

        val swRec = Switch(this)
        swRec.text = "Auto recovery (reopen the app if its process is killed)"
        swRec.setTextColor(Ui.TEXT)
        swRec.isChecked = mgr.autoRecover
        swRec.setOnCheckedChangeListener { _, on -> mgr.autoRecover = on }
        c5.addView(swRec, LinearLayout.LayoutParams(MATCH, WRAP))
        col.addView(c5, cardParams())

        col.addView(buttonRow(
            Ui.button(this, "Start all", true) { mgr.startAll() },
            Ui.button(this, "Stop all") { mgr.stopAll() }
        ), cardParams())

        val st = Ui.text(this, "", 12f, Ui.MUTED)
        statusLine = st
        col.addView(st, cardParams())

        val sv = ScrollView(this)
        sv.addView(col)
        return sv
    }

    // ---------- sessions ----------

    private fun statusOf(s: Session): String {
        val e = s.error
        if (e != null) return "Error: $e"
        return when (s.state) {
            State.STOPPED -> "Stopped"
            State.STARTING -> "Starting..."
            State.RUNNING ->
                if (s.framesSeen > 0) "Live"
                else if (SystemClock.elapsedRealtime() - s.startedAt > 8000) "Running - no picture yet (see Diagnostics)"
                else "Waiting for picture..."
        }
    }

    private fun statusColor(s: Session): Int {
        if (s.error != null) return Ui.BAD
        if (s.state == State.RUNNING && s.framesSeen > 0) return Ui.OK
        return Ui.MUTED
    }

    private fun syncText(): String = when {
        AdbHub.state != AdbState.CONNECTED -> "Touch not connected - tap to open Connect controls"
        mgr.touchSync -> "Touch sync on - tap to turn off"
        else -> "Touch sync off - tap to turn on"
    }

    private fun sessionsView(): View {
        val col = pageColumn()
        val header = LinearLayout(this)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        header.addView(Ui.text(this, "Sessions", 22f, Ui.TEXT, true), LinearLayout.LayoutParams(0, WRAP, 1f))
        header.addView(Ui.button(this, "Start all", true) { mgr.startAll() }, rowParams())
        header.addView(Ui.button(this, "Stop all") { mgr.stopAll() }, rowParams())
        col.addView(header, LinearLayout.LayoutParams(MATCH, WRAP))

        val st = Ui.text(this, "", 12f, Ui.MUTED)
        statusLine = st
        col.addView(st, LinearLayout.LayoutParams(MATCH, WRAP))

        val banner = Ui.text(this, syncText(), 12f, Ui.TEXT)
        banner.background = Ui.round(this, Ui.SURFACE, 10)
        val bp = Ui.dp(this, 10)
        banner.setPadding(bp, bp, bp, bp)
        banner.setOnClickListener {
            if (AdbHub.state != AdbState.CONNECTED) {
                show(0)
            } else {
                mgr.touchSync = !mgr.touchSync
                syncBanner?.text = syncText()
            }
        }
        syncBanner = banner
        col.addView(banner, cardParams())

        val inner = (resources.displayMetrics.widthPixels - Ui.dp(this, 32)) / 2 - Ui.dp(this, 24)
        val grid = LinearLayout(this)
        grid.orientation = LinearLayout.VERTICAL
        var i = 0
        while (i < mgr.count) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            for (k in 0..1) {
                val idx = i + k
                val lp = LinearLayout.LayoutParams(0, WRAP, 1f)
                val m = Ui.dp(this, 4)
                lp.setMargins(m, m, m, m)
                if (idx < mgr.count) {
                    val t = Tile(mgr.sessions[idx], inner)
                    tiles.add(t)
                    mgr.sessions[idx].tileView = t.image
                    row.addView(t.root, lp)
                } else {
                    row.addView(View(this), lp)
                }
            }
            grid.addView(row, LinearLayout.LayoutParams(MATCH, WRAP))
            i += 2
        }
        val sv = ScrollView(this)
        sv.addView(grid)
        col.addView(sv, LinearLayout.LayoutParams(MATCH, 0, 1f))
        return col
    }

    inner class Tile(val s: Session, imageWidth: Int) {
        val image = ImageView(this@MainActivity)
        val root = LinearLayout(this@MainActivity)
        private val title = Ui.text(this@MainActivity, "", 13f, Ui.TEXT, true)
        private val status = Ui.text(this@MainActivity, "", 12f, Ui.MUTED)
        private var shown: Bitmap? = null

        init {
            val ctx = this@MainActivity
            root.orientation = LinearLayout.VERTICAL
            root.background = Ui.round(ctx, Ui.SURFACE, 12)
            val pad = Ui.dp(ctx, 8)
            root.setPadding(pad, pad, pad, pad)

            // header: name on the left, menu on the right
            val head = LinearLayout(ctx)
            head.orientation = LinearLayout.HORIZONTAL
            head.gravity = Gravity.CENTER_VERTICAL
            head.addView(title, LinearLayout.LayoutParams(0, WRAP, 1f))
            val more = Ui.text(ctx, "\u22EE", 22f, Ui.TEXT, true)
            more.setPadding(Ui.dp(ctx, 12), Ui.dp(ctx, 2), Ui.dp(ctx, 4), Ui.dp(ctx, 2))
            more.setOnClickListener { showMenu(more, s) }
            head.addView(more, LinearLayout.LayoutParams(WRAP, WRAP))
            root.addView(head, LinearLayout.LayoutParams(MATCH, WRAP))

            // screen: same shape as the session's virtual display
            val p = mgr.preset(s.index)
            val h = (imageWidth * p.h.toFloat() / p.w).toInt().coerceAtMost(Ui.dp(ctx, 380))
            image.scaleType = ImageView.ScaleType.FIT_CENTER
            image.setBackgroundColor(Color.BLACK)
            val ilp = LinearLayout.LayoutParams(MATCH, h)
            ilp.topMargin = Ui.dp(ctx, 4)
            root.addView(image, ilp)

            // status under the screen (tap it to copy the error)
            status.maxLines = 8
            status.ellipsize = android.text.TextUtils.TruncateAt.END
            status.setOnClickListener {
                val e = s.error
                if (e != null) {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("SessionHub error", e))
                    toast("Error copied")
                }
            }
            val slp = LinearLayout.LayoutParams(MATCH, WRAP)
            slp.topMargin = Ui.dp(ctx, 4)
            root.addView(status, slp)

            root.setOnClickListener { openFull(s.index) }
            refresh()
        }

        fun refresh() {
            val f = s.frame
            if (f !== shown) {
                shown = f
                image.setImageBitmap(f)
            }
            title.text = "Device ${s.index + 1} - ${mgr.preset(s.index).label}"
            status.text = statusOf(s)
            status.setTextColor(statusColor(s))
        }
    }

    private fun showMenu(anchor: View, s: Session) {
        val pm = PopupMenu(this, anchor)
        val m = pm.menu
        m.add(0, 1, 0, "Open full screen")
        m.add(0, 2, 0, "Apps / home screen")
        m.add(0, 3, 0, if (s.state == State.STOPPED) "Start" else "Stop")
        m.add(0, 4, 0, "Restart")
        m.add(0, 6, 0, "Show device home")
        val q = m.addSubMenu("Quality (${mgr.preset(s.index).label})")
        Presets.ALL.forEachIndexed { i, p -> q.add(0, 10 + i, 0, "${p.label} ${p.w}x${p.h}") }
        m.add(0, 5, 0, "Diagnostics")
        pm.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> openFull(s.index)
                2 -> showHome(s)
                3 -> if (s.state == State.STOPPED) mgr.start(s) else mgr.stop(s)
                4 -> mgr.restart(s)
                5 -> showDiagnostics()
                6 -> mgr.launchHome(s)
                10, 11, 12 -> mgr.setPreset(s, Presets.ALL[item.itemId - 10])
            }
            true
        }
        pm.show()
    }

    // ---------- apps inside a device ----------

    private fun showHome(s: Session) {
        val apps = mgr.installedIn(s)
        val labels = ArrayList<String>()
        labels.add("+ Install APK file...")
        labels.add("+ Add an app from this phone...")
        for (a in apps) labels.add("${a.first}\n${a.second}")
        AlertDialog.Builder(this, DARK)
            .setTitle("Device ${s.index + 1} - apps")
            .setItems(labels.toTypedArray()) { _, which ->
                when (which) {
                    0 -> {
                        pendingInstall = s.index
                        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
                        i.addCategory(Intent.CATEGORY_OPENABLE)
                        i.type = "*/*"
                        startActivityForResult(i, REQ_APK)
                    }
                    1 -> pickHostApp("Add to device ${s.index + 1}") { pkg ->
                        toast("Adding...")
                        mgr.cloneApp(s, pkg) { toast(it) }
                    }
                    else -> {
                        val a = apps[which - 2]
                        AlertDialog.Builder(this, DARK)
                            .setTitle(a.first)
                            .setMessage(a.second)
                            .setPositiveButton("Open") { _, _ -> mgr.launchApp(s, a.second) }
                            .setNegativeButton("Delete") { _, _ ->
                                AlertDialog.Builder(this, DARK)
                                    .setTitle("Delete ${a.first}?")
                                    .setMessage("Aalisin sa Device ${s.index + 1} lang, pati ang data nito sa loob. Hindi apektado ang app sa host phone.")
                                    .setPositiveButton("Delete") { _, _ ->
                                        mgr.uninstallApp(s, a.second) { toast(it) }
                                    }
                                    .setNegativeButton("Cancel", null)
                                    .show()
                            }
                            .setNeutralButton("Cancel", null)
                            .show()
                    }
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showDiagnostics() {
        Thread {
            val out = mgr.readLog()
            runOnUiThread {
                AlertDialog.Builder(this, DARK)
                    .setTitle("Engine log")
                    .setMessage(out)
                    .setPositiveButton("Copy") { _, _ ->
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("SessionHub log", out))
                        toast("Copied")
                    }
                    .setNegativeButton("Close", null)
                    .show()
            }
        }.start()
    }

    // ---------- full screen + touch ----------

    private fun volume(up: Boolean) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.adjustStreamVolume(
            AudioManager.STREAM_MUSIC,
            if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
            AudioManager.FLAG_SHOW_UI
        )
    }

    private fun targetsFor(master: Session): List<Session> {
        val out = LinkedHashSet<Session>()
        out.add(master)
        if (mgr.touchSync) {
            for (t in mgr.sessions.take(mgr.count)) {
                if (t.state == State.RUNNING && t.displayId >= 0) out.add(t)
            }
        }
        return out.toList()
    }

    private fun toFraction(v: View, f: Bitmap, x: Float, y: Float): Pair<Float, Float>? {
        val scale = minOf(v.width.toFloat() / f.width, v.height.toFloat() / f.height)
        if (scale <= 0f) return null
        val ox = (v.width - f.width * scale) / 2f
        val oy = (v.height - f.height * scale) / 2f
        val px = (x - ox) / scale
        val py = (y - oy) / scale
        if (px < 0f || py < 0f || px > f.width || py > f.height) return null
        return Pair(px / f.width, py / f.height)
    }

    private fun dispatchTouch(master: Session, a: Pair<Float, Float>, b: Pair<Float, Float>, durMs: Long) {
        if (AdbHub.state != AdbState.CONNECTED) {
            toast("Touch not connected. Dashboard > Connect controls.")
            return
        }
        val mf = master.frame ?: return
        val moved = hypot((b.first - a.first) * mf.width, (b.second - a.second) * mf.height)
        val isTap = moved < 24f && durMs < 500
        val ms = durMs.coerceIn(100L, 2000L)
        for (t in targetsFor(master)) {
            val f = t.frame ?: continue
            val x1 = (a.first * f.width).toInt()
            val y1 = (a.second * f.height).toInt()
            val x2 = (b.first * f.width).toInt()
            val y2 = (b.second * f.height).toInt()
            if (isTap) AdbHub.tap(t.displayId, x1, y1)
            else AdbHub.swipe(t.displayId, x1, y1, x2, y2, ms)
        }
    }

    private fun attachTouch(image: ImageView, s: Session) {
        var downX = 0f
        var downY = 0f
        var downT = 0L
        image.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    downT = ev.eventTime
                }
                MotionEvent.ACTION_UP -> {
                    val f = s.frame
                    if (f != null) {
                        val a = toFraction(v, f, downX, downY)
                        val b = toFraction(v, f, ev.x, ev.y)
                        if (a != null && b != null) dispatchTouch(s, a, b, ev.eventTime - downT)
                    }
                }
            }
            true
        }
    }

    // ---------- zoom (full view lang; isang daliri = tap/swipe, dalawang daliri = zoom at galaw) ----------

    private fun zoomMatrix(v: View, f: Bitmap): Matrix {
        val base = minOf(v.width.toFloat() / f.width, v.height.toFloat() / f.height)
        val ox = (v.width - f.width * base) / 2f
        val oy = (v.height - f.height * base) / 2f
        val m = Matrix()
        m.setScale(base, base)
        m.postTranslate(ox, oy)
        m.postScale(zScale, zScale, v.width / 2f, v.height / 2f)
        m.postTranslate(zTx, zTy)
        return m
    }

    private fun applyZoom() {
        val v = fullImage ?: return
        val f = mgr.sessions.getOrNull(fullIndex)?.frame ?: return
        if (v.width <= 0 || v.height <= 0 || f.width <= 0 || f.height <= 0) return
        zScale = zScale.coerceIn(1f, 5f)
        val base = minOf(v.width.toFloat() / f.width, v.height.toFloat() / f.height)
        val w = f.width * base * zScale
        val h = f.height * base * zScale
        val maxX = maxOf(0f, (w - v.width) / 2f)
        val maxY = maxOf(0f, (h - v.height) / 2f)
        zTx = zTx.coerceIn(-maxX, maxX)
        zTy = zTy.coerceIn(-maxY, maxY)
        v.imageMatrix = zoomMatrix(v, f)
        v.invalidate()
        fullZoomText?.text = "Device ${fullIndex + 1} - ${mgr.preset(fullIndex).label} - ${"%.1f".format(zScale)}x"
    }

    private fun zoomBy(k: Float) {
        val ns = (zScale * k).coerceIn(1f, 5f)
        val r = ns / zScale
        zTx *= r
        zTy *= r
        zScale = ns
        applyZoom()
    }

    private fun zoomReset() {
        zScale = 1f
        zTx = 0f
        zTy = 0f
        applyZoom()
    }

    private fun toFractionZoom(v: View, f: Bitmap, x: Float, y: Float): Pair<Float, Float>? {
        if (v.width <= 0 || v.height <= 0) return null
        val inv = Matrix()
        if (!zoomMatrix(v, f).invert(inv)) return null
        val pts = floatArrayOf(x, y)
        inv.mapPoints(pts)
        val px = pts[0]
        val py = pts[1]
        if (px < 0f || py < 0f || px > f.width || py > f.height) return null
        return Pair(px / f.width, py / f.height)
    }

    private fun attachFullTouch(image: ImageView, s: Session) {
        var downX = 0f
        var downY = 0f
        var downT = 0L
        var multi = false
        var lastDist = 0f
        var lastMx = 0f
        var lastMy = 0f
        image.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    downT = ev.eventTime
                    multi = false
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (ev.pointerCount >= 2) {
                        multi = true
                        lastDist = hypot(ev.getX(0) - ev.getX(1), ev.getY(0) - ev.getY(1))
                        lastMx = (ev.getX(0) + ev.getX(1)) / 2f
                        lastMy = (ev.getY(0) + ev.getY(1)) / 2f
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (multi && ev.pointerCount >= 2) {
                        val d = hypot(ev.getX(0) - ev.getX(1), ev.getY(0) - ev.getY(1))
                        val mx = (ev.getX(0) + ev.getX(1)) / 2f
                        val my = (ev.getY(0) + ev.getY(1)) / 2f
                        if (lastDist > 10f) {
                            val ns = (zScale * d / lastDist).coerceIn(1f, 5f)
                            val k = ns / zScale
                            val cx = v.width / 2f
                            val cy = v.height / 2f
                            zTx = mx - cx - (lastMx - cx - zTx) * k
                            zTy = my - cy - (lastMy - cy - zTy) * k
                            zScale = ns
                            applyZoom()
                        }
                        lastDist = d
                        lastMx = mx
                        lastMy = my
                    }
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    lastDist = 0f
                }
                MotionEvent.ACTION_UP -> {
                    if (!multi) {
                        val f = s.frame
                        if (f != null) {
                            val a = toFractionZoom(v, f, downX, downY)
                            val b = toFractionZoom(v, f, ev.x, ev.y)
                            if (a != null && b != null) dispatchTouch(s, a, b, ev.eventTime - downT)
                        }
                    }
                    multi = false
                }
                MotionEvent.ACTION_CANCEL -> {
                    multi = false
                }
            }
            true
        }
    }

    private fun saveBox() {
        getSharedPreferences("sessionhub_ui", Context.MODE_PRIVATE).edit()
            .putInt("box_pct", boxPct)
            .putBoolean("live_type", liveOn)
            .apply()
    }

    private fun sendKeyAll(s: Session, code: Int, times: Int = 1) {
        if (AdbHub.state != AdbState.CONNECTED) {
            toast("Controls not connected. Dashboard > Connect controls.")
            return
        }
        for (t in targetsFor(s)) {
            if (t.displayId < 0) continue
            for (i in 0 until times) AdbHub.key(t.displayId, code)
        }
    }

    /** Nagta-type ng teksto sa naka-focus na field ng device (hindi nilo-log ang laman, haba lang). */
    private fun sendText(s: Session, txt: String) {
        if (txt.isEmpty()) return
        if (AdbHub.state != AdbState.CONNECTED) {
            toast("Controls not connected. Dashboard > Connect controls.")
            return
        }
        var skipped = 0
        for (c in txt) {
            if (c != '\n' && c != '\t' && (c.code < 32 || c.code > 126)) skipped++
        }
        for (t in targetsFor(s)) {
            if (t.displayId >= 0) AdbHub.typeText(t.displayId, txt)
        }
        android.util.Log.i("SessionHub", "text: sent ${txt.length} chars to session ${s.index + 1} (skipped $skipped non-ASCII)")
        if (skipped > 0) toast("$skipped character(s) (emoji/accents) cannot be typed and were skipped.")
    }

    private fun pasteToDevice(s: Session) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val txt = try {
            cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
        } catch (t: Throwable) {
            null
        }
        if (txt.isNullOrEmpty()) {
            toast("Clipboard is empty. Copy some text first.")
            return
        }
        sendText(s, txt)
    }

    private fun typingPanel(s: Session, compact: Boolean = false): LinearLayout {
        val panel = LinearLayout(this)
        panel.orientation = LinearLayout.VERTICAL
        panel.setPadding(Ui.dp(this, 6), Ui.dp(this, 4), Ui.dp(this, 6), Ui.dp(this, 4))

        val et = EditText(this)
        et.hint = "Type here (tap a field in the device first)"
        et.setHintTextColor(Ui.MUTED)
        et.setTextColor(Ui.TEXT)
        et.textSize = 14f
        et.setSingleLine(true)
        et.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        et.imeOptions = EditorInfo.IME_ACTION_SEND
        et.background = Ui.round(this, Ui.SURFACE2, 10)
        et.setPadding(Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 8))
        panel.addView(et, LinearLayout.LayoutParams(MATCH, WRAP))

        var muted = false

        fun sendBox() {
            val t = et.text.toString()
            if (t.isNotEmpty()) {
                sendText(s, t)
                muted = true
                et.setText("")
                muted = false
            }
        }

        et.addTextChangedListener(object : TextWatcher {
            private var before = ""

            override fun beforeTextChanged(c: CharSequence?, st: Int, cnt: Int, aft: Int) {
                before = c?.toString() ?: ""
            }

            override fun onTextChanged(c: CharSequence?, st: Int, bef: Int, cnt: Int) {
            }

            override fun afterTextChanged(e: Editable?) {
                if (muted || !liveOn) return
                val now = e?.toString() ?: ""
                var p = 0
                while (p < before.length && p < now.length && before[p] == now[p]) p++
                val removed = before.length - p
                val added = now.substring(p)
                if (removed > 0) sendKeyAll(s, 67, removed.coerceAtMost(60))
                if (added.isNotEmpty()) sendText(s, added)
            }
        })

        et.setOnEditorActionListener { _, _, _ ->
            if (liveOn) sendKeyAll(s, 66) else sendBox()
            true
        }

        val row = LinearLayout(this)
        row.orientation = if (compact) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(0, Ui.dp(this, 4), 0, 0)
        val rp: (Float) -> LinearLayout.LayoutParams = { w ->
            if (compact) {
                val l = LinearLayout.LayoutParams(MATCH, WRAP)
                l.topMargin = Ui.dp(this, 4)
                l
            } else rowParams(w)
        }

        val live = Switch(this)
        live.text = "Live"
        live.setTextColor(Ui.TEXT)
        live.isChecked = liveOn
        live.setOnCheckedChangeListener { _, on ->
            liveOn = on
            saveBox()
            muted = true
            et.setText("")
            muted = false
        }
        row.addView(live, rp(1.3f))
        row.addView(Ui.button(this, "Paste") { pasteToDevice(s) }, rp(1.2f))
        row.addView(Ui.button(this, "Send") {
            if (liveOn) toast("Live is ON: letters are sent as you type. Turn Live off to use Send.")
            else sendBox()
        }, rp(1f))
        row.addView(Ui.button(this, "Enter") { sendKeyAll(s, 66) }, rp(1f))
        row.addView(Ui.button(this, "Del") { sendKeyAll(s, 67) }, rp(1f))
        panel.addView(row, LinearLayout.LayoutParams(MATCH, WRAP))
        return panel
    }

    private fun openFull(index: Int) {
        val s = mgr.sessions[index]
        fullIndex = index
        overlay.removeAllViews()
        if (s.landscape) {
            openFullSide(index, s)
            return
        }
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED

        val dm = resources.displayMetrics
        val pct = boxPct.coerceIn(35, 100)
        val isFull = pct >= 100
        overlay.setBackgroundColor(if (isFull) Color.BLACK else 0xE6000000.toInt())
        overlay.setOnClickListener {
            if (boxPct < 100) closeFull()
        }

        val pr = mgr.preset(index)
        val fw = s.frame?.width ?: (if (s.landscape) pr.h else pr.w)
        val fh = s.frame?.height ?: (if (s.landscape) pr.w else pr.h)
        var imgW = dm.widthPixels * pct / 100
        var imgH = imgW * fh / fw
        val maxImgH = (dm.heightPixels - Ui.dp(this, 360)).coerceAtLeast(Ui.dp(this, 160))
        if (imgH > maxImgH) {
            imgH = maxImgH
            imgW = imgH * fw / fh
        }
        val minBox = Ui.dp(this, 330)
        val maxBox = dm.widthPixels - Ui.dp(this, 12)
        val boxW = if (isFull) MATCH else maxOf(minBox, imgW).coerceAtMost(maxBox)
        if (!isFull && imgW > boxW) {
            imgW = boxW
            imgH = imgW * fh / fw
        }

        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.isClickable = true
        if (isFull) col.setBackgroundColor(Color.BLACK) else col.background = Ui.round(this, Ui.SURFACE, 18)

        val top = LinearLayout(this)
        top.orientation = LinearLayout.HORIZONTAL
        top.gravity = Gravity.CENTER_VERTICAL
        top.setBackgroundColor(Ui.SURFACE)
        top.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 6))
        top.addView(Ui.button(this, "< Dashboard") {
            closeFull()
            show(0)
        }, rowParams(1.5f))
        top.addView(Ui.button(this, "Apps") { showHome(s) }, rowParams(1f))
        val toggle = Ui.button(this, "Start", true) {
            if (s.state == State.STOPPED) mgr.start(s) else mgr.stop(s)
        }
        fullToggle = toggle
        top.addView(toggle, rowParams(1f))
        top.addView(Ui.button(this, "Restart") { mgr.restart(s) }, rowParams(1.2f))
        col.addView(top, LinearLayout.LayoutParams(MATCH, WRAP))

        val sizes = LinearLayout(this)
        sizes.orientation = LinearLayout.HORIZONTAL
        sizes.gravity = Gravity.CENTER_VERTICAL
        sizes.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 2))
        val choices = listOf("S" to 45, "M" to 60, "L" to 80, "Full" to 100)
        for (c in choices) {
            sizes.addView(Ui.button(this, c.first, pct == c.second) {
                boxPct = c.second
                saveBox()
                openFull(index)
            }, rowParams(1f))
        }
        sizes.addView(Ui.button(this, if (s.landscape) "Portrait" else "Landscape") {
            mgr.rotate(s)
            if (s.landscape && boxPct < 80) boxPct = 80
            if (!s.landscape && boxPct > 60) boxPct = 60
            saveBox()
            ui.postDelayed({
                if (fullIndex == index) openFull(index)
            }, 700L)
        }, rowParams(2.2f))
        col.addView(sizes, LinearLayout.LayoutParams(MATCH, WRAP))

        zScale = 1f
        zTx = 0f
        zTy = 0f
        val zrow = LinearLayout(this)
        zrow.orientation = LinearLayout.HORIZONTAL
        zrow.gravity = Gravity.CENTER_VERTICAL
        zrow.setPadding(0, Ui.dp(this, 2), 0, Ui.dp(this, 4))
        zrow.addView(Ui.button(this, "Zoom -") { zoomBy(1f / 1.5f) }, rowParams(1f))
        val label = Ui.text(this, "Device ${index + 1} - ${mgr.preset(index).label} - 1.0x", 13f, Ui.MUTED, true)
        label.gravity = Gravity.CENTER
        fullZoomText = label
        zrow.addView(label, rowParams(2f))
        zrow.addView(Ui.button(this, "1x") { zoomReset() }, rowParams(1f))
        zrow.addView(Ui.button(this, "Zoom +") { zoomBy(1.5f) }, rowParams(1f))
        col.addView(zrow, LinearLayout.LayoutParams(MATCH, WRAP))

        val image = ImageView(this)
        image.scaleType = ImageView.ScaleType.MATRIX
        image.setBackgroundColor(Color.BLACK)
        image.setImageBitmap(s.frame)
        image.tag = s.frame
        attachFullTouch(image, s)
        fullImage = image
        image.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyZoom() }
        image.post { applyZoom() }
        s.fullView = image
        if (isFull) {
            col.addView(image, LinearLayout.LayoutParams(MATCH, 0, 1f))
        } else {
            val ilp = LinearLayout.LayoutParams(imgW, imgH)
            ilp.gravity = Gravity.CENTER_HORIZONTAL
            col.addView(image, ilp)
        }

        col.addView(typingPanel(s), LinearLayout.LayoutParams(MATCH, WRAP))

        val bottom = LinearLayout(this)
        bottom.orientation = LinearLayout.HORIZONTAL
        bottom.setBackgroundColor(Ui.SURFACE)
        bottom.addView(Ui.button(this, "Back") {
            for (t in targetsFor(s)) AdbHub.key(t.displayId, 4)
        }, rowParams(1f))
        bottom.addView(Ui.button(this, "Home") {
            for (t in targetsFor(s)) mgr.launchHome(t)
        }, rowParams(1f))
        bottom.addView(Ui.button(this, "Vol -") { volume(false) }, rowParams(1f))
        bottom.addView(Ui.button(this, "Vol +") { volume(true) }, rowParams(1f))
        col.addView(bottom, LinearLayout.LayoutParams(MATCH, WRAP))

        val clp = if (isFull) {
            FrameLayout.LayoutParams(MATCH, MATCH)
        } else {
            val l = FrameLayout.LayoutParams(boxW, WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            l.topMargin = Ui.dp(this, 8)
            l
        }
        overlay.addView(col, clp)
        overlay.visibility = View.VISIBLE
        refreshAll()
    }

    /** Landscape: the whole app rotates, the game fills the left, all buttons are in a column on the right. */
    private fun openFullSide(index: Int, s: Session) {
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        overlay.setBackgroundColor(Color.BLACK)
        overlay.setOnClickListener { }

        val root = LinearLayout(this)
        root.orientation = LinearLayout.HORIZONTAL
        root.setBackgroundColor(Color.BLACK)
        root.isClickable = true

        zScale = 1f
        zTx = 0f
        zTy = 0f

        val image = ImageView(this)
        image.scaleType = ImageView.ScaleType.MATRIX
        image.setBackgroundColor(Color.BLACK)
        image.setImageBitmap(s.frame)
        image.tag = s.frame
        attachFullTouch(image, s)
        fullImage = image
        image.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyZoom() }
        image.post { applyZoom() }
        s.fullView = image
        root.addView(image, LinearLayout.LayoutParams(0, MATCH, 1f))

        val side = LinearLayout(this)
        side.orientation = LinearLayout.VERTICAL
        side.setBackgroundColor(Ui.SURFACE)
        side.setPadding(Ui.dp(this, 6), Ui.dp(this, 6), Ui.dp(this, 6), Ui.dp(this, 6))
        fun sp(): LinearLayout.LayoutParams {
            val l = LinearLayout.LayoutParams(MATCH, WRAP)
            l.topMargin = Ui.dp(this, 4)
            return l
        }
        side.addView(Ui.button(this, "< Dashboard") {
            closeFull()
            show(0)
        }, sp())
        side.addView(Ui.button(this, "Apps") { showHome(s) }, sp())
        val toggle = Ui.button(this, "Start", true) {
            if (s.state == State.STOPPED) mgr.start(s) else mgr.stop(s)
        }
        fullToggle = toggle
        side.addView(toggle, sp())
        side.addView(Ui.button(this, "Restart") { mgr.restart(s) }, sp())
        side.addView(Ui.button(this, "Portrait") {
            mgr.rotate(s)
            if (boxPct > 60) boxPct = 60
            saveBox()
            ui.postDelayed({
                if (fullIndex == index) openFull(index)
            }, 700L)
        }, sp())

        val label = Ui.text(this, "Device ${index + 1} - ${mgr.preset(index).label} - 1.0x", 12f, Ui.MUTED, true)
        label.gravity = Gravity.CENTER
        fullZoomText = label
        side.addView(label, sp())
        val zrow = LinearLayout(this)
        zrow.orientation = LinearLayout.HORIZONTAL
        zrow.addView(Ui.button(this, "-") { zoomBy(1f / 1.5f) }, rowParams(1f))
        zrow.addView(Ui.button(this, "1x") { zoomReset() }, rowParams(1f))
        zrow.addView(Ui.button(this, "+") { zoomBy(1.5f) }, rowParams(1f))
        side.addView(zrow, sp())

        val keys1 = LinearLayout(this)
        keys1.orientation = LinearLayout.HORIZONTAL
        keys1.addView(Ui.button(this, "Back") {
            for (t in targetsFor(s)) AdbHub.key(t.displayId, 4)
        }, rowParams(1f))
        keys1.addView(Ui.button(this, "Home") {
            for (t in targetsFor(s)) mgr.launchHome(t)
        }, rowParams(1f))
        side.addView(keys1, sp())
        val keys2 = LinearLayout(this)
        keys2.orientation = LinearLayout.HORIZONTAL
        keys2.addView(Ui.button(this, "Vol -") { volume(false) }, rowParams(1f))
        keys2.addView(Ui.button(this, "Vol +") { volume(true) }, rowParams(1f))
        side.addView(keys2, sp())

        side.addView(typingPanel(s, true), sp())

        val sv = ScrollView(this)
        sv.setBackgroundColor(Ui.SURFACE)
        sv.addView(side, FrameLayout.LayoutParams(MATCH, WRAP))
        root.addView(sv, LinearLayout.LayoutParams(Ui.dp(this, 190), MATCH))

        overlay.addView(root, FrameLayout.LayoutParams(MATCH, MATCH))
        overlay.visibility = View.VISIBLE
        refreshAll()
    }

    private fun closeFull() {
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        mgr.sessions.getOrNull(fullIndex)?.fullView = null
        fullIndex = -1
        fullToggle = null
        fullImage = null
        fullZoomText = null
        overlay.removeAllViews()
        overlay.visibility = View.GONE
        refreshAll()
    }

    // ---------- about ----------

    private fun aboutView(): View {
        val col = pageColumn()
        col.addView(Ui.text(this, "About SessionHub", 22f, Ui.TEXT, true))

        val c1 = Ui.card(this)
        c1.addView(Ui.text(this, "Version 0.3.0 (personal use, debug build)", 14f, Ui.TEXT))
        c1.addView(Ui.text(this, "Engine: BlackBox virtual engine, community fork ALEX5402/NewBlackbox, Apache-2.0, built from source. Unaudited fork. Wireless debugging client: libadb-android 3.1.1 (Apache-2.0 chosen), spake2-java (LGPL-3.0), Conscrypt 2.5.3 (Apache-2.0).", 13f, Ui.MUTED))
        col.addView(c1, cardParams())

        val c2 = Ui.card(this)
        c2.addView(Ui.text(this, "Permissions", 16f, Ui.TEXT, true))
        c2.addView(Ui.text(this, "INTERNET: apps inside the sessions need it. POST_NOTIFICATIONS: the pairing notification with the code field. ACCESS_WIFI_STATE and CHANGE_WIFI_MULTICAST_STATE: find the Wireless debugging service on this phone. No analytics, ads or remote code. The pairing code is never stored.", 13f, Ui.MUTED))
        col.addView(c2, cardParams())

        val c3 = Ui.card(this)
        c3.addView(Ui.text(this, "Honest limits", 16f, Ui.TEXT, true))
        val limits = listOf(
            "A session is a virtual space (own screen, home screen, apps), not a separate real phone. All sessions share this phone's IP, hardware and device ID.",
            "Engine officially supports Android 5-12. Android 13+ is unverified and may crash.",
            "Whether apps render on a virtual display depends on your phone. A black tile means Android refused it; see Diagnostics.",
            "Touch needs Wireless debugging (Wi-Fi on). Tiles are view-only until connected.",
            "No Play Store or Play Services inside. Split APKs may fail to install; use a single-file APK.",
            "CPU % covers this app, the engine and all sessions, not the whole phone.",
            "Many games ban multi-boxing or mirrored input. Use Low quality with many sessions."
        )
        for (l in limits) c3.addView(Ui.text(this, "- $l", 13f, Ui.MUTED))
        col.addView(c3, cardParams())

        val sv = ScrollView(this)
        sv.addView(col)
        return sv
    }
}
