package dev.personal.sessionhub

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Bundle
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import top.niunaijun.blackbox.BlackBoxCore

class MainActivity : Activity() {

    private lateinit var spinner: Spinner
    private lateinit var logView: TextView
    private val apps = ArrayList<Pair<String, String>>() // label to package name
    private val surfaces = arrayOfNulls<Surface>(2)
    private val displays = arrayOfNulls<VirtualDisplay>(2)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        loadApps()

        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        root.addView(TextView(this).apply {
            text = "SessionHub - Phase 2 spike: clone on its own display"
            textSize = 18f
        })

        spinner = Spinner(this)
        spinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            apps.map { "${it.first}  (${it.second})" }
        )
        root.addView(spinner)

        root.addView(button("Clone #1 on its own display") { cloneOnDisplay(0) })
        root.addView(button("Clone #2 on its own display") { cloneOnDisplay(1) })
        root.addView(button("Stop both") { stopBoth() })

        val tiles = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val tileParams = { LinearLayout.LayoutParams(0, (360 * density).toInt(), 1f).apply { setMargins(4, 4, 4, 4) } }
        tiles.addView(tile(0), tileParams())
        tiles.addView(tile(1), tileParams())
        root.addView(tiles)

        logView = TextView(this).apply { textSize = 12f }
        val scroll = ScrollView(this)
        scroll.addView(logView)
        root.addView(
            scroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        setContentView(root)
    }

    private fun tile(index: Int): SurfaceView = SurfaceView(this).apply {
        holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {
                surfaces[index] = h.surface
            }

            override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, hh: Int) {}

            override fun surfaceDestroyed(h: SurfaceHolder) {
                displays[index]?.release()
                displays[index] = null
                surfaces[index] = null
            }
        })
    }

    private fun button(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener { onClick() }
        }

    private fun loadApps() {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val found = packageManager.queryIntentActivities(intent, 0)
            .map { it.loadLabel(packageManager).toString() to it.activityInfo.packageName }
            .filter { it.second != packageName }
            .distinctBy { it.second }
            .sortedBy { it.first.lowercase() }
        apps.addAll(found)
    }

    private fun append(line: String) {
        Log.i("SessionHub", line)
        logView.append(line + "\n")
    }

    private fun selectedPackage(): String? = apps.getOrNull(spinner.selectedItemPosition)?.second

    private fun cloneOnDisplay(userId: Int) {
        val pkg = selectedPackage()
        val n = userId + 1
        if (pkg == null) {
            append("No app selected")
            return
        }
        val surface = surfaces[userId]
        if (surface == null || !surface.isValid) {
            append("Clone #$n: tile surface not ready")
            return
        }
        append("Clone #$n: installing $pkg ...")
        Thread {
            try {
                val installed = BlackBoxCore.get().installPackageAsUser(pkg, userId)
                runOnUiThread {
                    append("Clone #$n: install result = $installed")
                    launchOnDisplay(pkg, userId)
                }
            } catch (t: Throwable) {
                runOnUiThread { append("Clone #$n: install failed: $t") }
            }
        }.start()
    }

    private fun launchOnDisplay(pkg: String, userId: Int) {
        val n = userId + 1
        try {
            var vd = displays[userId]
            if (vd == null) {
                val surface = surfaces[userId]
                if (surface == null || !surface.isValid) {
                    append("Clone #$n: tile surface lost")
                    return
                }
                val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                vd = dm.createVirtualDisplay(
                    "SessionHub-$n", 540, 960, 320, surface,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                )
                displays[userId] = vd
            }
            if (vd == null) {
                append("Clone #$n: createVirtualDisplay returned null")
                return
            }
            val displayId = vd.display.displayId
            append("Clone #$n: virtual display id = $displayId")

            val launch = BlackBoxCore.getBPackageManager().getLaunchIntentForPackage(pkg, userId)
            if (launch == null) {
                append("Clone #$n: no launch intent for $pkg")
                return
            }
            launch.putExtra("sessionhub.display_id", displayId)
            BlackBoxCore.get().startActivity(launch, userId)
            append("Clone #$n: start requested on display $displayId")
        } catch (t: Throwable) {
            append("Clone #$n: launch on display failed: $t")
        }
    }

    private fun stopBoth() {
        val pkg = selectedPackage() ?: return
        for (userId in 0..1) {
            try {
                BlackBoxCore.get().stopPackage(pkg, userId)
                displays[userId]?.release()
                displays[userId] = null
                append("Clone #${userId + 1}: stopped")
            } catch (t: Throwable) {
                append("Clone #${userId + 1}: stop failed: $t")
            }
        }
    }
}
