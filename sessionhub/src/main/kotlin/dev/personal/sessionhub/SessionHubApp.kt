package dev.personal.sessionhub

import android.app.Application
import android.content.Context
import android.util.Log
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.app.configuration.ClientConfiguration

class SessionHubApp : Application() {

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        try {
            BlackBoxCore.get().doAttachBaseContext(base, object : ClientConfiguration() {
                override fun getHostPackageName(): String = base.packageName

                // No splash on the host screen: the clone app must open only inside the device.
                override fun isEnableLauncherActivity(): Boolean = false
            })
        } catch (e: Exception) {
            Log.e("SessionHub", "engine attach failed", e)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        try {
            BlackBoxCore.get().doCreate()
        } catch (e: Throwable) {
            Log.e("SessionHub", "engine create failed", e)
        }
        try {
            PasteBridge.registerInClone(this)
            PasteBridge.registerInHost(this)
        } catch (e: Throwable) {
            Log.w("SessionHub", "paste bridge failed: $e")
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        Log.i("SessionHub", "mem: onTrimMemory level=$level pid=${android.os.Process.myPid()}")
    }

    override fun onLowMemory() {
        super.onLowMemory()
        Log.i("SessionHub", "mem: onLowMemory pid=${android.os.Process.myPid()}")
    }

    companion object {
        lateinit var instance: SessionHubApp
            private set

        val manager: SessionManager by lazy { SessionManager(instance) }
    }
}
