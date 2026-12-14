package com.mtpali.notification

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.RejectedExecutionException
import kotlin.random.Random

/** One foreground connection on either phone; Sender listens for actions, Receiver for mirrors. */
class ReceiverService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var client: OkHttpClient
    private lateinit var connectivity: ConnectivityManager
    @Volatile private var running = false
    @Volatile private var receiveEpoch = 0L
    private val receiveIo = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(256),
        { runnable -> Thread(runnable, "notification-compatibility") }).apply { allowCoreThreadTimeOut(true) }
    private var registered = false
    private var socket: WebSocket? = null
    @Volatile private var mqtt: MqttLink? = null
    private var mqttNetwork: Network? = null
    private val reader = java.util.concurrent.Executors.newSingleThreadExecutor()
    private fun idle() = socket == null && mqtt == null
    private var session = ""
    private var failures = 0
    private var reconnectPending = false
    private var lastSync = 0L

    private val reconnect = Runnable {
        reconnectPending = false
        applyNetwork()
    }
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { handler.post { applyNetwork(true) } }
        override fun onLost(network: Network) { handler.post { applyNetwork() } }
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            handler.post { applyNetwork() }
        }
    }

    override fun onCreate() {
        super.onCreate()
        manager().createNotificationChannel(NotificationChannel(CHANNEL, "Background delivery", NotificationManager.IMPORTANCE_LOW)
            .apply { setShowBadge(false) })
        connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        client = OkHttpClient.Builder().pingInterval(60, TimeUnit.SECONDS).build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(SERVICE_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING)
            } else startForeground(SERVICE_ID, notification())
        } catch (_: RuntimeException) {
            Diagnostics.error(this, "Background delivery could not start")
            stopSelf()
            return START_NOT_STICKY
        }
        if (!shouldRun()) {
            stopReceiver()
            return START_NOT_STICKY
        }
        running = true
        val newSession = MqttSettings.session(this)
        if (session != newSession) {
            disconnect()
            session = newSession
            lastSync = 0L
            failures = 0
        }
        if (!registered) {
            try {
                connectivity.registerDefaultNetworkCallback(networkCallback)
                registered = true
            } catch (_: RuntimeException) { Diagnostics.error(this, "Network monitoring unavailable") }
        }
        applyNetwork()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running = false
        handler.removeCallbacksAndMessages(null)
        disconnect()
        receiveIo.shutdownNow()
        reader.shutdownNow()
        if (registered) runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
        if (::client.isInitialized) {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
        super.onDestroy()
    }

    private fun shouldRun(): Boolean = Prefs.receiverTransport(this) != Prefs.RECEIVER_PUSH &&
        (!MqttSettings.enabled(this) || (MqttSettings.validKey(Prefs.pairCode(this)) &&
            MqttSettings.revision(this).isNotBlank())) &&
        CryptoBox.isValidPairCode(Prefs.pairCode(this)) &&
        (Prefs.mode(this) == Prefs.MODE_SENDER || Prefs.receiverEnabled(this))

    private fun online(): Boolean {
        return runCatching {
        val network = connectivity.activeNetwork ?: return false
        val caps = connectivity.getNetworkCapabilities(network) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }.getOrDefault(false)
    }

    private fun applyNetwork(resetBackoff: Boolean = false) {
        if (!running) return
        if (!shouldRun()) { stopReceiver(); return }
        if (!online()) {
            disconnect()
            updateStatus("Offline")
        } else if (resetBackoff) {
            if (mqtt != null && mqttNetwork != connectivity.activeNetwork) disconnect()
            failures = 0
            handler.removeCallbacks(reconnect)
            reconnectPending = false
            if (idle()) connect()
        } else if (idle() && !reconnectPending) connect()
    }

    private fun connect() {
        if (!running || !shouldRun() || !idle() || !online()) return
        val pairCode = Prefs.pairCode(this)
        val commandMode = Prefs.mode(this) == Prefs.MODE_SENDER
        val activeSession = session
        val topic = if (commandMode) CryptoBox.commandTopic(pairCode) else CryptoBox.topic(pairCode)
        if (MqttSettings.enabled(this)) {
            connectMqtt(pairCode, commandMode, activeSession, topic)
            return
        }
        val cursor = if (commandMode) Prefs.lastCommandId(this) else Prefs.lastMessageId(this)
        val since = cursor.ifBlank { "10m" }
        updateStatus("Connecting…")
        try {
            val request = Request.Builder().url("wss://ntfy.sh/$topic/ws?since=" + URLEncoder.encode(since, "UTF-8"))
                .header("User-Agent", "Notification-Android/1.1").build()
            socket = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    handler.post {
                        if (socket !== webSocket || !running || session != activeSession) return@post
                        failures = 0
                        updateStatus("Connected")
                        if (!commandMode && System.currentTimeMillis() - lastSync > 30_000) {
                            lastSync = System.currentTimeMillis()
                            RelayClient.requestSync(applicationContext)
                        }
                    }
                }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    handler.post {
                        if (socket !== webSocket || !running || session != activeSession || !shouldRun()) return@post
                        val epoch = receiveEpoch
                        try {
                            receiveIo.execute {
                                if (running && epoch == receiveEpoch) receive(pairCode, commandMode, text, epoch)
                            }
                        } catch (_: RejectedExecutionException) {
                            // Leave the cursor before the gap. Reconnection replays the uncommitted batch.
                            disconnect()
                            Diagnostics.error(applicationContext, "Compatibility backlog; reconnecting to replay")
                            scheduleReconnect()
                        }
                    }
                }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { failed(webSocket, activeSession, false) }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    failed(webSocket, activeSession, response?.code == 400 && cursor.isNotBlank())
                }
            })
        } catch (_: RuntimeException) { scheduleReconnect() }
    }

    private fun connectMqtt(pair: String, sender: Boolean, scope: String, topic: String) {
        updateStatus("MQTT • connecting…")
        val context = applicationContext
        val epoch = receiveEpoch
        lateinit var link: MqttLink
        fun current() = running && mqtt === link && epoch == receiveEpoch &&
            scope == MqttSettings.session(context) && shouldRun()
        link = MqttLink(topic, MqttSettings.interval(context), object : MqttLink.Events {
            override fun ready() {
                handler.post {
                    if (!current() || !link.isReady) return@post
                    MqttBus.bind(scope, link)
                    Diagnostics.mqttConnected()
                    updateStatus("MQTT • connected")
                    // A broker accepting then immediately dropping the connection must back off.
                    handler.postDelayed({ if (current()) failures = 0 }, 60_000)
                    RelayClient.flush(context)
                    if (!sender && System.currentTimeMillis() - lastSync > 30_000) {
                        lastSync = System.currentTimeMillis()
                        RelayClient.requestSync(context)
                    }
                }
            }

            override fun received(ciphertext: String): Boolean {
                // Run on the single blocking reader. Applying backpressure here keeps the
                // broker responsible for a delivery until the app has accepted the row.
                if (!current()) return false
                return try {
                    val id = NotificationReference.hash(ciphertext)
                    if (sender) {
                        val command = CommandPayload.fromJson(CryptoBox.decrypt(pair, ciphertext))
                        if (!current()) return false
                        MirrorNotificationListener.dispatchCommand(context, command, id, pair) ||
                            MirrorNotificationListener.rejectCommand(context, command, pair)
                    } else MirrorDelivery.receive(context, pair, ciphertext, id)
                } catch (_: Exception) {
                    Diagnostics.error(context, "Invalid MQTT payload; verify both pair keys")
                    true // discard malformed input instead of looping forever on a poison packet
                }
            }

            override fun failed(reason: String) {
                handler.post {
                    if (!current()) return@post
                    disconnect()
                    Diagnostics.error(context, reason)
                    scheduleReconnect()
                }
            }
        })
        mqtt = link
        mqttNetwork = connectivity.activeNetwork
        reader.execute {
            if (!current()) return@execute
            try {
                val endpoint = MqttSettings.endpoint(MqttSettings.address(context))
                val login = MqttSettings.user(context)
                val password = MqttSettings.password(context)
                if (current()) link.run(endpoint.host, endpoint.port,
                    MqttSettings.clientId(pair, sender), login, password)
            } catch (_: Exception) {
                handler.post {
                    if (current()) {
                        disconnect()
                        updateStatus("MQTT • re-enter broker password and save")
                    }
                }
            }
        }
    }

    private fun failed(webSocket: WebSocket, activeSession: String, resetCursor: Boolean) {
        handler.post {
            if (!running || socket !== webSocket || session != activeSession) return@post
            receiveEpoch++
            socket = null
            if (resetCursor) {
                if (Prefs.mode(this) == Prefs.MODE_SENDER) Prefs.setLastCommandId(this, "")
                else Prefs.setLastMessageId(this, "")
            }
            scheduleReconnect()
        }
    }

    private fun scheduleReconnect() {
        if (!running || !shouldRun() || reconnectPending) return
        if (!online()) { updateStatus("Offline"); return }
        reconnectPending = true
        if (MqttSettings.enabled(this)) Diagnostics.mqttRetry()
        val cap = if (MqttSettings.enabled(this)) 300_000L else 60_000L
        val delay = (2_000L * (1L shl failures.coerceAtMost(8))).coerceAtMost(cap) + Random.nextLong(1_000)
        failures++
        updateStatus("Reconnecting…")
        handler.postDelayed(reconnect, delay)
    }

    private fun receive(pairCode: String, commandMode: Boolean, line: String, epoch: Long) {
        runCatching {
            val envelope = JSONObject(line)
            if (envelope.optString("event") != "message") return
            val id = envelope.optString("id")
            val raw = CryptoBox.decrypt(pairCode, envelope.getString("message"))
            if (!running || epoch != receiveEpoch || pairCode != Prefs.pairCode(this)) return
            val accepted: Boolean
            if (commandMode) {
                val command = CommandPayload.fromJson(raw)
                accepted = if (!command.isFresh()) MirrorNotificationListener.rejectCommand(this, command, pairCode)
                    else MirrorNotificationListener.dispatchCommand(this, command, id, pairCode) ||
                        MirrorNotificationListener.rejectCommand(this, command, pairCode)
                if (!accepted) handler.post {
                    if (running && epoch == receiveEpoch) { disconnect(); scheduleReconnect() }
                }
            } else {
                accepted = MirrorDelivery.receive(this, pairCode, envelope.getString("message"), id)
            }
            if (accepted) handler.post {
                if (running && epoch == receiveEpoch && pairCode == Prefs.pairCode(this)) {
                    if (commandMode) Prefs.setLastCommandId(this, id) else Prefs.setLastMessageId(this, id)
                }
            }
        }
    }

    private fun disconnect() {
        receiveEpoch++
        handler.removeCallbacks(reconnect)
        reconnectPending = false
        mqtt?.let { MqttBus.unbind(it); it.close() }
        mqtt = null
        mqttNetwork = null
        val old = socket
        socket = null
        old?.cancel()
    }

    private fun manager() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private fun notification(): Notification = Notification.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_notification).setContentTitle(if (MqttSettings.enabled(this)) "Notification • MQTT" else "Notification • Compatibility")
        .setShowWhen(false).setOngoing(true).setOnlyAlertOnce(true).build()

    private fun updateStatus(status: String) {
        Diagnostics.connection(this, status)
    }

    private fun stopReceiver() {
        running = false
        disconnect()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        private const val SERVICE_ID = 1001
        private const val CHANNEL = "receiver_service"
    }
}
