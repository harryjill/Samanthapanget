package dev.personal.sessionhub

import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Receives the 6-digit pairing code typed in the notification and pairs. The code is never stored. */
class PairReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val results = RemoteInput.getResultsFromIntent(intent)
        val code = results?.getCharSequence(AdbHub.KEY_CODE)?.toString()
        val app = context.applicationContext
        val pending = goAsync()
        Thread {
            try {
                AdbHub.pairWithCode(app, code)
            } finally {
                pending.finish()
            }
        }.start()
    }
}
