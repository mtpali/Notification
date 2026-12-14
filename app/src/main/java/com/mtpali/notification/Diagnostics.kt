package com.mtpali.notification

import android.content.Context
import java.text.DateFormat
import java.util.Date

object Diagnostics {
    // Process counters only. Never wake storage to record a keepalive.
    private val connections = java.util.concurrent.atomic.AtomicLong()
    private val retries = java.util.concurrent.atomic.AtomicLong()
    fun mqttConnected() { connections.incrementAndGet() }
    fun mqttRetry() { retries.incrementAndGet() }

    private fun prefs(context: Context) = context.getSharedPreferences("delivery_status", Context.MODE_PRIVATE)

    fun sent(context: Context) {
        prefs(context).edit().putLong("sent", System.currentTimeMillis()).remove("error").apply()
    }

    fun received(context: Context) {
        prefs(context).edit().putLong("received", System.currentTimeMillis()).apply()
    }

    fun error(context: Context, message: String) {
        prefs(context).edit().putString("error", message.take(512)).apply()
    }

    fun relayCheck(context: Context, result: RelayDiagnostics.Result) {
        prefs(context).edit().putString("relay_check", result.report.take(4096))
            .putString("relay_summary", result.summary).apply()
    }

    fun lastRelayCheck(context: Context): String = prefs(context).getString("relay_check", "").orEmpty()
    fun lastRelaySummary(context: Context): String = prefs(context).getString("relay_summary", "").orEmpty()

    fun clearRelayCheck(context: Context) {
        prefs(context).edit().remove("relay_check").remove("relay_summary").apply()
    }

    fun connection(context: Context, message: String) {
        prefs(context).edit().putString("connection", message).apply()
    }

    fun summary(context: Context): String {
        val p = prefs(context)
        fun time(key: String): String = p.getLong(key, 0).let {
            if (it == 0L) "—" else DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(it))
        }
        val connection = if (Prefs.receiverTransport(context) != Prefs.RECEIVER_PUSH)
            p.getString("connection", "Disconnected").orEmpty() else "FCM"
        val error = p.getString("error", "").orEmpty()
        val action = ActionResults.summary(context)
        val mqtt = if (MqttSettings.enabled(context))
            "\nMQTT this process • Connections ${connections.get()} • Retries ${retries.get()} • Pings ${MqttLink.pingCount()}"
        else ""
        return "$connection • Pending ${OutboxStore.count(context)}\nSent ${time("sent")} • Received ${time("received")}" +
            mqtt + (if (action.isBlank()) "" else "\n$action") + (if (error.isBlank()) "" else "\n$error")
    }
}
