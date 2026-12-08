package com.carriez.flutter_hbb

// Anytime Solutions: "Remote help" from the Hub. The Hub opens this app with ACTION_REMOTE_HELP and the customer's
// TV username. We start sharing at once (the customer only presses "Start now", which Android requires), and send
// the owner this box's ID through our server, so nobody reads numbers over the phone.
// Like AnyDesk's unattended access: the first time, the box makes its OWN random password (never shared between boxes),
// switches RustDesk to "password only" (no Accept button), and sends that password to the owner once. Until the
// server confirms it got it, it is kept in this app's private storage so the next press sends it again.

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import ffi.FFI
import org.json.JSONObject
import java.security.SecureRandom
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

object AnytimeRemoteHelp {
    const val ACTION_REMOTE_HELP = "com.anytimesolutions.REMOTE_HELP"
    const val EXTRA_USERNAME = "anytime_username"
    private const val REPORT_URL = "https://162-243-97-251.sslip.io/remote"
    private const val TAG = "AnytimeRemoteHelp"
    private const val PREFS = "anytime_remote_help"
    private const val KEY_PENDING = "password_not_sent_yet"
    private const val KEY_DELIVERED = "password_delivered"
    private const val CHARS = "abcdefghjkmnpqrstuvwxyzABCDEFGHJKMNPQRSTUVWXYZ23456789"

    /** 12 letters/numbers, no look-alikes (0/O, 1/l/I), from a secure random source. */
    private fun newPassword(): String {
        val r = SecureRandom()
        while (true) {
            val p = (1..12).map { CHARS[r.nextInt(CHARS.length)] }.joinToString("")
            if (p.any { it.isDigit() } && p.any { it.isUpperCase() } && p.any { it.isLowerCase() }) return p
        }
    }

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
            // The ID is "" until RustDesk knows its config folder (a moment after opening; longer right after a restart).
            var id = ""
            for (i in 0 until 60) {
                id = runCatching { FFI.getMyId() }.getOrDefault("").filter { it.isDigit() }
                if (id.length >= 6) break
                Thread.sleep(1000)
            }
            if (id.isEmpty()) return@thread
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            // A password made earlier that the owner hasn't received yet is set and sent again; once the server has
            // confirmed one, later presses only switch "password only" back on. Until then a new one is made (this also
            // replaces a password nobody here knows, e.g. from a failed earlier try).
            var password: String? = prefs.getString(KEY_PENDING, null)
            val delivered = prefs.getBoolean(KEY_DELIVERED, false)
            // RustDesk sets its config folder a moment after the app opens (Flutter's init, or the service after
            // "Start now"): until then nothing can be saved, so wait up to a minute and ask again.
            fun tryUnattended(): String = runCatching {
                when {
                    password != null -> FFI.anytimeUnattended(password!!)
                    !delivered -> {
                        val made = newPassword()
                        prefs.edit().putString(KEY_PENDING, made).commit()
                        password = made
                        FFI.anytimeUnattended(made)
                    }
                    else -> FFI.anytimeUnattended("")
                }
            }.getOrElse { "error: ${it.javaClass.simpleName}: ${it.message}" }.take(160)
            var note = tryUnattended()
            for (i in 0 until 30) {
                if (!note.startsWith("not ready")) break
                Thread.sleep(2000)
                note = tryUnattended()
            }
            // The ID read before the config folder was known may not be the real one: read it again.
            runCatching { FFI.getMyId() }.getOrDefault("").filter { it.isDigit() }.let { if (it.length >= 6) id = it }
            val unattended = note == "ok"
            runCatching {
                val json = JSONObject()
                    .put("id", id)
                    .put("username", username)
                    .put("box", "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}")
                    .put("input", InputService.isOpen)
                    .put("unattended", unattended)
                    .put("note", note)
                val sendPw = password
                if (unattended && sendPw != null) json.put("password", sendPw)
                val body = json.toString()
                val c = URL(REPORT_URL).openConnection() as HttpURLConnection
                try {
                    c.requestMethod = "POST"; c.connectTimeout = 15_000; c.readTimeout = 20_000; c.doOutput = true
                    c.setRequestProperty("content-type", "application/json")
                    c.outputStream.use { it.write(body.toByteArray()) }
                    val code = c.responseCode
                    Log.d(TAG, "sent ID to the help desk: $code")
                    if (code in 200..299 && unattended && sendPw != null) {
                        prefs.edit().remove(KEY_PENDING).putBoolean(KEY_DELIVERED, true).apply()
                    }
                } finally { c.disconnect() }
            }.onFailure { Log.e(TAG, "couldn't send ID", it) }
        }
    }
}
