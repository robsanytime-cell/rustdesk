package com.carriez.flutter_hbb

// Anytime Solutions: "Remote help" from the Hub. The Hub opens this app with ACTION_REMOTE_HELP and the customer's
// TV username. We start sharing at once (the customer only presses "Start now", which Android requires), and send
// the owner this box's ID through our server, so nobody reads numbers over the phone.

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import ffi.FFI
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

object AnytimeRemoteHelp {
    const val ACTION_REMOTE_HELP = "com.anytimesolutions.REMOTE_HELP"
    const val EXTRA_USERNAME = "anytime_username"
    private const val REPORT_URL = "https://162-243-97-251.sslip.io/remote"
    private const val TAG = "AnytimeRemoteHelp"

    fun handle(context: Context, intent: Intent?, startSharing: () -> Unit) {
        val request: Intent = intent ?: return
        if (request.action != ACTION_REMOTE_HELP) return
        val username: String = (request.getStringExtra(EXTRA_USERNAME) ?: "").take(40)
        request.setAction(null) // only once, not again on rotation/recreate
        // Same as pressing "Start service": Android asks "Start now", then the app's own screen finishes starting.
        if (!MainService.isReady) {
            try { startSharing() } catch (e: Exception) { Log.e(TAG, "couldn't start sharing", e) }
        }
        thread(name = "anytime-remote-help") {
            // The ID can take a moment to be ready on a fresh install.
            var id = ""
            for (i in 0 until 20) {
                id = runCatching { FFI.getMyId() }.getOrDefault("").filter { it.isDigit() }
                if (id.length >= 6) break
                Thread.sleep(1000)
            }
            if (id.isEmpty()) return@thread
            runCatching {
                val body = JSONObject()
                    .put("id", id)
                    .put("username", username)
                    .put("box", "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}")
                    .put("input", InputService.isOpen)
                    .toString()
                val c = URL(REPORT_URL).openConnection() as HttpURLConnection
                try {
                    c.requestMethod = "POST"; c.connectTimeout = 15_000; c.readTimeout = 20_000; c.doOutput = true
                    c.setRequestProperty("content-type", "application/json")
                    c.outputStream.use { it.write(body.toByteArray()) }
                    Log.d(TAG, "sent ID to the help desk: ${c.responseCode}")
                } finally { c.disconnect() }
            }.onFailure { Log.e(TAG, "couldn't send ID", it) }
        }
    }
}
