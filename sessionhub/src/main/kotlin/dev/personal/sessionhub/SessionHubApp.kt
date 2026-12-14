package dev.personal.sessionhub

import android.app.Application
import android.content.Context
import android.os.Process
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object SessionLog {
    private var file: File? = null

    @Synchronized
    fun start(ctx: Context) {
        file = File(ctx.filesDir, "sessionhub-diagnostic.log")
        try {
            file?.writeText(
                "=== SessionHub diagnostic started " +
                    timestamp() +
                    " pid=${Process.myPid()} ===\n"
            )
            add("APP_OPEN")
        } catch (t: Throwable) {
            Log.e("SessionHub", "diagnostic log start failed", t)
        }
    }

    @Synchronized
    fun add(text: String) {
        val f = file ?: return
        try {
            f.appendText("${timestamp()} pid=${Process.myPid()} $text\n")
            if (f.length() > 2_000_000L) {
                val old = f.readLines()
                f.writeText(old.takeLast(4000).joinToString("\n") + "\n")
            }
        } catch (t: Throwable) {
            Log.e("SessionHub", "diagnostic log write failed", t)
        }
    }

    @Synchronized
    fun read(): String {
        val f = file ?: return "(diagnostic log is not started)"
        return try {
            f.readText().takeLast(12000)
        } catch (t: Throwable) {
            "diagnostic log read failed: $t"
        }
    }

    private fun timestamp(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
}

class SessionHubApp : Application() {

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        SessionLog.start(base)
        SessionLog.add("attachBaseContext")

        try {
            BlackBoxCore.get().doAttachBaseContext(
                base,
                object : top.niunaijun.blackbox.app.configuration.ClientConfiguration() {
                    override fun getHostPackageName(): String = base.packageName
                }
            )
            SessionLog.add("BlackBox attach succeeded")
        } catch (e: Exception) {
            SessionLog.add("BlackBox attach failed: ${e.javaClass.simpleName}: ${e.message}")
            Log.e("SessionHub", "engine attach failed", e)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        SessionLog.add("Application onCreate")
        BlackBoxCore.get().doCreate()
        SessionLog.add("BlackBox doCreate finished")
    }

    companion object {
        lateinit var instance: SessionHubApp
            private set

        val manager: SessionManager by lazy {
            SessionLog.add("SessionManager created")
            SessionManager(instance)
        }
    }
}
